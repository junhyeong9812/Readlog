package com.readlog.sync

import com.readlog.common.error.ErrorCode
import com.readlog.export.ExportJobRecorder
import com.readlog.sync.dto.SyncEntity
import com.readlog.sync.dto.SyncItem
import com.readlog.sync.dto.SyncItemResult
import com.readlog.sync.dto.SyncResult
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** 항목 처리 실패를 항목 결과 code 로 나르는 예외 — 트랜잭션을 롤백시킨다(도메인 write + export_job 원자). */
class SyncException(val errorCode: ErrorCode) : RuntimeException(errorCode.name)

/**
 * 엔티티별 upsert 판정·수행 — LWW·정규화·completed_at 전이·트리 규칙·관계 이동 제한 + export_job 판정.
 *
 * 호출자(SyncService)가 열어둔 트랜잭션 안에서 실행된다. 항목 처리 시작 시 advisory lock 으로
 * client_uuid 를 직렬화(D3-1)하고, 현재 상태를 FOR UPDATE 로 읽어(SELECT-후-앱판정) LWW·전이를 결정한다.
 *
 * 처리 순서(R2): client_uuid·clientUpdatedAt(항목 필드) → advisory lock → **기존 행 로드 →
 *   STALE/NOOP 선판정·선반환** → NEW/NEWER 에서만 나머지 payload 파싱·참조 해석·트리 규칙.
 *   (stale 재전송에 깨진 참조가 섞여도 SKIPPED_STALE 로 귀결되게 — 참조 해석을 STALE 판정 뒤로 미룬다.)
 */
@Service
class SyncUpsertService(
    private val dao: SyncDao,
    private val export: ExportJobRecorder,
) {

    private enum class Lww { NEW, STALE, NOOP, NEWER }

    /**
     * 한 항목 처리 — OK/SKIPPED_STALE 반환, 실패는 SyncException 으로 던진다(트랜잭션 롤백).
     *
     * 락 순서 불변식(R13): **book → clientUuid** 전역 통일. CHAPTER 는 cuuid 잠금보다 **먼저** 소속 book
     *   advisory lock 을 획득한다 — 그룹tx(첫 항목이 book 을 쥔 채 다음 항목 cuuid 를 대기)와 개별tx
     *   (cuuid 를 쥔 채 book 을 대기)의 잠금 역전 데드락을 차단한다. bookClientUuid 파싱 실패는
     *   기존 INVALID_REQUEST 경로로 귀결(잠금 전 반환).
     */
    fun upsertItem(item: SyncItem): SyncItemResult {
        if (item.entity == SyncEntity.CHAPTER) {
            val bookUuid = (item.payload["bookClientUuid"] as? String)
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw SyncException(ErrorCode.INVALID_REQUEST)
            dao.advisoryLockBook(bookUuid)  // book 먼저(cuuid 앞) — 전역 book→cuuid 순서 통일
        }
        dao.advisoryLock(item.clientUuid)   // D3-1: 신규 행 재전송 중복도 키 잠금으로 직렬화
        return try {
            when (item.entity) {
                SyncEntity.BOOK -> upsertBook(item)
                SyncEntity.CHAPTER -> upsertChapter(item)
                SyncEntity.FRAGMENT -> upsertFragment(item)
                SyncEntity.ENTRY -> upsertEntry(item)
            }
        } catch (e: SyncException) {
            throw e                              // 이미 분류된 도메인 실패
        } catch (e: DataAccessException) {
            throw e                              // DB 계층 — 상위(processIndividual)에서 세분류(R1)
        } catch (e: IllegalArgumentException) {  // UUID.fromString·잘못된 enum·NumberFormat 등 (R1)
            throw SyncException(ErrorCode.INVALID_REQUEST)
        } catch (e: DateTimeParseException) {    // OffsetDateTime.parse 실패 (R1)
            throw SyncException(ErrorCode.INVALID_REQUEST)
        } catch (e: ClassCastException) {        // payload 필드 타입 불일치 (R1)
            throw SyncException(ErrorCode.INVALID_REQUEST)
        }
    }

    // ── LWW (클라 시계끼리) ──
    private fun lww(dbTs: OffsetDateTime?, reqTs: OffsetDateTime): Lww = when {
        dbTs == null -> Lww.NEW
        reqTs.toInstant().isBefore(dbTs.toInstant()) -> Lww.STALE
        reqTs.toInstant() == dbTs.toInstant() -> Lww.NOOP
        else -> Lww.NEWER
    }

    private fun ok(uuid: UUID) = SyncItemResult(uuid.toString(), SyncResult.OK)
    // R9: SKIPPED_STALE current = pull row DTO 전체(관계 uuid·clientUpdatedAt·시각·완성/삭제 포함).
    private fun stale(uuid: UUID, current: Any?) =
        SyncItemResult(uuid.toString(), SyncResult.SKIPPED_STALE, current = current)

    // ── payload 접근 (형/파싱 예외는 upsertItem 의 catch 가 INVALID_REQUEST 로 변환 — R1) ──
    private fun str(p: Map<String, Any?>, k: String): String? = p[k] as String?
    private fun uuidOf(p: Map<String, Any?>, k: String): UUID? = (p[k] as String?)?.let(UUID::fromString)
    private fun intOf(p: Map<String, Any?>, k: String): Int? = (p[k] as Number?)?.toInt()
    private fun odt(p: Map<String, Any?>, k: String): OffsetDateTime? = (p[k] as String?)?.let(OffsetDateTime::parse)

    private fun fail(code: ErrorCode): Nothing = throw SyncException(code)

    // ── BOOK ──
    private fun upsertBook(item: SyncItem): SyncItemResult {
        val state = dao.findBook(item.clientUuid)
        val decision = lww(state?.clientUpdatedAt, item.clientUpdatedAt)
        if (decision == Lww.STALE) return stale(item.clientUuid, dao.pullBookByUuid(item.clientUuid)!!)
        if (decision == Lww.NOOP) return ok(item.clientUuid)

        val title = str(item.payload, "title") ?: fail(ErrorCode.INVALID_REQUEST)
        val author = str(item.payload, "author")
        if (decision == Lww.NEW) {
            val id = dao.insertBook(item.clientUuid, title, author, item.clientUpdatedAt)
            export.book(id, isNew = true, oldTitle = null, newTitle = title)
        } else {
            dao.updateBook(item.clientUuid, title, author, item.clientUpdatedAt)
            export.book(state!!.id, isNew = false, oldTitle = state.title, newTitle = title)
        }
        return ok(item.clientUuid)
    }

    // ── CHAPTER ──
    private fun upsertChapter(item: SyncItem): SyncItemResult {
        val p = item.payload
        val state = dao.findChapter(item.clientUuid)

        val decision = lww(state?.clientUpdatedAt, item.clientUpdatedAt)
        if (decision == Lww.STALE) return stale(item.clientUuid, dao.pullChapterByUuid(item.clientUuid)!!)
        if (decision == Lww.NOOP) return ok(item.clientUuid)

        // NEW/NEWER: 이제서야 나머지 payload 파싱·참조 해석·트리 규칙 (R2)
        val bookUuid = uuidOf(p, "bookClientUuid") ?: fail(ErrorCode.INVALID_REQUEST)
        // R6/R13: 책 단위 xact lock 은 upsertItem 이 cuuid 보다 먼저 획득했다(전역 book→cuuid 순서).
        //   여기 도달 시 이미 보유 중 → ancestorIds·깊이 검사의 동시 재부모 TOCTOU 순환/중복 PENDING 은 그대로 차단.
        val bookRef = dao.bookRefByUuid(bookUuid) ?: fail(ErrorCode.SYNC_REF_NOT_FOUND)
        val position = intOf(p, "position") ?: fail(ErrorCode.INVALID_REQUEST)
        val title = str(p, "title") ?: fail(ErrorCode.INVALID_REQUEST)
        val parentUuid = uuidOf(p, "parentClientUuid")

        // 관계 이동 제한(D3-6): 기존 챕터의 소속 book 변경 금지
        if (state != null && state.bookId != bookRef.id) fail(ErrorCode.INVALID_REQUEST)

        // 트리 규칙: 자기참조·조상 순환·(후손 포함) 깊이>5
        val parentId: Long? = if (parentUuid != null) {
            if (parentUuid == item.clientUuid) fail(ErrorCode.CHAPTER_CYCLE)   // 자기참조
            val parentRef = dao.chapterRefByUuid(parentUuid) ?: fail(ErrorCode.SYNC_REF_NOT_FOUND)
            if (parentRef.bookId != bookRef.id) fail(ErrorCode.INVALID_REQUEST)  // parent 는 같은 책
            val ancestors = dao.ancestorIds(parentRef.id)                         // [parent, grandparent, …]
            if (state != null && state.id in ancestors) fail(ErrorCode.CHAPTER_CYCLE)  // 조상 순환
            // R5: 재부모 시 서브트리 후손까지 상한 검사 — parentDepth(ancestors.size) + subtreeHeight ≤ 5.
            //   신규(state==null)는 후손 없음 → subtreeHeight=1 → 기존 "자신 포함 깊이 ≤ 5" 와 동일.
            val subtreeHeight = if (state != null) dao.subtreeHeight(state.id) else 1
            if (ancestors.size + subtreeHeight > MAX_DEPTH) fail(ErrorCode.CHAPTER_DEPTH_EXCEEDED)
            parentRef.id
        } else null

        if (decision == Lww.NEW) {
            dao.insertChapter(item.clientUuid, bookRef.id, parentId, position, title, item.clientUpdatedAt)
        } else {
            dao.updateChapter(item.clientUuid, parentId, position, title, item.clientUpdatedAt)
        }
        export.chapter(bookRef.id, bookRef.title, bookUuid)
        return ok(item.clientUuid)
    }

    // ── FRAGMENT ──
    private fun upsertFragment(item: SyncItem): SyncItemResult {
        val p = item.payload
        val state = dao.findFragment(item.clientUuid)

        val decision = lww(state?.clientUpdatedAt, item.clientUpdatedAt)
        if (decision == Lww.STALE) return stale(item.clientUuid, dao.pullFragmentByUuid(item.clientUuid)!!)
        if (decision == Lww.NOOP) return ok(item.clientUuid)

        val chapterUuid = uuidOf(p, "chapterClientUuid") ?: fail(ErrorCode.INVALID_REQUEST)
        val chapterRef = dao.chapterRefByUuid(chapterUuid) ?: fail(ErrorCode.SYNC_REF_NOT_FOUND)
        val kind = str(p, "kind") ?: fail(ErrorCode.INVALID_REQUEST)
        val memo = str(p, "memo") ?: fail(ErrorCode.INVALID_REQUEST)
        val location = str(p, "location")
        val deletedAt = odt(p, "deletedAt")

        // 관계 이동 제한(D3-6): 타책 챕터로 이동 금지
        if (state != null && dao.chapterBookId(state.chapterId) != chapterRef.bookId) fail(ErrorCode.INVALID_REQUEST)

        if (decision == Lww.NEW) {
            dao.insertFragment(item.clientUuid, chapterRef.id, location, kind, memo, deletedAt, item.clientUpdatedAt)
        } else {
            dao.updateFragment(item.clientUuid, chapterRef.id, location, kind, memo, deletedAt, item.clientUpdatedAt)
        }
        // R7: old(state?.chapterId)·new(chapterRef.id) 중 하나라도 완성 entry 보유 → 갱신.
        export.fragment(chapterRef.bookId, chapterRef.bookTitle, chapterRef.id, state?.chapterId)
        return ok(item.clientUuid)
    }

    // ── ENTRY ──
    private fun upsertEntry(item: SyncItem): SyncItemResult {
        val p = item.payload
        val state = dao.findEntry(item.clientUuid)

        val decision = lww(state?.clientUpdatedAt, item.clientUpdatedAt)
        if (decision == Lww.STALE) return stale(item.clientUuid, dao.pullEntryByUuid(item.clientUuid)!!)
        if (decision == Lww.NOOP) return ok(item.clientUuid)

        val chapterUuid = uuidOf(p, "chapterClientUuid") ?: fail(ErrorCode.INVALID_REQUEST)
        val chapterRef = dao.chapterRefByUuid(chapterUuid) ?: fail(ErrorCode.SYNC_REF_NOT_FOUND)
        val summary = str(p, "summary")
        val refined = str(p, "refined")
        val oneLine = str(p, "oneLine")?.trim()?.ifEmpty { null }   // NULLIF(trim)
        val payloadCompletedAt = odt(p, "completedAt")

        // 관계 이동 제한(D3-6): 타책 챕터로 이동 금지
        if (state != null && dao.chapterBookId(state.chapterId) != chapterRef.bookId) fail(ErrorCode.INVALID_REQUEST)

        // completed_at 전이(D3-5): 최초 완성(DB completed_at NULL & one_line NULL→값)만 payload.completedAt 필수.
        //   재완성·미완성 write 는 completed_at 을 새로 쓰지 않는다(old 보존 — 트리거 set-once 와 정합).
        val oldCompletedAt = state?.completedAt
        val firstCompletion = oldCompletedAt == null && oneLine != null
        val completedAtToWrite: OffsetDateTime? =
            if (firstCompletion) (payloadCompletedAt ?: fail(ErrorCode.COMPLETED_AT_REQUIRED)) else oldCompletedAt

        if (decision == Lww.NEW) {
            dao.insertEntry(item.clientUuid, chapterRef.id, summary, refined, oneLine, completedAtToWrite, item.clientUpdatedAt)
        } else {
            dao.updateEntry(item.clientUuid, chapterRef.id, summary, refined, oneLine, completedAtToWrite, item.clientUpdatedAt)
        }
        export.entry(
            bookId = chapterRef.bookId, bookTitle = chapterRef.bookTitle,
            firstCompletion = firstCompletion, oneLine = oneLine,
            wasCompleted = state?.oneLine != null,   // R8: 완성 판정 = 직전 one_line 존재(set-once completed_at 아님)
        )
        return ok(item.clientUuid)
    }

    private companion object {
        const val MAX_DEPTH = 5
    }
}
