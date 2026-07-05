package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * 정리(entry) 완성 판정과 completedAt — 서버 set-once 미러링 (definition §2·§6 C-11, design I3·§3).
 *
 * - one_line 이 비어있지 않음 = 완성(I3). blank/null = 미완성 — 단 **completedAt 로컬 값은 유지**:
 *   서버 트리거가 완성 취소에도 completed_at 을 보존(set-once)하므로, 로컬이 null 로 지우면
 *   취소→재완성 흐름에서 원 시각이 소실되고 다음 pull 까지 서버와 불일치한다(루프2 F2-1).
 *   (V2 CHECK 는 one_line⇒completed_at 단방향 — "미완성+completedAt 잔존"은 유효 상태다.)
 * - 완성 결과일 때:
 *     · previousCompletedAt != null → **그대로 유지**(재완성 포함). 서버가 completed_at 을 set-once 로
 *       원값 보존하므로 클라도 같은 결론을 내야 pull 수렴 전 불일치가 생기지 않는다.
 *     · previousCompletedAt == null → now(최초 완성 전이 — 서버 COMPLETED_AT_REQUIRED 계약과 일치).
 * - previousOneLine 은 판정에 쓰지 않는다: set-once 결론은 previousCompletedAt 의 존재 여부만으로 결정된다
 *   (previousOneLine 이 blank 인데 completedAt 이 잔존하는 불일치 상태에서도 원값을 보존해야 하므로).
 *   blind 시그니처 계약 유지를 위해 파라미터만 존치(R6).
 */
object EntryCompletion {

    fun resolveCompletedAt(
        @Suppress("UNUSED_PARAMETER") previousOneLine: String?, // 미사용: set-once 판정은 previousCompletedAt 으로 충분(R6)
        previousCompletedAt: Instant?,
        newOneLine: String?,
        now: Instant,
    ): Instant? {
        if (newOneLine.isNullOrBlank()) return previousCompletedAt // 미완성이어도 원값 보존(서버 set-once 미러 — F2-1)
        return previousCompletedAt ?: now                 // set-once: 원값 보존, 없으면 최초 전이 now
    }
}
