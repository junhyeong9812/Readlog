package xyz.junproject.readlog.vm

import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome

/**
 * 동기화 결과 → 사용자 메시지 매핑 순수 함수 (spec §1). 문구는 로컬라이즈 자유이나 **의미 키워드**를 계약한다:
 * 성공="완료", 오프라인="오프라인"|"연결", 401="인증"|"로그인", 기타 HTTP="서버"+상태코드,
 * DomainFailure="오류"|"복구", MalformedResponse="업데이트"(앱 업데이트 안내).
 *
 * combined 우선순위: Malformed > 오프라인 > HttpError > Domain > 성공 (낮은 rank 가 우선).
 */
object SyncMessage {

    private const val OFFLINE = "오프라인 상태입니다. 네트워크 연결을 확인하세요."
    private const val DOMAIN = "동기화 오류가 발생했습니다. 복구가 필요합니다."
    private const val UPDATE = "서버 응답을 해석할 수 없습니다. 앱 업데이트가 필요합니다."

    private fun http(status: Int): String =
        if (status == 401) "인증이 만료되었습니다. 다시 로그인해 주세요."
        else "서버 오류가 발생했습니다 (상태 $status)."

    fun forFlush(o: FlushOutcome): String = rankFlush(o).second
    fun forPull(o: PullOutcome): String = rankPull(o).second

    /** flush·pull 결과를 하나의 메시지로 — 우선순위 rank 가 낮은(더 중요한) 쪽을 노출. */
    fun combined(flush: FlushOutcome, pull: PullOutcome): String {
        val f = rankFlush(flush)
        val p = rankPull(pull)
        return if (f.first <= p.first) f.second else p.second
    }

    // rank: Malformed=0, 오프라인=1, HttpError=2, Domain=3, 성공=4
    private fun rankFlush(o: FlushOutcome): Pair<Int, String> = when (o) {
        is FlushOutcome.MalformedResponse -> 0 to UPDATE
        FlushOutcome.ServerUnreachable -> 1 to OFFLINE
        is FlushOutcome.HttpError -> 2 to http(o.status)
        is FlushOutcome.DomainFailure -> 3 to DOMAIN
        is FlushOutcome.Success -> 4 to "동기화 완료 (${o.applied}건 반영)"
    }

    private fun rankPull(o: PullOutcome): Pair<Int, String> = when (o) {
        is PullOutcome.MalformedResponse -> 0 to UPDATE
        PullOutcome.ServerUnreachable -> 1 to OFFLINE
        is PullOutcome.HttpError -> 2 to http(o.status)
        is PullOutcome.DomainFailure -> 3 to DOMAIN
        // 전체 재동기화 mutex 내부 재검사 거부(R4) — fullResync 전용, forPull 로만 노출된다.
        is PullOutcome.PendingBlocked ->
            3 to "미전송 ${o.pendingCount}건이 있어 전체 재동기화를 할 수 없습니다. 먼저 동기화하세요."
        is PullOutcome.Success -> 4 to "동기화 완료 (${o.applied}건 반영)"
    }
}
