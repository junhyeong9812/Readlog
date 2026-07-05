package xyz.junproject.readlog

import android.app.Application
import androidx.work.Configuration
import xyz.junproject.readlog.platform.AppContainer

/**
 * 앱 프로세스 진입점 — 수동 DI 컨테이너([AppContainer])를 1회 조립해 전역 노출한다.
 * (Hilt 미사용 — 화면 4·VM 4 규모라 수동 배선으로 충분, definition §2.)
 *
 * [Configuration.Provider] 구현으로 WorkManager 를 on-demand 초기화한다(T6): 첫 [androidx.work.WorkManager]
 * 접근 시 이 설정으로 자체 초기화되므로 기본 startup initializer 유무와 무관하게 동작한다.
 */
class ReadlogApplication : Application(), Configuration.Provider {
    val container: AppContainer by lazy { AppContainer(this) }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // T6: 앱 기동 시 주기 동기화(15분·네트워크 제약)를 유일 등록한다(UPDATE — 중복 없이 파라미터 변경 반영).
        container.syncScheduler.ensurePeriodic()
    }
}
