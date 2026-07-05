package xyz.junproject.readlog.vm

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.db.BookProgress
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.MainDispatcherRule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * BookListVm blind 테스트 (spec §1 목록·스트릭·수동 동기화).
 *
 * 검증: 로딩→목록 / 빈 상태 / 스트릭 로컬 계산 / 동기화 버튼이 flush→pull 순차 호출 /
 *       FlushOutcome·PullOutcome 별 메시지(MalformedResponse=업데이트) / 동기화 후 목록 재로딩.
 *
 * ── 구현자 전제(§구현자 전제 P-BookListVm) ──
 *  class BookListVm(
 *    repo: ReadlogRepository,
 *    clock: () -> Instant = { Instant.now() },
 *    zone: ZoneId = StreakCalculator.KST,
 *  ) : ViewModel()
 *    val state: StateFlow<BookListUiState>
 *    data class BookListUiState(loading=true, books=emptyList(), streak=0, syncing=false, message=null)
 *    fun onSync()  // viewModelScope: flush() → pull() 순차 → message=SyncMessage.combined → 목록·스트릭 재로딩
 *  init{}: viewModelScope 에서 booksWithProgress()+completedEntryCompletedAts() 로드,
 *    스트릭 = StreakCalculator.currentStreak(completedAts, today=clock().atZone(zone).toLocalDate(), zone).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BookListVmTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val kst: ZoneId = ZoneId.of("Asia/Seoul")
    private val today: LocalDate = LocalDate.of(2030, 6, 10)
    private val fixedClock: () -> Instant = { today.atTime(12, 0).atZone(kst).toInstant() }

    private fun bp(uuid: String, title: String) =
        BookProgress(clientUuid = uuid, title = title, author = null, chapterCount = 0, completedChapterCount = 0)

    @Test fun `초기 로드는 목록과 스트릭을 채우고 로딩을 내린다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            books = listOf(bp("b1", "책1"), bp("b2", "책2"))
            completedAts = listOf(
                today.atTime(9, 0).atZone(kst).toInstant(),
                today.minusDays(1).atTime(9, 0).atZone(kst).toInstant(),
            )
        }
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()

        val s = vm.state.value
        assertFalse("로드 완료", s.loading)
        assertEquals(2, s.books.size)
        assertEquals("KST 연속 2일", 2, s.streak)
    }

    @Test fun `빈 상태 — 책이 없으면 빈 목록과 로딩 해제`() = runTest(mainRule.dispatcher.scheduler) {
        val vm = BookListVm(FakeReadlogRepository(), fixedClock, kst)
        advanceUntilIdle()

        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.books.isEmpty())
        assertEquals(0, vm.state.value.streak)
    }

    @Test fun `동기화는 flush 다음 pull 순서로 호출한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()
        repo.calls.clear()

        vm.onSync()
        advanceUntilIdle()

        val syncCalls = repo.calls.filter { it == "flush" || it == "pull" }
        assertEquals(listOf("flush", "pull"), syncCalls)
    }

    @Test fun `동기화 성공 후 목록을 재로딩한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()
        val before = repo.reloadCount

        vm.onSync()
        advanceUntilIdle()

        assertTrue("동기화 후 booksWithProgress 재조회", repo.reloadCount > before)
        assertFalse("동기화 종료 후 syncing=false", vm.state.value.syncing)
    }

    @Test fun `flush MalformedResponse 는 업데이트 안내 메시지를 노출한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.MalformedResponse("미지 필드")
            pullResult = PullOutcome.Success(0, 0, 0)
        }
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()

        vm.onSync()
        advanceUntilIdle()

        assertTrue(vm.state.value.message?.contains("업데이트") == true)
    }

    @Test fun `in-flight 중 중복 onSync 는 무시되어 flush 를 한 번만 호출한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()
        repo.calls.clear()

        vm.onSync()   // syncing=true 를 동기적으로 세운다
        vm.onSync()   // 두 번째는 in-flight 가드로 조기 return
        advanceUntilIdle()

        assertEquals("중복 트리거에도 flush 는 1회", 1, repo.calls.count { it == "flush" })
    }

    @Test fun `동기화는 in-flight 동안 syncing 을 유지하고 완료 후 finally 로 해제한다`() = runTest(mainRule.dispatcher.scheduler) {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val repo = FakeReadlogRepository().apply { flushGate = gate }
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()

        vm.onSync()
        advanceUntilIdle() // flush 가 gate 에서 suspend — in-flight 창
        assertTrue("in-flight 동안 syncing=true", vm.state.value.syncing)

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("완료 후 finally 로 syncing 해제", vm.state.value.syncing)
    }

    @Test fun `flush 성공 pull 성공은 완료 메시지`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.Success(applied = 1, retained = 0)
            pullResult = PullOutcome.Success(newCursor = 106, applied = 2, skipped = 0)
        }
        val vm = BookListVm(repo, fixedClock, kst)
        advanceUntilIdle()

        vm.onSync()
        advanceUntilIdle()

        assertTrue(vm.state.value.message?.contains("완료") == true)
    }
}
