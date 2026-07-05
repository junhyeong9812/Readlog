package xyz.junproject.readlog.work

import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.BookProgress
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.ReadlogRepository
import xyz.junproject.readlog.vm.sync.SyncScheduler
import java.time.Instant

/**
 * T6 동기화 자동화 blind 테스트용 테스트 더블 모음 (신규 파일 — 기존 테스트 미변경).
 *
 * ── 구현자 전제 ──
 *  · vm/sync/SyncScheduler(§구현자 전제 P-Scheduler): 쓰기 직후 즉시 동기화 요청 + 주기 등록을 추상화하는 포트.
 *    ChapterVm 등 VM 은 이 포트만 알고, 실 구현(WorkSyncScheduler)이 WorkManager 를 배선한다.
 */

/** ChapterVm 배선 검증용 스케줄러 스파이 — 호출 횟수만 센다(FakeReadlogRepository 스타일). */
class FakeSyncScheduler : SyncScheduler {
    var periodicCount = 0
    var immediateCount = 0
    override fun ensurePeriodic() { periodicCount++ }
    override fun requestImmediate() { immediateCount++ }
}

/**
 * flush() 가 예외를 던지는 리포지토리 — SyncEngine 의 "예외 미방치(→ RETRY)" 계약 검증용.
 * 조회는 빈 값으로 답하고 pull() 은 성공을 반환하되, flush 예외로 pull 도달 전 중단됨을 관찰한다.
 */
class ThrowingFlushRepository(
    private val flushError: Throwable = RuntimeException("flush boom"),
) : ReadlogRepository {
    val calls = mutableListOf<String>()

    override suspend fun flush(): FlushOutcome { calls.add("flush"); throw flushError }
    override suspend fun pull(): PullOutcome { calls.add("pull"); return PullOutcome.Success(0, 0, 0) }
    override suspend fun fullResync(): PullOutcome = PullOutcome.Success(0, 0, 0)

    override suspend fun booksWithProgress(): List<BookProgress> = emptyList()
    override suspend fun completedEntryCompletedAts(): List<Instant> = emptyList()
    override suspend fun bookByUuid(clientUuid: String): BookEntity? = null
    override suspend fun chapterTree(bookClientUuid: String): List<ChapterNode> = emptyList()
    override suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity> = emptyList()
    override suspend fun entryByChapter(chapterClientUuid: String): EntryEntity? = null
    override suspend fun rollupOneLines(parentChapterClientUuid: String): List<String> = emptyList()
    override suspend fun pendingCount(): Int = 0
    override suspend fun stageChapterWrite(clientUuid: String, bookClientUuid: String, parentClientUuid: String?, position: Int, title: String) {}
    override suspend fun stageFragmentWrite(clientUuid: String, chapterClientUuid: String, location: String?, kind: FragmentKind, memo: String, deletedAt: Instant?) {}
    override suspend fun stageEntryWrite(clientUuid: String, chapterClientUuid: String, summary: String?, refined: String?, oneLine: String?, completedAt: Instant?) {}
}
