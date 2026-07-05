package xyz.junproject.readlog.data.repo

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.ChapterEntity
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.data.db.OutboxEntity
import xyz.junproject.readlog.data.db.RemovedOutbox
import xyz.junproject.readlog.data.db.SyncDao
import xyz.junproject.readlog.data.net.MalformedResponseException
import xyz.junproject.readlog.data.net.ReadlogApi
import xyz.junproject.readlog.data.net.SyncDtoMapper
import xyz.junproject.readlog.domain.BookPayload
import xyz.junproject.readlog.domain.BookRow
import xyz.junproject.readlog.domain.ChapterPayload
import xyz.junproject.readlog.domain.ChapterRow
import xyz.junproject.readlog.domain.EntryPayload
import xyz.junproject.readlog.domain.EntryRow
import xyz.junproject.readlog.domain.FragmentPayload
import xyz.junproject.readlog.domain.FragmentRow
import xyz.junproject.readlog.domain.MonotonicClock
import xyz.junproject.readlog.domain.Outbox
import xyz.junproject.readlog.domain.OutboxItem
import xyz.junproject.readlog.domain.PullMerge
import xyz.junproject.readlog.domain.ResponseOutcome
import xyz.junproject.readlog.domain.SyncBatch
import xyz.junproject.readlog.domain.SyncDomainException
import java.io.IOException
import java.time.Instant

/** flush 왕복 결과 — UI(p04)가 재시도/비재시도/오프라인을 구분 표시(설계메모). */
sealed interface FlushOutcome {
    data class Success(val applied: Int, val retained: Int) : FlushOutcome
    data object ServerUnreachable : FlushOutcome
    data class HttpError(val status: Int) : FlushOutcome
    data class DomainFailure(val cause: SyncDomainException) : FlushOutcome

    /** 응답 파싱 불가(비재시도 표면 — R4). 커서·outbox 불변, p04 가 "앱 업데이트 필요" 등으로 표시. */
    data class MalformedResponse(val reason: String) : FlushOutcome
}

/** pull 왕복 결과. */
sealed interface PullOutcome {
    data class Success(val newCursor: Long, val applied: Int, val skipped: Int) : PullOutcome
    data object ServerUnreachable : PullOutcome
    data class HttpError(val status: Int) : PullOutcome
    data class DomainFailure(val cause: SyncDomainException) : PullOutcome

    /** 응답 파싱 불가(미지 kind 등 — R4·R5). 커서 불변(변경 유실 0), p04 가 "앱 업데이트 필요"로 표시. */
    data class MalformedResponse(val reason: String) : PullOutcome

    /**
     * 전체 재동기화가 mutex 내부 재검사에서 pending 을 발견해 거부됨(TOCTOU 방어 — 리뷰 R4).
     * 일반 pull 은 반환하지 않으며 fullResync 전용. 커서·outbox 불변, p04 가 "먼저 동기화" 안내.
     */
    data class PendingBlocked(val pendingCount: Int) : PullOutcome
}

/**
 * 동기화 리포지토리 — 도메인 규칙(Outbox·SyncBatch·PullMerge·MonotonicClock)을 Room 영속·Retrofit 전송에 잇는다.
 *
 * · 쓰기 경로(stageXWrite): clock.now() 스탬프 + 미러/outbox 원자 적재(coalesce revision).
 * · flush: outbox claim → SyncBatch.build → 배치 순차 전송(앞 배치 실패 즉시 중단) → revision 게이트 적용 → Room 원자 반영.
 *   poison-pill(영구 4xx 로 절대 전송 안 되는 pending)은 여기서 자동 폐기하지 않는다 — 수동 동기화 경로가 그 비재시도
 *   Outcome 을 사용자 메시지로 표면화해 처리를 위임한다(T5 수용 — 자동 폐기로 변경을 조용히 유실시키지 않음).
 * · pull : cursor 로 요청 → PullMerge(pending skip·위상) → 적용+커서 원자.
 * · flush/pull 은 프로세스 내 Mutex 로 직렬화(동시 flush 금지). staging 은 락 밖(flush 중 재편집 허용).
 */
class SyncRepository internal constructor(
    private val dao: SyncDao,
    private val api: ReadlogApi,
    private val wallClock: () -> Instant = { Instant.now() },
) {
    private var clock: MonotonicClock = MonotonicClock(wallClock, initialLast = null)
    private val mutex = Mutex()

    companion object {
        /**
         * 생성 시 dao.maxClientUpdatedAt() 로 클록을 시드(재시작 후에도 단조 — 과거로 되감기지 않음).
         * 생성자는 internal — 외부는 반드시 이 suspend 팩토리로 시드된 인스턴스를 얻는다(R9).
         */
        suspend fun create(
            dao: SyncDao,
            api: ReadlogApi,
            wallClock: () -> Instant = { Instant.now() },
        ): SyncRepository {
            val repo = SyncRepository(dao, api, wallClock)
            repo.clock = MonotonicClock(wallClock, initialLast = dao.maxClientUpdatedAt())
            return repo
        }
    }

    // ── 쓰기 경로 (staging) — 락 밖: flush 진행 중에도 재편집 가능 ──

    suspend fun stageBookWrite(clientUuid: String, title: String, author: String?) {
        val now = clock.now()
        val syncSeq = dao.bookByUuid(clientUuid)?.syncSeq ?: 0
        val payload = BookPayload(title = title, author = author)
        // 미러 upsert + outbox revision 원자 증분(A-1) — revision read-increment-write 는 DAO tx 안 단일문.
        dao.stageBookWrite(BookEntity(clientUuid, title, author, syncSeq, now), PayloadCodec.encode(payload), now)
    }

    suspend fun stageChapterWrite(
        clientUuid: String,
        bookClientUuid: String,
        parentClientUuid: String?,
        position: Int,
        title: String,
    ) {
        val now = clock.now()
        val syncSeq = dao.chapterByUuid(clientUuid)?.syncSeq ?: 0
        val payload = ChapterPayload(bookClientUuid, parentClientUuid, position, title)
        dao.stageChapterWrite(
            ChapterEntity(clientUuid, bookClientUuid, parentClientUuid, position, title, syncSeq, now),
            PayloadCodec.encode(payload),
            now,
        )
    }

    suspend fun stageFragmentWrite(
        clientUuid: String,
        chapterClientUuid: String,
        location: String?,
        kind: xyz.junproject.readlog.domain.FragmentKind,
        memo: String,
        deletedAt: Instant?,
    ) {
        val now = clock.now()
        val syncSeq = dao.fragmentByUuid(clientUuid)?.syncSeq ?: 0
        val payload = FragmentPayload(chapterClientUuid, location, kind, memo, deletedAt)
        dao.stageFragmentWrite(
            FragmentEntity(clientUuid, chapterClientUuid, location, kind.name, memo, deletedAt, syncSeq, now),
            PayloadCodec.encode(payload),
            now,
        )
    }

    suspend fun stageEntryWrite(
        clientUuid: String,
        chapterClientUuid: String,
        summary: String?,
        refined: String?,
        oneLine: String?,
        completedAt: Instant?,
    ) {
        val now = clock.now()
        val syncSeq = dao.entryByUuid(clientUuid)?.syncSeq ?: 0
        val payload = EntryPayload(chapterClientUuid, summary, refined, oneLine, completedAt)
        dao.stageEntryWrite(
            EntryEntity(clientUuid, chapterClientUuid, summary, refined, oneLine, completedAt, syncSeq, now),
            PayloadCodec.encode(payload),
            now,
        )
    }

    /** 미전송 pending 수 — 전체 재동기화 가드 입력(FullResync.evaluate, C-12). */
    suspend fun pendingCount(): Int = dao.pendingCount()

    // ── flush ──

    suspend fun flush(maxItemsPerBatch: Int = SyncBatch.MAX_ITEMS): FlushOutcome = mutex.withLock {
        val pendingEntities = dao.outboxAll()
        if (pendingEntities.isEmpty()) return@withLock FlushOutcome.Success(applied = 0, retained = 0)

        val claim = Outbox.claim(pendingEntities.map { it.toOutboxItem() })
        val batches = try {
            SyncBatch.build(claim.items, maxItemsPerBatch)
        } catch (e: SyncDomainException) {
            return@withLock FlushOutcome.DomainFailure(e) // 원자 그룹 초과·사이클 = 비재시도(전송 전 실패)
        }

        // claim 의 uuid→EntityType — current 엔티티 종류를 필드 휴리스틱 대신 이 매핑으로 확정(R3).
        val typeByUuid = claim.items.associate { it.clientUuid to it.payload.entityType }

        var applied = 0
        for (batch in batches) {
            val responseDto = try {
                api.batch(SyncDtoMapper.toRequest(batch))
            } catch (e: HttpException) {
                return@withLock FlushOutcome.HttpError(e.code()) // 앞 배치 실패 → 즉시 중단
            } catch (e: IOException) {
                return@withLock FlushOutcome.ServerUnreachable
            } catch (e: SerializationException) {
                return@withLock FlushOutcome.MalformedResponse("응답 본문 역직렬화 실패: ${e.message}") // R4
            }
            val results = try {
                SyncDtoMapper.toItemResults(responseDto, typeByUuid)
            } catch (e: MalformedResponseException) {
                return@withLock FlushOutcome.MalformedResponse(e.reason) // R4
            }
            val serverSyncSeqs = SyncDtoMapper.currentSyncSeqByUuid(responseDto) // R3
            // 전송~응답 사이 재편집 반영 위해 현재 pending 재조회 후 revision 게이트 적용.
            val currentPending = dao.outboxAll().map { it.toOutboxItem() }
            val outcome = Outbox.applyResults(currentPending, claim, results)
            applyOutcomeToDb(outcome, claim, serverSyncSeqs)
            applied += outcome.removed.size
        }
        FlushOutcome.Success(applied = applied, retained = dao.outboxAll().size)
    }

    /**
     * STALE current 로컬 반영(미러 upsert) + OK/STALE outbox 조건부 삭제를 한 트랜잭션으로(R3·A-4).
     * · 삭제는 claim 당시 revision 을 실어 revision 게이트로 수행(재편집 보호 — R2).
     * · 미러 syncSeq 는 서버 current 의 syncSeq 로 갱신([serverSyncSeqs]); 없으면 기존 보존(로그) — R3.
     */
    private suspend fun applyOutcomeToDb(
        outcome: ResponseOutcome,
        claim: xyz.junproject.readlog.domain.FlushClaim,
        serverSyncSeqs: Map<String, Long>,
    ) {
        val books = ArrayList<BookEntity>()
        val chapters = ArrayList<ChapterEntity>()
        val fragments = ArrayList<FragmentEntity>()
        val entries = ArrayList<EntryEntity>()
        for (snap in outcome.applyToLocal) {
            val at = snap.clientUpdatedAt
            val uuid = snap.clientUuid
            when (val p = snap.payload) {
                is BookPayload -> books += BookEntity(
                    uuid, p.title, p.author, resolveSyncSeq(uuid, serverSyncSeqs, dao.bookByUuid(uuid)?.syncSeq), at,
                )
                is ChapterPayload -> chapters += ChapterEntity(
                    uuid, p.bookClientUuid, p.parentClientUuid, p.position, p.title,
                    resolveSyncSeq(uuid, serverSyncSeqs, dao.chapterByUuid(uuid)?.syncSeq), at,
                )
                is FragmentPayload -> fragments += FragmentEntity(
                    uuid, p.chapterClientUuid, p.location, p.kind.name, p.memo, p.deletedAt,
                    resolveSyncSeq(uuid, serverSyncSeqs, dao.fragmentByUuid(uuid)?.syncSeq), at,
                )
                is EntryPayload -> entries += EntryEntity(
                    uuid, p.chapterClientUuid, p.summary, p.refined, p.oneLine, p.completedAt,
                    resolveSyncSeq(uuid, serverSyncSeqs, dao.entryByUuid(uuid)?.syncSeq), at,
                )
            }
        }
        // 제거 대상에 claim 당시 revision 을 실어 조건부 삭제(R2). revision 미상은 삭제하지 않음(안전측 유지).
        val removed = outcome.removed.mapNotNull { uuid ->
            val rev = claim.revisionOf(uuid)
            if (rev == null) {
                android.util.Log.w("SyncRepository", "제거 대상의 claim revision 미상 — 삭제 보류: $uuid")
                null
            } else {
                RemovedOutbox(uuid, rev)
            }
        }
        dao.applyFlushResults(removed, books, chapters, fragments, entries)
    }

    /** 서버 current syncSeq 우선, 없으면 기존 로컬 보존(그것도 없으면 0). 서버 값 부재는 로그(R3). */
    private fun resolveSyncSeq(uuid: String, serverSyncSeqs: Map<String, Long>, existing: Long?): Long {
        serverSyncSeqs[uuid]?.let { return it }
        android.util.Log.w("SyncRepository", "STALE current 에 syncSeq 부재 — 기존 보존: $uuid")
        return existing ?: 0
    }

    // ── pull ──

    suspend fun pull(): PullOutcome = mutex.withLock { pullFrom(dao.cursor()) }

    /**
     * 전체 재동기화(C-12) — afterSeq=0 으로 서버 전량을 다시 당겨 로컬을 재구축한다. pull 로직 재사용.
     *
     * 이 재구축은 truncate 후 재적재가 아니라 **merge** 다: 서버엔 book/chapter/entry 하드 삭제 경로가 없고,
     * 조각 삭제도 seq 전 구간에 tombstone(deletedAt)으로 보존되므로 afterSeq=0 당김이 곧 전체 상태를 재현한다.
     *
     * pending 이 있으면 서버 echo 가 미전송 편집을 덮으므로 VM/UI 가 [FullResync.evaluate] 로 먼저 가드한다(UX).
     * 그 가드 통과 후 mutex 진입까지 새 편집이 stage 될 수 있으므로(TOCTOU), 여기서 mutex 내부에서 pending 을
     * 한 번 더 재검사해 있으면 [PullOutcome.PendingBlocked] 로 거부한다(R4 — 유실 방지의 최종 방어선).
     */
    suspend fun fullResync(): PullOutcome = mutex.withLock {
        val pending = dao.pendingCount()
        if (pending > 0) return@withLock PullOutcome.PendingBlocked(pending) // TOCTOU 최종 방어(R4)
        pullFrom(afterSeq = 0L)
    }

    private suspend fun pullFrom(afterSeq: Long): PullOutcome {
        val dto = try {
            api.pull(afterSeq)
        } catch (e: HttpException) {
            return PullOutcome.HttpError(e.code())
        } catch (e: IOException) {
            return PullOutcome.ServerUnreachable
        } catch (e: SerializationException) {
            return PullOutcome.MalformedResponse("응답 본문 역직렬화 실패: ${e.message}") // R4
        }
        val response = try {
            SyncDtoMapper.toPullResponse(dto) // 미지 kind 등 → MalformedResponseException(커서 불변, R4·R5)
        } catch (e: MalformedResponseException) {
            return PullOutcome.MalformedResponse(e.reason)
        }
        val pendingUuids = dao.outboxAll().map { it.clientUuid }.toSet()
        val localChapterUuids = dao.allChapterUuids().toSet()
        val result = try {
            PullMerge.merge(response, pendingUuids, localChapterUuids, afterSeq)
        } catch (e: SyncDomainException) {
            return PullOutcome.DomainFailure(e) // 커서 역행·고아·사이클 = 비재시도(커서 불변)
        }
        dao.applyPull(
            books = result.books.map { it.toEntity() },
            chapters = result.chapters.map { it.toEntity() },
            fragments = result.fragments.map { it.toEntity() },
            entries = result.entries.map { it.toEntity() },
            deletedFragmentUuids = result.deletedFragmentUuids,
            newCursor = result.newCursor,
        )
        return PullOutcome.Success(
            newCursor = result.newCursor,
            applied = result.books.size + result.chapters.size + result.fragments.size + result.entries.size,
            skipped = result.skippedUuids.size,
        )
    }

    // ── 변환 ──

    private fun OutboxEntity.toOutboxItem(): OutboxItem =
        OutboxItem(clientUuid, revision, clientUpdatedAt, PayloadCodec.decode(payloadJson))

    private fun BookRow.toEntity() = BookEntity(clientUuid, title, author, syncSeq, clientUpdatedAt)
    private fun ChapterRow.toEntity() =
        ChapterEntity(clientUuid, bookClientUuid, parentClientUuid, position, title, syncSeq, clientUpdatedAt)
    private fun FragmentRow.toEntity() =
        FragmentEntity(clientUuid, chapterClientUuid, location, kind.name, memo, deletedAt, syncSeq, clientUpdatedAt)
    private fun EntryRow.toEntity() =
        EntryEntity(clientUuid, chapterClientUuid, summary, refined, oneLine, completedAt, syncSeq, clientUpdatedAt)
}
