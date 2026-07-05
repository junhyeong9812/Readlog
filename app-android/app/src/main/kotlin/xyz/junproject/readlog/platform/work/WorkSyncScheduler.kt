package xyz.junproject.readlog.platform.work

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import xyz.junproject.readlog.vm.sync.SyncScheduler
import java.util.concurrent.TimeUnit

/**
 * [SyncScheduler] 의 WorkManager 구현 (T6).
 *
 *  · [ensurePeriodic] — 15분 주기(WorkManager 최소 주기=900_000ms)·CONNECTED 제약·지수 백오프 유일 작업을
 *    UPDATE 로 등록(재호출해도 중복 없이 id 보존 + 배포 후 바뀐 주기·제약을 기존 작업에 반영 — WorkManager 2.10).
 *    트레이드오프: KEEP 는 갱신된 스케줄을 무시해 옛 주기·제약을 고수하므로, 배포로 바뀐 정책 반영을 위해 UPDATE 선택.
 *  · [requestImmediate] — 쓰기 직후 즉시 동기화. 초기지연 10s 디바운스 창 + CONNECTED 제약을 REPLACE 로 등록
 *    (연속 쓰기의 이전 예약을 대체 → 마지막 1회만 실행). 10s 근거: 연속 입력 버스트를 1회 flush 로 흡수(디바운스).
 *    배터리: 제약 위반 스케줄 금지(Doze 존중, exact alarm 불사용).
 */
class WorkSyncScheduler(private val workManager: WorkManager) : SyncScheduler {

    private val connectedOnly = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override fun ensurePeriodic() {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(connectedOnly)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    override fun requestImmediate() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(10, TimeUnit.SECONDS)
            .setConstraints(connectedOnly)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.DEFAULT_BACKOFF_DELAY_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .build()
        workManager.enqueueUniqueWork(IMMEDIATE_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    companion object {
        const val PERIODIC_NAME = "readlog-sync-periodic"
        const val IMMEDIATE_NAME = "readlog-sync-immediate"
    }
}
