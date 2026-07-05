package xyz.junproject.readlog.vm.support

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * viewModelScope(= Dispatchers.Main.immediate)를 테스트 [StandardTestDispatcher]로 대체하는 JUnit 룰.
 *
 * ── 구현자 전제 ──
 *  · 4개 ViewModel 은 androidx.lifecycle.ViewModel 을 상속하고 비동기 로드/저장을 viewModelScope 에서 돈다.
 *    StandardTestDispatcher 라 launch 는 즉시 실행되지 않으며, 각 테스트는 runTest{}+advanceUntilIdle() 로 소비한다.
 *  · :app testImplementation 에 libs.kotlinx.coroutines.test 추가 필요(현재 junit 만 있음).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher(),
) : TestWatcher() {
    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)
    override fun finished(description: Description) = Dispatchers.resetMain()
}
