package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LWW 클라 시계 단조 클램프 (definition §2·§6 C-11 · design §3·§4).
 *
 * clientUpdatedAt = max(시스템 시각, 직전 로컬 값 + 1ms).
 * 시계 정지·역행에도 반환값은 항상 strictly 증가(단일 기기 LWW 비교 기준의 단조성 보장).
 */
class MonotonicClockTest {

    @Test
    fun `첫 호출은 벽시계 값을 그대로 반환한다`() {
        var wall = Fx.t(10)
        val clock = MonotonicClock({ wall })
        assertEquals(Fx.t(10), clock.now())
    }

    @Test
    fun `같은 벽시계 값이 연속이면 1ms 씩 강제 전진한다`() {
        var wall = Fx.t(10)
        val clock = MonotonicClock({ wall })
        val a = clock.now()      // 10
        val b = clock.now()      // 정지 → a + 1ms
        assertEquals(a.plusMillis(1), b)
        assertTrue(b.isAfter(a))
    }

    @Test
    fun `벽시계가 역행해도 반환값은 계속 증가한다`() {
        var wall = Fx.t(10)
        val clock = MonotonicClock({ wall })
        val a = clock.now()      // 10
        wall = Fx.t(5)           // 역행
        val b = clock.now()      // a + 1ms
        wall = Fx.t(3)           // 더 역행
        val c = clock.now()      // b + 1ms
        assertTrue("역행에도 단조", b.isAfter(a))
        assertTrue(c.isAfter(b))
        assertEquals(a.plusMillis(1), b)
        assertEquals(b.plusMillis(1), c)
    }

    @Test
    fun `벽시계가 크게 전진하면 그 값을 채택한다(불필요한 1ms 누적 없음)`() {
        var wall = Fx.t(10)
        val clock = MonotonicClock({ wall })
        val a = clock.now()      // 10
        wall = Fx.t(100)         // 큰 전진
        val b = clock.now()      // max(100, a+1ms) = 100
        assertEquals(Fx.t(100), b)
    }
}
