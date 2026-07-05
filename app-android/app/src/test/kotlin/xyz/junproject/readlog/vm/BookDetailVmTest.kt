package xyz.junproject.readlog.vm

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.MainDispatcherRule

/**
 * BookDetailVm(목차 트리) blind 테스트 (spec §1 트리 로딩·완성 배지·챕터 추가 position 자동).
 *
 * ── 구현자 전제(§구현자 전제 P-BookDetailVm) ──
 *  class BookDetailVm(
 *    repo: ReadlogRepository,
 *    bookClientUuid: String,
 *    uuidGen: () -> String = { java.util.UUID.randomUUID().toString() },
 *  ) : ViewModel()
 *    val state: StateFlow<BookDetailUiState>
 *    data class BookDetailUiState(loading=true, nodes=emptyList())
 *    data class ChapterNode(clientUuid, parentClientUuid:String?, position:Int, title:String, completed:Boolean) // :data db
 *    fun onAddChapter(title: String, parentClientUuid: String? = null)
 *      // position 자동 = (같은 parent 형제 max position)+1(없으면 0) → repo.stageChapterWrite → 트리 재로딩
 *  init{}: viewModelScope 에서 repo.chapterTree(bookClientUuid) 로드.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BookDetailVmTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val bookUuid = "b0000000-0000-0000-0000-000000000000"

    private fun node(uuid: String, parent: String?, pos: Int, completed: Boolean = false) =
        ChapterNode(clientUuid = uuid, parentClientUuid = parent, position = pos, title = "장$pos", completed = completed)

    @Test fun `트리 로딩은 노드와 완성 배지를 채운다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            tree = listOf(
                node("c1", null, 0, completed = true),
                node("c2", null, 1, completed = false),
            )
        }
        val vm = BookDetailVm(repo, bookUuid, { "gen" })
        advanceUntilIdle()

        assertFalse(vm.state.value.loading)
        assertEquals(2, vm.state.value.nodes.size)
        assertTrue("완성 배지", vm.state.value.nodes.first { it.clientUuid == "c1" }.completed)
        assertFalse(vm.state.value.nodes.first { it.clientUuid == "c2" }.completed)
    }

    @Test fun `루트 챕터 추가는 형제 max position+1 을 자동 부여한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            tree = listOf(node("c1", null, 0), node("c2", null, 1))
        }
        val vm = BookDetailVm(repo, bookUuid, { "new-uuid" })
        advanceUntilIdle()

        vm.onAddChapter("3장", parentClientUuid = null)
        advanceUntilIdle()

        val staged = repo.stagedChapters.single()
        assertEquals("new-uuid", staged.uuid)
        assertEquals(bookUuid, staged.bookUuid)
        assertEquals(null, staged.parent)
        assertEquals("형제 최대 position(1)+1", 2, staged.position)
        assertEquals("3장", staged.title)
    }

    @Test fun `형제가 없으면 position 0 을 부여한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { tree = emptyList() }
        val vm = BookDetailVm(repo, bookUuid, { "new-uuid" })
        advanceUntilIdle()

        vm.onAddChapter("첫장", parentClientUuid = null)
        advanceUntilIdle()

        assertEquals(0, repo.stagedChapters.single().position)
    }

    @Test fun `하위 챕터 추가는 같은 부모 형제만으로 position 을 계산한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            tree = listOf(
                node("c1", null, 0),
                node("c1a", "c1", 0),   // c1 의 자식 1개(position 0)
                node("c2", null, 1),
            )
        }
        val vm = BookDetailVm(repo, bookUuid, { "child-uuid" })
        advanceUntilIdle()

        vm.onAddChapter("c1 두번째 자식", parentClientUuid = "c1")
        advanceUntilIdle()

        val staged = repo.stagedChapters.single()
        assertEquals("c1", staged.parent)
        assertEquals("c1 자식 형제 max(0)+1", 1, staged.position)
    }

    @Test fun `챕터 추가 후 트리를 재로딩한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { tree = listOf(node("c1", null, 0)) }
        val vm = BookDetailVm(repo, bookUuid, { "u" })
        advanceUntilIdle()
        val before = repo.reloadCount

        vm.onAddChapter("새장")
        advanceUntilIdle()

        assertTrue(repo.reloadCount > before)
    }
}
