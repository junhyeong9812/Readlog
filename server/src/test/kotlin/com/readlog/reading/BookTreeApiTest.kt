package com.readlog.reading

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * GET /api/v1/books/{id} — 챕터 중첩 트리.
 * 응답 계약(design §4): {book, chapters:[{…, done, fragmentCount, children:[…]}]}
 * definition §4 "트리·롤업 조회": position 정렬 · 중첩 shape · done 배지(one_line 존재) · fragmentCount(deleted_at IS NULL만).
 */
class BookTreeApiTest : ReadingApiTestBase() {

    @Test
    fun `3단 트리를 position 순 중첩 shape 로 반환한다`() {
        val book = insertBook(title = "트리책")
        // 최상위 2개: root2 를 먼저(position=2) 넣어 정렬이 삽입순이 아닌 position 임을 증명
        val root2 = insertChapter(book, position = 2, title = "root2")
        val root1 = insertChapter(book, position = 1, title = "root1")
        // root1 의 자식 2개: child1b(pos2) 를 먼저 넣어 형제 정렬 검증
        val child1b = insertChapter(book, parentId = root1, position = 2, title = "child1b")
        val child1a = insertChapter(book, parentId = root1, position = 1, title = "child1a")
        // child1a 의 손자 1개 (깊이 3)
        val grand = insertChapter(book, parentId = child1a, position = 1, title = "grand")

        mockMvc.perform(get("/api/v1/books/{id}", book))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.book.id").value(book))
            // 최상위: position 순 (root1, root2)
            .andExpect(jsonPath("$.chapters.length()").value(2))
            .andExpect(jsonPath("$.chapters[0].id").value(root1))
            .andExpect(jsonPath("$.chapters[0].position").value(1))
            .andExpect(jsonPath("$.chapters[1].id").value(root2))
            .andExpect(jsonPath("$.chapters[1].position").value(2))
            // root1 의 자식: position 순 (child1a, child1b)
            .andExpect(jsonPath("$.chapters[0].children.length()").value(2))
            .andExpect(jsonPath("$.chapters[0].children[0].id").value(child1a))
            .andExpect(jsonPath("$.chapters[0].children[1].id").value(child1b))
            // 깊이 3: child1a 의 손자
            .andExpect(jsonPath("$.chapters[0].children[0].children.length()").value(1))
            .andExpect(jsonPath("$.chapters[0].children[0].children[0].id").value(grand))
            // root2 는 리프
            .andExpect(jsonPath("$.chapters[1].children.length()").value(0))
    }

    @Test
    fun `done 배지는 one_line 존재로 판정한다`() {
        val book = insertBook()
        val doneCh = insertChapter(book, position = 1, title = "완성챕터")
        val notDoneCh = insertChapter(book, position = 2, title = "미완성챕터")
        insertEntry(doneCh, oneLine = "한 문장 압축")     // 완성
        insertEntry(notDoneCh, oneLine = null)            // entry 는 있으나 one_line 없음 → 미완성

        mockMvc.perform(get("/api/v1/books/{id}", book))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chapters[0].id").value(doneCh))
            .andExpect(jsonPath("$.chapters[0].done").value(true))
            .andExpect(jsonPath("$.chapters[1].id").value(notDoneCh))
            .andExpect(jsonPath("$.chapters[1].done").value(false))
    }

    @Test
    fun `fragmentCount 는 미삭제 조각만 센다`() {
        val book = insertBook()
        val ch = insertChapter(book, position = 1)
        insertFragment(ch)                       // 활성
        insertFragment(ch)                       // 활성
        val deleted = insertFragment(ch)         // soft-delete 대상
        softDeleteFragment(deleted)

        mockMvc.perform(get("/api/v1/books/{id}", book))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chapters[0].id").value(ch))
            .andExpect(jsonPath("$.chapters[0].fragmentCount").value(2))
    }
}
