package xyz.junproject.readlog.platform.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import xyz.junproject.readlog.ReadlogApplication
import xyz.junproject.readlog.vm.ReadlogRepository
import xyz.junproject.readlog.vm.sync.SyncEngine
import xyz.junproject.readlog.vm.sync.SyncResult

/**
 * 동기화 실행 어댑터 (T6) — [SyncEngine] 을 얇게 감싸 [SyncResult] 를 WorkManager 의 [Result] 로만 번역한다.
 *
 * 로직(분류·순차·예외흡수)은 전부 [SyncEngine] 에 격리되어 JVM 순수 테스트로 검증되고, 여기서는 번역만 한다:
 *  SUCCESS→success · RETRY→retry(백오프) · FAILURE→failure(재시도 중단).
 * 단, RETRY 가 [MAX_RETRY_ATTEMPTS] 회 이상 누적되면 failure 로 강등해 무한 백오프를 끊는다 — 서버 장기 장애 등에서
 * 백오프가 끝없이 늘어나는 것을 막고, 다음 주기 작업·다음 즉시요청이 자연스러운 재시도 경로가 된다.
 * SyncRepository mutex 가 유일 직렬화 지점이므로 Worker 는 추가 락을 걸지 않는다(수동 동기화와의 동시성은 기존 계약).
 *
 * @param repoProvider 리포지토리 획득자 — 기본은 앱 컨테이너 배선, 테스트가 가짜 repo 를 주입(3-인자).
 */
class SyncWorker @JvmOverloads constructor(
    appContext: Context,
    params: WorkerParameters,
    private val repoProvider: (Context) -> ReadlogRepository =
        { (it.applicationContext as ReadlogApplication).container.repository },
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result =
        when (SyncEngine.run(repoProvider(applicationContext))) {
            SyncResult.SUCCESS -> Result.success()
            // 재시도 상한 초과 시 failure 로 강등 — 무한 백오프 차단(다음 주기·다음 즉시요청이 자연 재시도 경로).
            SyncResult.RETRY -> if (runAttemptCount >= MAX_RETRY_ATTEMPTS) Result.failure() else Result.retry()
            SyncResult.FAILURE -> Result.failure()
        }

    companion object {
        /** RETRY 를 failure 로 강등하는 누적 시도 임계값(runAttemptCount 는 0-베이스 — 이 회차부터 상한 적용). */
        const val MAX_RETRY_ATTEMPTS = 5
    }
}
