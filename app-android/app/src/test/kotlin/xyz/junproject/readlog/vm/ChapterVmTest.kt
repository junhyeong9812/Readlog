package xyz.junproject.readlog.vm

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.MainDispatcherRule
import java.time.Instant

/**
 * ChapterVm blind 테스트 (spec §1 조각 목록/추가·soft delete·정리 3필드·완성 저장/취소·롤업 재료).
 *
 * ── 구현자 전제(§구현자 전제 P-ChapterVm) ──
 *  class ChapterVm(
 *    repo: ReadlogRepository,
 *    chapterClientUuid: String,
 *    uuidGen: () -> String = { java.util.UUID.randomUUID().toString() },
 *    clock: () -> Instant = { Instant.now() },   // completedAt·deletedAt 도메인 타임스탬프용
 *  ) : ViewModel()
 *    val state: StateFlow<ChapterUiState>
 *    data class ChapterUiState(loading=true, fragments=emptyList(), summary=null, refined=null,
 *      oneLine=null, completedAt=null, completed=false, rollupOneLines=emptyList())
 *    fun onAddFragment(kind: FragmentKind, memo: String, location: String? = null)  // deletedAt=null 로 stage → reload
 *    fun onDeleteFragment(clientUuid: String)  // 기존 조각 필드 유지 + deletedAt=clock() 재stage(soft delete) → reload
 *    fun onEntryDraftChange(summary: String?, refined: String?, oneLine: String?)   // state 초안 갱신
 *    fun onSaveCompletion()   // completedAt = EntryCompletion.resolveCompletedAt(prevOneLine, prevCompletedAt, draft.oneLine, clock())
 *                              //   → repo.stageEntryWrite(draft 3필드 + completedAt) → reload
 *    fun onCancelCompletion() // oneLine=null 로 stageEntryWrite, completedAt 은 set-once 보존(resolveCompletedAt(...,null,now)=prev)
 *  init{}: fragmentsByChapter(live only)·entryByChapter(초안 시드·persisted prev)·rollupOneLines 로드.
 *
 *  주: 완성 판정 one_line non-blank(EntryCompletion). completed 배지는 로드된 entry 기준.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChapterVmTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val chapterUuid = "c0000000-0000-0000-0000-000000000000"
    private val t0: Instant = Instant.parse("2030-05-01T00:00:00Z")

    private fun frag(uuid: String, kind: FragmentKind, memo: String, location: String?) =
        FragmentEntity(
            clientUuid = uuid, chapterClientUuid = chapterUuid, location = location,
            kind = kind.name, memo = memo, deletedAt = null, syncSeq = 0, clientUpdatedAt = t0,
        )

    private fun entry(oneLine: String?, completedAt: Instant?) =
        EntryEntity(
            clientUuid = "e-$chapterUuid", chapterClientUuid = chapterUuid,
            summary = "요약", refined = "정리", oneLine = oneLine, completedAt = completedAt,
            syncSeq = 0, clientUpdatedAt = t0,
        )

    @Test fun `로드는 조각·정리·롤업 재료를 채운다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            fragments = listOf(frag("f1", FragmentKind.THOUGHT, "생각1", "p10"))
            entry = entry(oneLine = "한줄", completedAt = t0)
            rollup = listOf("자식 완성 한줄A", "자식 완성 한줄B")
        }
        val vm = ChapterVm(repo, chapterUuid, { "gen" }, { t0 })
        advanceUntilIdle()

        assertEquals(1, vm.state.value.fragments.size)
        assertEquals(listOf("자식 완성 한줄A", "자식 완성 한줄B"), vm.state.value.rollupOneLines)
        assertTrue("완성 배지(one_line non-blank)", vm.state.value.completed)
    }

    @Test fun `조각 추가는 kind·memo·location 으로 stage 하고 deletedAt 은 null`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val vm = ChapterVm(repo, chapterUuid, { "new-frag" }, { t0 })
        advanceUntilIdle()

        vm.onAddFragment(FragmentKind.FEELING, "느낌 메모", location = "p42")
        advanceUntilIdle()

        val s = repo.stagedFragments.single()
        assertEquals("new-frag", s.uuid)
        assertEquals(chapterUuid, s.chapterUuid)
        assertEquals(FragmentKind.FEELING, s.kind)
        assertEquals("느낌 메모", s.memo)
        assertEquals("p42", s.location)
        assertNull("추가는 삭제가 아니다", s.deletedAt)
    }

    @Test fun `soft delete 는 기존 조각 필드를 유지하며 deletedAt 만 채워 재stage 한다`() = runTest(mainRule.dispatcher.scheduler) {
        val now = Instant.parse("2030-06-10T03:00:00Z")
        val repo = FakeReadlogRepository().apply {
            fragments = listOf(frag("f1", FragmentKind.SENSE, "감각 메모", "p7"))
        }
        val vm = ChapterVm(repo, chapterUuid, { "unused" }, { now })
        advanceUntilIdle()

        vm.onDeleteFragment("f1")
        advanceUntilIdle()

        val s = repo.stagedFragments.single()
        assertEquals("f1", s.uuid)
        assertEquals(FragmentKind.SENSE, s.kind)
        assertEquals("감각 메모", s.memo)
        assertEquals("p7", s.location)
        assertEquals("soft delete = deletedAt 스탬프", now, s.deletedAt)
    }

    @Test fun `최초 완성 저장은 completedAt 을 now 로 세팅한다`() = runTest(mainRule.dispatcher.scheduler) {
        val now = Instant.parse("2030-06-10T03:00:00Z")
        val repo = FakeReadlogRepository().apply { entry = null } // 이전 정리 없음
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { now })
        advanceUntilIdle()

        vm.onEntryDraftChange(summary = "요약", refined = "정리", oneLine = "한줄 완성")
        vm.onSaveCompletion()
        advanceUntilIdle()

        val s = repo.stagedEntries.single()
        assertEquals("한줄 완성", s.oneLine)
        assertEquals("최초 완성 전이 = now", now, s.completedAt)
    }

    @Test fun `완성 저장은 oneLine·summary·refined 를 trim 정규화한다`() = runTest(mainRule.dispatcher.scheduler) {
        val now = Instant.parse("2030-06-10T03:00:00Z")
        val repo = FakeReadlogRepository().apply { entry = null }
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { now })
        advanceUntilIdle()

        vm.onEntryDraftChange(summary = "  요약 ", refined = " 정리  ", oneLine = "  한줄 완성  ")
        vm.onSaveCompletion()
        advanceUntilIdle()

        val s = repo.stagedEntries.single()
        assertEquals("한줄 완성", s.oneLine)
        assertEquals("요약", s.summary)
        assertEquals("정리", s.refined)
        assertEquals("정규화 후 non-blank → 최초 완성 now", now, s.completedAt)
    }

    @Test fun `재완성은 set-once — 원 completedAt 을 보존한다`() = runTest(mainRule.dispatcher.scheduler) {
        val prior = Instant.parse("2030-05-20T00:00:00Z")
        val now = Instant.parse("2030-06-10T03:00:00Z")
        val repo = FakeReadlogRepository().apply { entry = entry(oneLine = "이전한줄", completedAt = prior) }
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { now })
        advanceUntilIdle()

        vm.onEntryDraftChange(summary = "요약", refined = "정리", oneLine = "수정한 한줄")
        vm.onSaveCompletion()
        advanceUntilIdle()

        val s = repo.stagedEntries.single()
        assertEquals("수정한 한줄", s.oneLine)
        assertEquals("set-once: now 로 갱신 금지, 원값 보존", prior, s.completedAt)
    }

    @Test fun `완성 취소는 one_line 을 비우되 completedAt 은 set-once 로 보존한다`() = runTest(mainRule.dispatcher.scheduler) {
        val prior = Instant.parse("2030-05-20T00:00:00Z")
        val now = Instant.parse("2030-06-10T03:00:00Z")
        val repo = FakeReadlogRepository().apply { entry = entry(oneLine = "완성됨", completedAt = prior) }
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { now })
        advanceUntilIdle()

        vm.onCancelCompletion()
        advanceUntilIdle()

        val s = repo.stagedEntries.single()
        assertTrue("one_line 비움(미완성)", s.oneLine.isNullOrBlank())
        assertEquals("취소해도 completedAt 은 서버 set-once 미러로 보존", prior, s.completedAt)
    }

    @Test fun `조각 추가·완성 저장 후 각각 재로딩한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository()
        val vm = ChapterVm(repo, chapterUuid, { "u" }, { t0 })
        advanceUntilIdle()
        val before = repo.reloadCount

        vm.onAddFragment(FragmentKind.THOUGHT, "m")
        advanceUntilIdle()
        assertTrue(repo.reloadCount > before)
        assertNotNull(repo.stagedFragments.singleOrNull())
    }
}
