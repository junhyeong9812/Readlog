package xyz.junproject.readlog.work

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.vm.BookDetailVm
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.MainDispatcherRule

/**
 * BookDetailVm → SyncScheduler 배선 blind 테스트 (T6 R2 — 챕터 stage 직후 requestImmediate).
 *
 * 기존 ChapterVmSyncSchedulingTest 스타일(FakeReadlogRepository + FakeSyncScheduler + MainDispatcherRule).
 * 실제 stage 가 일어난 챕터 추가만 즉시 동기화를 예약하고, init 트리 로드는 예약하지 않음을 계약.
 *
 * ── 구현자 전제(§구현자 전제 P-BookDetailVm-Scheduler) ──
 *  BookDetailVm 생성자에 SyncScheduler 를 **마지막 인자**로 추가하되 기본값(NoopSyncScheduler)을 두어
 *  기존 3-인자 호출을 깨지 않는다: BookDetailVm(repo, bookClientUuid, uuidGen, syncScheduler = NoopSyncScheduler).
 *  onAddChapter 의 stageChapterWrite 성공 직후 syncScheduler.requestImmediate() 1회. init 로드는 미호출.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BookDetailVmSyncSchedulingTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val bookUuid = "b0000000-0000-0000-0000-000000000000"

    private fun node(uuid: String, parent: String?, pos: Int) =
        ChapterNode(clientUuid = uuid, parentClientUuid = parent, position = pos, title = "장$pos", completed = false)

    @Test fun `챕터 추가는 즉시 동기화를 1회 예약한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val scheduler = FakeSyncScheduler()
        val vm = BookDetailVm(repo, bookUuid, { "u" }, scheduler)
        advanceUntilIdle()
        assertEquals("init 로드만으로는 예약 없음", 0, scheduler.immediateCount)

        vm.onAddChapter("새장")
        advanceUntilIdle()

        assertEquals("stage 후 즉시요청 1회", 1, scheduler.immediateCount)
        assertEquals("실제 stage 도 일어남", 1, repo.stagedChapters.size)
    }

    @Test fun `init 트리 로드만으로는 예약하지 않는다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { tree = listOf(node("c1", null, 0), node("c2", null, 1)) }
        val scheduler = FakeSyncScheduler()
        BookDetailVm(repo, bookUuid, { "u" }, scheduler)
        advanceUntilIdle()

        assertEquals("순수 조회 로드는 동기화 미예약", 0, scheduler.immediateCount)
        assertEquals("stage 도 없음", 0, repo.stagedChapters.size)
    }
}
