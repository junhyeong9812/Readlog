package xyz.junproject.readlog.vm

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 스트릭(연속 완성일) 순수 계산기 (spec §1). :domain 에 없어 vm 소유 순수 함수로 계약화한다.
 *
 * completedAts → zone 기준 LocalDate 집합 S(중복일 1회). anchor = today∈S 면 today,
 * 아니면 (today-1)∈S 면 today-1(오늘 미기록 유예), 둘 다 아니면 0. anchor 에서 하루씩 뒤로 S 에
 * 연속인 동안 카운트. (오늘 완성이 없어도 어제까지 이어졌으면 유지, 어제도 없으면 끊김)
 */
object StreakCalculator {

    val KST: ZoneId = ZoneId.of("Asia/Seoul")

    fun currentStreak(completedAts: List<Instant>, today: LocalDate, zone: ZoneId = KST): Int {
        val days: Set<LocalDate> = completedAts.map { it.atZone(zone).toLocalDate() }.toSet()
        var anchor: LocalDate = when {
            today in days -> today
            today.minusDays(1) in days -> today.minusDays(1)
            else -> return 0
        }
        var count = 0
        while (anchor in days) {
            count++
            anchor = anchor.minusDays(1)
        }
        return count
    }
}
