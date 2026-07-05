package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 전체 재동기화 가드 (definition §2·§6 C-12 · design §5).
 *
 * afterSeq=0 전체 재동기화(로컬 재구축)는 push 안 된 pending 이 있으면 거부한다 —
 * 그렇지 않으면 서버 echo 가 미전송 로컬 편집을 덮어 유실시킨다. pending 0 일 때만 허용.
 */
class FullResyncGuardTest {

    @Test
    fun `pending 이 있으면 전체 재동기화를 거부한다`() {
        val decision = FullResync.evaluate(pendingCount = 3)
        assertTrue(decision is FullResyncDecision.Rejected)
        assertEquals(3, (decision as FullResyncDecision.Rejected).pendingCount)
    }

    @Test
    fun `pending 이 없으면 전체 재동기화를 허용한다`() {
        assertEquals(FullResyncDecision.Allowed, FullResync.evaluate(pendingCount = 0))
    }
}
