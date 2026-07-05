package xyz.junproject.readlog.vm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 스트릭 순수 계산기 blind 테스트 (spec §1 "완성 entry completedAt KST distinct 연속").
 *
 * :domain 에 스트릭 계산기가 없으므로 vm 소유 순수 함수로 계약화한다(spec §1). 코루틴·Room 무관 —
 * completedAt(Instant) 리스트 + 기준일(today) 만으로 KST 기준 연속 완성일 수를 센다.
 *
 * ── 구현자 전제(§구현자 전제 P-스트릭) ──
 *  object StreakCalculator {
 *    val KST: ZoneId = ZoneId.of("Asia/Seoul")
 *    fun currentStreak(completedAts: List<Instant>, today: LocalDate, zone: ZoneId = KST): Int
 *  }
 *  규칙(계약): completedAts → zone 기준 LocalDate 집합 S(중복일 1회). anchor = today∈S 면 today,
 *    아니면 (today-1)∈S 면 today-1(오늘 미기록 유예), 둘 다 아니면 0. anchor 에서 하루씩 뒤로 S 에 연속인
 *    동안 카운트. (오늘 완성이 없어도 어제까지 이어졌으면 스트릭 유지, 어제도 없으면 끊김)
 */
class StreakCalculatorTest {

    private val kst: ZoneId = ZoneId.of("Asia/Seoul")
    private val today: LocalDate = LocalDate.of(2030, 6, 10)

    /** 해당 KST 날짜의 정오(12:00 KST)를 Instant 로. */
    private fun atKst(date: LocalDate): Instant =
        date.atTime(12, 0).atZone(kst).toInstant()

    @Test fun `빈 목록은 0`() {
        assertEquals(0, StreakCalculator.currentStreak(emptyList(), today, kst))
    }

    @Test fun `오늘 포함 연속 3일은 3`() {
        val ats = listOf(today, today.minusDays(1), today.minusDays(2)).map(::atKst)
        assertEquals(3, StreakCalculator.currentStreak(ats, today, kst))
    }

    @Test fun `오늘 미기록이라도 어제까지 연속이면 유예로 유지된다`() {
        val ats = listOf(today.minusDays(1), today.minusDays(2)).map(::atKst)
        assertEquals(2, StreakCalculator.currentStreak(ats, today, kst))
    }

    @Test fun `오늘도 어제도 없으면 0(끊김)`() {
        val ats = listOf(today.minusDays(2), today.minusDays(3)).map(::atKst)
        assertEquals(0, StreakCalculator.currentStreak(ats, today, kst))
    }

    @Test fun `중간 공백은 스트릭을 끊는다`() {
        // 오늘·어제만 연속, 그 앞은 하루 비어 끊김 → 2.
        val ats = listOf(today, today.minusDays(1), today.minusDays(3)).map(::atKst)
        assertEquals(2, StreakCalculator.currentStreak(ats, today, kst))
    }

    @Test fun `같은 날 여러 완성은 하루로만 센다(distinct)`() {
        val ats = listOf(
            today.atTime(9, 0).atZone(kst).toInstant(),
            today.atTime(21, 0).atZone(kst).toInstant(),
            today.minusDays(1).atTime(10, 0).atZone(kst).toInstant(),
        )
        assertEquals(2, StreakCalculator.currentStreak(ats, today, kst))
    }

    @Test fun `KST 경계 — UTC 자정 근처는 KST 날짜로 매핑된다`() {
        // 2030-06-09T15:30Z = 2030-06-10T00:30 KST(=today), 2030-06-08T16:00Z = 2030-06-09 KST.
        val ats = listOf(
            Instant.parse("2030-06-09T15:30:00Z"), // KST 06-10
            Instant.parse("2030-06-08T16:00:00Z"), // KST 06-09
        )
        assertEquals("KST 로 변환하면 오늘·어제 연속 2일", 2, StreakCalculator.currentStreak(ats, today, kst))
    }
}
