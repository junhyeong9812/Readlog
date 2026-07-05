package com.readlog.reading

import org.hamcrest.Matchers.hasItem
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * GET /api/v1/books — 책 목록 + 진행률.
 * 응답 계약(design §4): [{id, clientUuid, title, author, progress}], progress = 완성 챕터/전체.
 * 목록은 전역이라 다른 테스트 데이터가 섞일 수 있어 **내 book id 로 필터**해서 assert 한다.
 * progress 표현은 {done, total} 객체로 가정(전제) — over-constrain 회피를 위해 done/total 값만 확인.
 */
class BookListApiTest : ReadingApiTestBase() {

    @Test
    fun `progress 는 완성 챕터 수와 전체 챕터 수를 담는다`() {
        val book = insertBook(title = "진행률책")
        val c1 = insertChapter(book, position = 1)
        insertChapter(book, position = 2)
        insertChapter(book, position = 3)
        insertChapter(book, position = 4)
        insertEntry(c1, oneLine = "완성")     // 4개 중 1개만 완성

        mockMvc.perform(get("/api/v1/books"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.id == %d)].id", book).value(hasItem(book.toInt())))
            .andExpect(jsonPath("$[?(@.id == %d)].progress.done", book).value(hasItem(1)))
            .andExpect(jsonPath("$[?(@.id == %d)].progress.total", book).value(hasItem(4)))
    }
}
