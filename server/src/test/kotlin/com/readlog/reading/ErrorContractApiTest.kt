package com.readlog.reading

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * 통일 에러 계약.
 * 응답 계약(design §4 / definition §4 404행): {code, message} + 적절한 HTTP status.
 *  - 없는 book id  → 404 BOOK_NOT_FOUND
 *  - 없는 chapter id → 404 CHAPTER_NOT_FOUND
 *  - 숫자 아닌 path variable → 400 INVALID_REQUEST (타입 불일치 fallback)
 */
class ErrorContractApiTest : ReadingApiTestBase() {

    private val missingId = 9_999_999_999L   // 존재하지 않는 id (BIGINT 범위)

    @Test
    fun `없는 book 조회는 404 BOOK_NOT_FOUND 다`() {
        mockMvc.perform(get("/api/v1/books/{id}", missingId))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("BOOK_NOT_FOUND"))
            .andExpect(jsonPath("$.message").exists())
    }

    @Test
    fun `없는 chapter 조회는 404 CHAPTER_NOT_FOUND 다`() {
        mockMvc.perform(get("/api/v1/chapters/{id}", missingId))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("CHAPTER_NOT_FOUND"))
            .andExpect(jsonPath("$.message").exists())
    }

    @Test
    fun `숫자 아닌 book id 는 400 INVALID_REQUEST 다`() {
        mockMvc.perform(get("/api/v1/books/{id}", "abc"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
    }

    @Test
    fun `숫자 아닌 chapter id 는 400 INVALID_REQUEST 다`() {
        mockMvc.perform(get("/api/v1/chapters/{id}", "abc"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
    }
}
