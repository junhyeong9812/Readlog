package xyz.junproject.readlog.domain

/**
 * 전체 재동기화 가드 (definition §2·§6 C-12, design §5).
 *
 * afterSeq=0 전체 재동기화(로컬 재구축)는 push 안 된 pending 이 있으면 거부한다 —
 * 서버 echo 가 미전송 로컬 편집을 덮어 유실시키기 때문. pending 0 일 때만 허용.
 */
sealed interface FullResyncDecision {
    data object Allowed : FullResyncDecision
    data class Rejected(val pendingCount: Int) : FullResyncDecision
}

object FullResync {
    fun evaluate(pendingCount: Int): FullResyncDecision =
        if (pendingCount > 0) FullResyncDecision.Rejected(pendingCount) else FullResyncDecision.Allowed
}
