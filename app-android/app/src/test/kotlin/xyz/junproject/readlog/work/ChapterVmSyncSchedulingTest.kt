package xyz.junproject.readlog.work

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.ChapterVm
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.MainDispatcherRule
import java.time.Instant

/**
 * ChapterVm → SyncScheduler 배선 blind 테스트 (T6 §계획 "쓰기 완료 시 scheduler.requestImmediate()").
 *
 * 기존 ChapterVmTest 스타일(FakeReadlogRepository + MainDispatcherRule). 기존 파일 미변경 — 신규 파일.
 * 저장(stage)이 실제로 일어난 쓰기 액션만 즉시 동기화를 예약하고, 순수 조회/초안 편집은 예약하지 않음을 계약.
 *
 * ── 구현자 전제(§구현자 전제 P-ChapterVm-Scheduler) ──
 *  ChapterVm 생성자에 SyncScheduler 를 **마지막 인자**로 추가하되 기본값을 두어 기존 4-인자 호출을 깨지 않는다:
 *    class ChapterVm(
 *      repo, chapterClientUuid,
 *      uuidGen = { UUID.randomUUID().toString() },
 *      clock = { Instant.now() },
 *      syncScheduler: SyncScheduler = NoopSyncScheduler,   // ← 신규(마지막·기본값)
 *    )
 *  · 각 staging 성공 직후 syncScheduler.requestImmediate() 1회 호출(onAddFragment·onDeleteFragment[대상 존재 시]
 *    ·onSaveCompletion·onCancelCompletion). 대상 없는 삭제(no-op)·초안 편집(onEntryDraftChange)·init 로드는 미호출.
 *  · vm/sync/NoopSyncScheduler: 아무 것도 하지 않는 기본 구현(테스트·미배선 화면 안전값).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChapterVmSyncSchedulingTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val chapterUuid = "c0000000-0000-0000-0000-000000000000"
    private val t0: Instant = Instant.parse("2030-05-01T00:00:00Z")

    private fun frag(uuid: String) = FragmentEntity(
        clientUuid = uuid, chapterClientUuid = chapterUuid, location = "p1",
        kind = FragmentKind.THOUGHT.name, memo = "메모", deletedAt = null, syncSeq = 0, clientUpdatedAt = t0,
    )

    @Test fun `조각 추가는 즉시 동기화를 1회 예약한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val scheduler = FakeSyncScheduler()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 }, scheduler)
        advanceUntilIdle()
        assertEquals("init 로드만으로는 예약 없음", 0, scheduler.immediateCount)

        vm.onAddFragment(FragmentKind.FEELING, "느낌")
        advanceUntilIdle()

        assertEquals("stage 후 즉시요청 1회", 1, scheduler.immediateCount)
        assertEquals("실제 stage 도 일어남", 1, repo.stagedFragments.size)
    }

    @Test fun `대상 있는 soft delete 는 즉시 동기화를 예약한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { fragments = listOf(frag("f1")) }
        val scheduler = FakeSyncScheduler()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 }, scheduler)
        advanceUntilIdle()

        vm.onDeleteFragment("f1")
        advanceUntilIdle()

        assertEquals(1, scheduler.immediateCount)
        assertEquals(1, repo.stagedFragments.size)
    }

    @Test fun `대상 없는 삭제(no-op)는 stage 도 예약도 하지 않는다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository() // fragments 비어 있음
        val scheduler = FakeSyncScheduler()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 }, scheduler)
        advanceUntilIdle()

        vm.onDeleteFragment("존재하지-않음")
        advanceUntilIdle()

        assertEquals("stage 없음", 0, repo.stagedFragments.size)
        assertEquals("실제 쓰기 없으면 동기화 예약도 없음", 0, scheduler.immediateCount)
    }

    @Test fun `완성 저장은 즉시 동기화를 예약한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { entry = null }
        val scheduler = FakeSyncScheduler()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 }, scheduler)
        advanceUntilIdle()

        vm.onEntryDraftChange(summary = "요약", refined = "정리", oneLine = "한줄")
        assertEquals("초안 편집만으로는 예약 없음", 0, scheduler.immediateCount)

        vm.onSaveCompletion()
        advanceUntilIdle()

        assertEquals(1, scheduler.immediateCount)
        assertEquals(1, repo.stagedEntries.size)
    }

    @Test fun `완성 취소도 stage 이므로 즉시 동기화를 예약한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val scheduler = FakeSyncScheduler()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 }, scheduler)
        advanceUntilIdle()

        vm.onCancelCompletion()
        advanceUntilIdle()

        assertEquals(1, scheduler.immediateCount)
        assertEquals(1, repo.stagedEntries.size)
    }
}
