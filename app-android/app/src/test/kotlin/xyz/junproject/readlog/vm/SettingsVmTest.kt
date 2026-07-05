package xyz.junproject.readlog.vm

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.support.FakeServerUrlStore
import xyz.junproject.readlog.vm.support.FakeTokenStore
import xyz.junproject.readlog.vm.support.MainDispatcherRule

/**
 * SettingsVm blind 테스트 (spec §1 URL·토큰 저장·전체 재동기화 pending 가드).
 *
 * ── 구현자 전제(§구현자 전제 P-SettingsVm) ──
 *  interface TokenStore { suspend fun getToken(): String?; suspend fun setToken(token: String) }
 *  interface ServerUrlStore { suspend fun getUrl(): String?; suspend fun setUrl(url: String) }
 *  class SettingsVm(repo: ReadlogRepository, tokenStore: TokenStore, urlStore: ServerUrlStore) : ViewModel()
 *    val state: StateFlow<SettingsUiState>
 *    data class SettingsUiState(serverUrl="", token="", message=null, resyncing=false)
 *    fun onSaveUrl(url: String)      // urlStore.setUrl → state.serverUrl
 *    fun onSaveToken(token: String)  // tokenStore.setToken → state.token
 *    fun onFullResync()              // pending = repo.pendingCount(); FullResync.evaluate(pending):
 *                                    //   Rejected → 거부 메시지(pendingCount 포함), repo.fullResync() 호출 안 함
 *                                    //   Allowed  → repo.fullResync() 호출 → PullOutcome 메시지
 *  init{}: urlStore.getUrl()·tokenStore.getToken() 로 초기 상태 시드.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsVmTest {

    @get:Rule val mainRule = MainDispatcherRule()

    @Test fun `초기화는 저장된 URL·토큰을 로드한다`() = runTest(mainRule.dispatcher.scheduler) {
        val vm = SettingsVm(FakeReadlogRepository(), FakeTokenStore("tok-123"), FakeServerUrlStore("https://readlog.example"))
        advanceUntilIdle()

        assertEquals("https://readlog.example", vm.state.value.serverUrl)
        assertEquals("tok-123", vm.state.value.token)
    }

    @Test fun `URL 저장은 저장소에 쓰고 상태를 갱신한다`() = runTest(mainRule.dispatcher.scheduler) {
        val urlStore = FakeServerUrlStore()
        val vm = SettingsVm(FakeReadlogRepository(), FakeTokenStore(), urlStore)
        advanceUntilIdle()

        vm.onSaveUrl("https://new.example")
        advanceUntilIdle()

        assertEquals(1, urlStore.saveCount)
        assertEquals("https://new.example", vm.state.value.serverUrl)
    }

    @Test fun `토큰 저장은 TokenStore(Keystore fake)에 위임한다`() = runTest(mainRule.dispatcher.scheduler) {
        val tokenStore = FakeTokenStore()
        val vm = SettingsVm(FakeReadlogRepository(), tokenStore, FakeServerUrlStore())
        advanceUntilIdle()

        vm.onSaveToken("new-token")
        advanceUntilIdle()

        assertEquals(1, tokenStore.saveCount)
    }

    @Test fun `공개 http URL 저장은 거부되고 저장소에 쓰지 않는다(https 강제)`() = runTest(mainRule.dispatcher.scheduler) {
        val urlStore = FakeServerUrlStore()
        val vm = SettingsVm(FakeReadlogRepository(), FakeTokenStore(), urlStore)
        advanceUntilIdle()

        vm.onSaveUrl("http://public.example")
        advanceUntilIdle()

        assertEquals("저장 거부", 0, urlStore.saveCount)
        assertTrue("https 안내", vm.state.value.message?.contains("https") == true)
    }

    @Test fun `사설대역·localhost http URL 은 허용되어 저장된다`() = runTest(mainRule.dispatcher.scheduler) {
        val urlStore = FakeServerUrlStore()
        val vm = SettingsVm(FakeReadlogRepository(), FakeTokenStore(), urlStore)
        advanceUntilIdle()

        vm.onSaveUrl("http://192.168.0.10:8080")
        advanceUntilIdle()

        assertEquals(1, urlStore.saveCount)
        assertEquals("http://192.168.0.10:8080", vm.state.value.serverUrl)
    }

    @Test fun `malformed URL 저장은 거부된다`() = runTest(mainRule.dispatcher.scheduler) {
        val urlStore = FakeServerUrlStore()
        val vm = SettingsVm(FakeReadlogRepository(), FakeTokenStore(), urlStore)
        advanceUntilIdle()

        vm.onSaveUrl("not a url")
        advanceUntilIdle()

        assertEquals("저장 거부", 0, urlStore.saveCount)
        assertTrue("형식 안내", vm.state.value.message?.contains("형식") == true)
    }

    @Test fun `전체 재동기화는 pending 이 있으면 거부하고 fullResync 를 호출하지 않는다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply { pending = 3 }
        val vm = SettingsVm(repo, FakeTokenStore(), FakeServerUrlStore())
        advanceUntilIdle()

        vm.onFullResync()
        advanceUntilIdle()

        assertFalse("fullResync 미호출", repo.calls.contains("fullResync"))
        assertTrue("거부 메시지에 pending 수 포함", vm.state.value.message?.contains("3") == true)
    }

    @Test fun `pending 이 0 이면 전체 재동기화를 수행한다`() = runTest(mainRule.dispatcher.scheduler) {
        val repo = FakeReadlogRepository().apply {
            pending = 0
            fullResyncResult = PullOutcome.Success(newCursor = 500, applied = 40, skipped = 0)
        }
        val vm = SettingsVm(repo, FakeTokenStore(), FakeServerUrlStore())
        advanceUntilIdle()

        vm.onFullResync()
        advanceUntilIdle()

        assertTrue("fullResync 호출", repo.calls.contains("fullResync"))
        assertTrue("완료 메시지", vm.state.value.message?.contains("완료") == true)
        assertFalse(vm.state.value.resyncing)
    }
}
