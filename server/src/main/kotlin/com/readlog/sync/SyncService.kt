package com.readlog.sync

import com.readlog.common.error.ErrorCode
import com.readlog.sync.dto.SyncBatchRequest
import com.readlog.sync.dto.SyncBatchResponse
import com.readlog.sync.dto.SyncEntity
import com.readlog.sync.dto.SyncItem
import com.readlog.sync.dto.SyncItemResult
import com.readlog.sync.dto.SyncPullResponse
import com.readlog.sync.dto.SyncResult
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

/**
 * 배치 오케스트레이션 + pull.
 *
 * - 항목별 개별 트랜잭션(그 항목의 export_job INSERT 포함) — 실패는 해당 항목만 롤백.
 * - 같은 책 CHAPTER 연속 구간은 그룹 단일 트랜잭션(DEFERRABLE position reorder 허용):
 *   그룹 내 오류·**커밋 경계 deferred 예외**(execute 밖 try) → 전체 GROUP_FAILED, 그룹 밖은 계속.
 * - pull 은 단일 read-only REPEATABLE_READ 트랜잭션(D3-9 — 한 스냅샷).
 */
@Service
class SyncService(
    private val upsert: SyncUpsertService,
    private val dao: SyncDao,
    txManager: PlatformTransactionManager,
) {

    private val log = LoggerFactory.getLogger(SyncService::class.java)

    private val itemTx = TransactionTemplate(txManager)
    private val pullTx = TransactionTemplate(txManager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    private data class Indexed(val index: Int, val item: SyncItem)

    fun batch(request: SyncBatchRequest): SyncBatchResponse {
        val results = arrayOfNulls<SyncItemResult>(request.items.size)
        for (unit in chunk(request.items)) {
            if (unit.size == 1) {
                val (idx, item) = unit[0]
                results[idx] = processIndividual(item)
            } else {
                for ((idx, r) in processGroup(unit)) results[idx] = r
            }
        }
        @Suppress("UNCHECKED_CAST")
        return SyncBatchResponse((results.toList() as List<SyncItemResult>))
    }

    /**
     * 그룹 청킹(순수 함수) — 배열에서 **연속한 같은 책 CHAPTER** 를 한 단위로 묶는다.
     * 단위 크기 1 = 개별 처리(실패 시 FAILED), 크기 ≥2 = 그룹 원자(실패 시 GROUP_FAILED).
     *
     * R3: 그룹 키는 **canonical UUID**(UUID.fromString 성공 값)로 비교 — 문자열 표기 차이(대소문자 등)를
     *   동일 책으로 인식한다. bookClientUuid 파싱 실패 CHAPTER 는 그룹에서 제외(자기 단위로 분리 → 개별 처리 →
     *   upsert 에서 자체 INVALID_REQUEST 실패). 비-CHAPTER 도 canonicalBookUuid=null 이라 자연히 분리된다.
     */
    private fun chunk(items: List<SyncItem>): List<List<Indexed>> {
        val units = mutableListOf<MutableList<Indexed>>()
        for ((i, item) in items.withIndex()) {
            val ix = Indexed(i, item)
            val canonical = canonicalBookUuid(item)
            val last = units.lastOrNull()
            val extendable = canonical != null &&
                last != null &&
                last.all { it.item.entity == SyncEntity.CHAPTER } &&
                canonicalBookUuid(last.first().item) == canonical
            if (extendable) last!!.add(ix) else units.add(mutableListOf(ix))
        }
        return units
    }

    /** CHAPTER 항목의 bookClientUuid 를 canonical UUID 로 — CHAPTER 아님/키 부재/파싱 실패면 null(그룹 제외). */
    private fun canonicalBookUuid(item: SyncItem): java.util.UUID? {
        if (item.entity != SyncEntity.CHAPTER) return null
        val raw = item.payload["bookClientUuid"] as? String ?: return null
        return runCatching { java.util.UUID.fromString(raw) }.getOrNull()
    }

    private fun processIndividual(item: SyncItem): SyncItemResult =
        try {
            itemTx.execute { upsert.upsertItem(item) }!!
        } catch (e: SyncException) {
            SyncItemResult(item.clientUuid.toString(), SyncResult.FAILED, e.errorCode.name)
        } catch (e: DataIntegrityViolationException) {
            // R1: 예상 제약 위반(SQLState 23 — constraint 확인 가능)만 클라 데이터 문제로 INVALID_REQUEST.
            //   그 외 무결성 위반(원인 불명)은 내부 오류로 승격 + 로그.
            if (hasKnownConstraint(e)) {
                SyncItemResult(item.clientUuid.toString(), SyncResult.FAILED, ErrorCode.INVALID_REQUEST.name)
            } else {
                log.error("sync item {} unexpected integrity violation", item.clientUuid, e)
                SyncItemResult(item.clientUuid.toString(), SyncResult.FAILED, ErrorCode.INTERNAL_ERROR.name)
            }
        } catch (e: DataAccessException) {
            // R1: Transient·CannotAcquireLock 등 인프라 계층 실패 — 내부 오류(재시도 대상) + 로그.
            log.error("sync item {} data access failure", item.clientUuid, e)
            SyncItemResult(item.clientUuid.toString(), SyncResult.FAILED, ErrorCode.INTERNAL_ERROR.name)
        }

    private fun processGroup(unit: List<Indexed>): List<Pair<Int, SyncItemResult>> =
        try {
            // execute 반환 = 커밋 성공. 콜백 예외(즉시) 또는 커밋 시 deferred 예외 → catch 로 GROUP_FAILED.
            itemTx.execute { unit.map { (idx, item) -> idx to upsert.upsertItem(item) } }!!
        } catch (e: SyncException) {
            groupFailed(unit)
        } catch (e: DataAccessException) {
            // R11: 그룹 원자 실패는 SyncException·즉시 DB 예외만 여기서 흡수 — deferred 제약은
            //   DB 예외로 잡히지 않고 커밋 시점 TransactionSystemException 으로 뜬다(핸들러는 아래 R14).
            log.error("sync group failed (first={})", unit.first().item.clientUuid, e)
            groupFailed(unit)
        } catch (e: org.springframework.transaction.TransactionSystemException) {
            // R14: DEFERRABLE 제약은 커밋 시점에 검사된다 — JPA tx 매니저는 커밋/롤백 시스템 예외를
            //   TransactionSystemException(deferred 제약 래퍼)으로 감싸 던진다. 이것만 GROUP_FAILED 로 흡수하고,
            //   CannotCreateTransaction 등 그 외 TransactionException 은 전파(인프라·프로그래밍 오류).
            log.error("sync group commit failed (first={})", unit.first().item.clientUuid, e)
            groupFailed(unit)
        }

    // R10: 그룹 실패 항목은 result=GROUP_FAILED + code=GROUP_FAILED 로 표기.
    private fun groupFailed(unit: List<Indexed>): List<Pair<Int, SyncItemResult>> =
        unit.map { (idx, item) ->
            idx to SyncItemResult(item.clientUuid.toString(), SyncResult.GROUP_FAILED, ErrorCode.GROUP_FAILED.name)
        }

    /** DataAccessException 원인 체인에 SQLState 23(무결성 제약 위반 — constraint 확인 가능)이 있나(R1). */
    private fun hasKnownConstraint(e: DataAccessException): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is java.sql.SQLException && cause.sqlState?.startsWith("23") == true) return true
            cause = cause.cause
        }
        return false
    }

    // ── pull ──

    fun pull(afterSeq: Long): SyncPullResponse = pullTx.execute {
        val books = dao.pullBooks(afterSeq)
        val chapters = dao.pullChapters(afterSeq)
        val fragments = dao.pullFragments(afterSeq)
        val entries = dao.pullEntries(afterSeq)
        val maxSeq = sequenceOf(
            books.map { it.syncSeq }, chapters.map { it.syncSeq },
            fragments.map { it.syncSeq }, entries.map { it.syncSeq },
        ).flatten().maxOrNull() ?: afterSeq   // 빈 응답이면 요청 afterSeq 그대로(전진 금지)
        SyncPullResponse(books, chapters, fragments, entries, maxSeq)
    }!!
}
