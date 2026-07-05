package com.readlog.reading

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * GET /api/v1/stats — 스트릭·훈련 통계.
 * 응답 계약(design §4): {currentStreak, lastCompletedDate, totalDone}
 * 집계 대상 = **현재 완성 상태**(one_line NOT NULL)인 entry 만, 날짜 = completed_at 의 Asia/Seoul date.
 * currentStreak = 오늘 또는 어제를 끝점으로 하는 역방향 연속 일수.
 *
 * 결정성: /stats 는 전역 집계라 각 테스트 시작 시 `DELETE FROM entry`(같은 @Transactional tx, 롤백)로
 * baseline 을 비우고 자기 데이터만 넣는다. 날짜는 "오늘(Asia/Seoul) 상대"로 삽입해 시간 flaky 를 피한다.
 * 전제: lastCompletedDate 는 ISO(yyyy-MM-dd) 문자열.
 */
class StatsApiTest : ReadingApiTestBase() {

    private fun clearEntries() = jdbc.update("DELETE FROM entry")

    private fun completedChapter(oneLine: String?, date: java.time.LocalDate, hour: Int = 12, minute: Int = 0) {
        val book = insertBook()
        val ch = insertChapter(book, position = 1)
        insertEntryWith(ch, oneLine, kstAt(date, hour, minute))
    }

    @Test
    fun `연속 이틀 완성이면 스트릭은 2다`() {
        clearEntries()
        completedChapter("완성", today.minusDays(1))
        completedChapter("완성", today.minusDays(2))

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.currentStreak").value(2))
            .andExpect(jsonPath("$.totalDone").value(2))
            .andExpect(jsonPath("$.lastCompletedDate").value(today.minusDays(1).toString()))
    }

    @Test
    fun `중간에 하루 빠지면 스트릭이 끊긴다`() {
        clearEntries()
        completedChapter("완성", today.minusDays(1))
        completedChapter("완성", today.minusDays(3))   // today-2 결번

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.currentStreak").value(1))
            .andExpect(jsonPath("$.totalDone").value(2))
            .andExpect(jsonPath("$.lastCompletedDate").value(today.minusDays(1).toString()))
    }

    @Test
    fun `같은 날 두 번 완성해도 스트릭 일수는 하루로 집계된다`() {
        clearEntries()
        completedChapter("완성1", today.minusDays(1))
        completedChapter("완성2", today.minusDays(1))   // 같은 날 두 번째 완성
        completedChapter("완성3", today.minusDays(2))

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.currentStreak").value(2))   // distinct 날짜 2개 (entry 3개 아님)
            .andExpect(jsonPath("$.totalDone").value(3))       // totalDone 은 완성 entry 수
            .andExpect(jsonPath("$.lastCompletedDate").value(today.minusDays(1).toString()))
    }

    @Test
    fun `완성 취소된 항목은 집계에서 제외된다`() {
        clearEntries()
        completedChapter("완성", today.minusDays(1))
        completedChapter(null, today)   // completed_at 은 오늘이지만 one_line NULL → 완성취소, 무시

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalDone").value(1))
            .andExpect(jsonPath("$.currentStreak").value(1))   // 오늘 무시 → 어제 끝점 1일
            .andExpect(jsonPath("$.lastCompletedDate").value(today.minusDays(1).toString()))
    }

    @Test
    fun `자정 경계는 Asia_Seoul 기준으로 날짜가 나뉜다`() {
        clearEntries()
        // 두 완성은 UTC 로는 같은 날(어제 15시대)이지만 KST 로는 오늘 00:30 / 어제 23:30 → 다른 날.
        completedChapter("완성", today, hour = 0, minute = 30)              // 오늘 00:30 KST
        completedChapter("완성", today.minusDays(1), hour = 23, minute = 30) // 어제 23:30 KST

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            // KST 기준 distinct 2일(오늘·어제) 연속 → 2. UTC 기준이면 1일로 붕괴(경계 검출).
            .andExpect(jsonPath("$.currentStreak").value(2))
            .andExpect(jsonPath("$.totalDone").value(2))
            .andExpect(jsonPath("$.lastCompletedDate").value(today.toString()))
    }

    @Test
    fun `완성이 없으면 스트릭과 완성수는 0이다`() {
        clearEntries()

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.currentStreak").value(0))
            .andExpect(jsonPath("$.totalDone").value(0))
    }
}
