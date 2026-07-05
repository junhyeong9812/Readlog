package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * LWW 단조 클라 시계 (definition §2·§6 C-11, design §3·§4).
 *
 * clientUpdatedAt = max(벽시계, 직전 반환값 + 1ms). 시계 정지·역행에도 반환값은 항상 strictly 증가 →
 * 단일 기기 LWW 비교 기준의 단조성을 보장한다. @Synchronized 로 코루틴 동시 호출에도 단조 유지.
 *
 * @param initialLast 시드 값 — 앱 시작 시 DB 의 max(clientUpdatedAt) 를 주입해(p03) 재시작 후에도
 *   과거로 되감기지 않도록 단조성을 이어간다. null 이면 미시드(첫 호출은 벽시계 그대로, R5).
 */
class MonotonicClock(
    private val wallClock: () -> Instant,
    initialLast: Instant? = null,
) {
    private var last: Instant? = initialLast

    @Synchronized
    fun now(): Instant {
        val wall = wallClock()
        val previous = last
        val next = if (previous == null) wall else maxOf(wall, previous.plusMillis(1))
        last = next
        return next
    }
}
