package xyz.junproject.readlog.vm.sync

import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.vm.ReadlogRepository
import kotlin.coroutines.cancellation.CancellationException

/**
 * 동기화 1왕복의 순수 로직 절단면 (T6 — Android/WorkManager 비종속).
 *
 * :data 의 [FlushOutcome]/[PullOutcome] 을 [SyncResult] 로 분류하고, flush→pull 을 순차 실행해 조합한다.
 * [SyncWorker][xyz.junproject.readlog.platform.work.SyncWorker] 는 이 엔진을 얇게 감싸 결과만 번역한다.
 *
 * 분류 계약(T6 기준소스 — 비재시도 Outcome=FAILURE, 전송성 오류=RETRY):
 *  · Success·PendingBlocked = SUCCESS
 *  · ServerUnreachable·HttpError(5xx) = RETRY
 *  · HttpError(비 5xx)·DomainFailure·MalformedResponse = FAILURE
 * PendingBlocked 가 SUCCESS 인 이유: 미전송분은 다음 즉시요청의 flush 가 처리하므로 이 왕복 재시도는 무의미.
 * FAILURE 는 이번 즉시요청 체인만 중단할 뿐 영구 실패가 아니다 — 주기 작업이 다음 주기에 재실행하므로
 * 자연 복구된다(단일 사용자·비긴급 동기화라 이 지연을 수용).
 */
object SyncEngine {

    fun classify(o: FlushOutcome): SyncResult = when (o) {
        is FlushOutcome.Success -> SyncResult.SUCCESS
        FlushOutcome.ServerUnreachable -> SyncResult.RETRY
        is FlushOutcome.HttpError -> if (o.status in 500..599) SyncResult.RETRY else SyncResult.FAILURE
        is FlushOutcome.DomainFailure -> SyncResult.FAILURE
        is FlushOutcome.MalformedResponse -> SyncResult.FAILURE
    }

    fun classify(o: PullOutcome): SyncResult = when (o) {
        is PullOutcome.Success -> SyncResult.SUCCESS
        is PullOutcome.PendingBlocked -> SyncResult.SUCCESS
        PullOutcome.ServerUnreachable -> SyncResult.RETRY
        is PullOutcome.HttpError -> if (o.status in 500..599) SyncResult.RETRY else SyncResult.FAILURE
        is PullOutcome.DomainFailure -> SyncResult.FAILURE
        is PullOutcome.MalformedResponse -> SyncResult.FAILURE
    }

    /** 우선순위 RETRY > FAILURE > SUCCESS — 전송성 오류가 하나라도 있으면 백오프 재시도를 유지한다. */
    fun combine(flush: SyncResult, pull: SyncResult): SyncResult = when {
        flush == SyncResult.RETRY || pull == SyncResult.RETRY -> SyncResult.RETRY
        flush == SyncResult.FAILURE || pull == SyncResult.FAILURE -> SyncResult.FAILURE
        else -> SyncResult.SUCCESS
    }

    /**
     * flush() → pull() 순차 실행 후 조합. 예외는 방치하지 않고 RETRY 로 흡수한다(백오프 재시도).
     * flush 예외 시 pull 도달 전 중단(catch 가 전체 시퀀스를 감쌈). 코루틴 취소는 그대로 전파.
     */
    suspend fun run(repo: ReadlogRepository): SyncResult =
        try {
            combine(classify(repo.flush()), classify(repo.pull()))
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            SyncResult.RETRY
        }
}
