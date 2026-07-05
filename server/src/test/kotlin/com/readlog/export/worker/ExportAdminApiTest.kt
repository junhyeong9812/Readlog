package com.readlog.export.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * ★blind★ admin API(spec §2 ExportAdminController + definition §2/§4 admin 행 C-14).
 *
 * 계약:
 *  - GET /api/v1/admin/export-jobs?status= (기본 FAILED) → status 필터된 목록.
 *  - POST /api/v1/admin/export-jobs/{id}/retry → FAILED 만 허용(상태 조건부 UPDATE): FAILED→PENDING·attempts=0.
 *  - 비FAILED retry → 400 INVALID_REQUEST. 없는 id → 404 NOT_FOUND.
 *  - **동시 두 번째 retry 거부(D-9, 멱등 아님)**: 첫 retry 로 PENDING 이 된 뒤 재요청은 400(FAILED 아님).
 *
 * 구현자 전제(응답 JSON): 배열 원소는 최소 { id, bookId, status, attempts } (camelCase). 필터는 bookId 로 격리.
 */
class ExportAdminApiTest : ExportWorkerTestBase() {

    private val LIST = "/api/v1/admin/export-jobs"
    private fun retry(id: Long) =
        mockMvc.perform(post("$LIST/{id}/retry", id)).andReturn()

    @Test
    fun `FAILED 목록은 status 필터로 FAILED 잡만 준다`() {
        val book = seedBook("목록책")
        val f1 = seedJob(book, "실패1", status = "FAILED", attempts = 5)
        val f2 = seedJob(book, "실패2", status = "FAILED", attempts = 5)
        val done = seedJob(book, "완료", status = "DONE")
        val pending = seedJob(book, "대기", status = "PENDING")

        val res = mockMvc.perform(get(LIST).param("status", "FAILED")).andReturn()
        assertEquals(200, res.response.status)

        @Suppress("UNCHECKED_CAST")
        val list = objectMapper.readValue(res.response.contentAsString, List::class.java) as List<Map<String, Any?>>
        val mine = list.filter { (it["bookId"] as Number).toLong() == book }
        val ids = mine.map { (it["id"] as Number).toLong() }.toSet()

        assertEquals(setOf(f1, f2), ids, "내 책의 FAILED 잡만 목록에 나온다")
        assertTrue(mine.all { it["status"] == "FAILED" }, "모든 원소 status=FAILED")
        assertTrue(done !in ids && pending !in ids, "DONE·PENDING 은 제외")
    }

    @Test
    fun `FAILED 잡 retry 는 PENDING 으로 되돌리고 attempts 를 0 으로 리셋한다`() {
        val book = seedBook("재큐책")
        val job = seedJob(book, "실패", status = "FAILED", attempts = 5)

        val res = retry(job)
        assertEquals(200, res.response.status, "FAILED retry 는 성공")
        assertEquals("PENDING", jobStatus(job), "FAILED → PENDING")
        assertEquals(0, jobAttempts(job), "attempts 리셋(D-8)")
    }

    @Test
    fun `비 FAILED 잡 retry 는 INVALID_REQUEST 다`() {
        val book = seedBook("거부책")
        val done = seedJob(book, "완료", status = "DONE")

        mockMvc.perform(post("$LIST/{id}/retry", done))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
        assertEquals("DONE", jobStatus(done), "상태 조건부 UPDATE — DONE 은 그대로")
    }

    @Test
    fun `없는 잡 retry 는 404 NOT_FOUND 다`() {
        mockMvc.perform(post("$LIST/{id}/retry", 9_999_999_999L))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOT_FOUND"))
    }

    @Test
    fun `동시 두 번째 retry 는 거부된다(멱등 아님)`() {
        val book = seedBook("동시책")
        val job = seedJob(book, "실패", status = "FAILED", attempts = 5)

        // 첫 retry: FAILED → PENDING 성공.
        assertEquals(200, retry(job).response.status)
        assertEquals("PENDING", jobStatus(job))

        // 두 번째 retry: 이미 PENDING(FAILED 아님) → 조건부 UPDATE 0행 → 거부(D-9).
        mockMvc.perform(post("$LIST/{id}/retry", job))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
    }
}
