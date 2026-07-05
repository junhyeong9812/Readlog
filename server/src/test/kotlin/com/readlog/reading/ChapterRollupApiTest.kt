package com.readlog.reading

import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * GET /api/v1/chapters/{id} — 챕터 상세 + 롤업.
 * 응답 계약(design §4): {chapter, fragments, entry, rollup:{total, done, oneLines:[…]}}
 * definition §4 롤업 규칙: 재료 = **직계 하위**의 완성 one_line 만(미완성 하위 제외·손자 제외), position 순.
 */
class ChapterRollupApiTest : ReadingApiTestBase() {

    @Test
    fun `롤업은 직계 하위의 완성 one_line 만 position 순으로 모은다`() {
        val book = insertBook()
        val parent = insertChapter(book, position = 1, title = "상위챕터")
        insertEntry(parent, oneLine = "상위 자신의 압축")   // 상위 자신의 entry

        // 직계 하위 4개 (position 순: cA, cB, cC, cD)
        val cA = insertChapter(book, parentId = parent, position = 1, title = "cA")
        val cB = insertChapter(book, parentId = parent, position = 2, title = "cB")
        val cC = insertChapter(book, parentId = parent, position = 3, title = "cC")
        insertChapter(book, parentId = parent, position = 4, title = "cD")   // entry 없음(미완성)
        insertEntry(cA, oneLine = "A")                       // 완성
        insertEntry(cB, oneLine = "B")                       // 완성
        insertEntry(cC, oneLine = null)                      // entry 있으나 미완성
        // 손자(cA 하위) 완성 — 롤업 재료에서 제외되어야 함
        val gc = insertChapter(book, parentId = cA, position = 1, title = "손자")
        insertEntry(gc, oneLine = "G")

        mockMvc.perform(get("/api/v1/chapters/{id}", parent))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chapter.id").value(parent))
            .andExpect(jsonPath("$.entry.oneLine").value("상위 자신의 압축"))
            // 직계 하위 4개(cA~cD), 완성 2개(cA,cB)
            .andExpect(jsonPath("$.rollup.total").value(4))
            .andExpect(jsonPath("$.rollup.done").value(2))
            // 완성 직계의 one_line 만, position 순 (손자 G·미완성 제외)
            .andExpect(jsonPath("$.rollup.oneLines.length()").value(2))
            .andExpect(jsonPath("$.rollup.oneLines[0]").value("A"))
            .andExpect(jsonPath("$.rollup.oneLines[1]").value("B"))
    }

    @Test
    fun `fragments 는 미삭제 조각만 담고 entry 를 함께 반환한다`() {
        val book = insertBook()
        val ch = insertChapter(book, position = 1)
        insertEntry(ch, oneLine = "압축문장")
        insertFragment(ch)                      // 활성
        insertFragment(ch)                      // 활성
        val deleted = insertFragment(ch)        // soft-delete
        softDeleteFragment(deleted)

        mockMvc.perform(get("/api/v1/chapters/{id}", ch))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chapter.id").value(ch))
            .andExpect(jsonPath("$.fragments.length()").value(2))
            .andExpect(jsonPath("$.entry.oneLine").value("압축문장"))
    }
}
