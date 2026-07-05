package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * batch 오류 계약 (definition §2·§4 · spec 계약상세·D3-6 · 트리 쓰기 규칙).
 *
 * - 항목 실패(참조 해석 실패 등)는 그 항목만 실패, 뒤 항목 계속, 배열 순서 보존.
 * - malformed JSON · 잘못된 entity enum → 400 INVALID_REQUEST(전체 거부).
 * - 트리 규칙: 자기참조·조상 순환 → CHAPTER_CYCLE / 깊이>5 → CHAPTER_DEPTH_EXCEEDED.
 * - 관계 이동 제한: chapter 의 book 변경·fragment/entry 의 타책 챕터 이동 → FAILED INVALID_REQUEST.
 */
class SyncBatchErrorTest : SyncTestBase() {

    @Test
    fun `참조 해석 실패 항목만 SYNC_REF_NOT_FOUND 로 실패하고 뒤 항목은 계속되며 순서가 보존된다`() {
        val orphanFragment = UUID.randomUUID()
        val book = UUID.randomUUID()
        val res = postBatch(
            item("FRAGMENT", orphanFragment, cua(1), mapOf("chapterClientUuid" to UUID.randomUUID().toString(), "kind" to "THOUGHT", "memo" to "고아 조각")),
            item("BOOK", book, cua(1), mapOf("title" to "뒤 항목", "author" to null)),
        )
        assertEquals(200, res.response.status)
        val f = resultOf(res, orphanFragment)
        assertEquals("FAILED", f["result"])
        assertEquals("SYNC_REF_NOT_FOUND", f["code"])
        assertEquals("OK", resultCode(res, book), "앞 항목 실패가 뒤 항목을 막지 않는다")
        // 배열 순서 보존
        val order = resultsOf(res).map { it["clientUuid"] }
        assertEquals(listOf(orphanFragment.toString(), book.toString()), order, "응답은 요청 순서를 보존한다")
    }

    @Test
    fun `malformed JSON 은 400 INVALID_REQUEST 로 전체 거부된다`() {
        val res = postBatchRaw("""{ "items": [ { "entity": "BOOK", """)  // 잘린 본문
        assertEquals(400, res.response.status)
        assertEquals("INVALID_REQUEST", errorCode(res))
    }

    @Test
    fun `알 수 없는 entity enum 은 400 INVALID_REQUEST 로 전체 거부된다`() {
        // entity 는 처리 분기 판별자 — 알 수 없는 값은 라우팅 불가라 항목단위가 아닌 전체 400
        val res = postBatch(
            item("BOGUS", UUID.randomUUID(), cua(1), mapOf("title" to "x")),
        )
        assertEquals(400, res.response.status)
        assertEquals("INVALID_REQUEST", errorCode(res))
    }

    @Test
    fun `자기 자신을 parent 로 지정한 CHAPTER 는 CHAPTER_CYCLE 로 실패한다`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "자기참조책")
        val self = UUID.randomUUID()
        val res = postBatch(
            item("CHAPTER", self, cua(1), mapOf(
                "bookClientUuid" to bookUuid.toString(), "parentClientUuid" to self.toString(),
                "position" to 1, "title" to "자기참조",
            )),
        )
        assertNotEquals("OK", resultCode(res, self))
        assertEquals("CHAPTER_CYCLE", resultOf(res, self)["code"])
    }

    @Test
    fun `조상 순환을 만드는 parent 재지정은 CHAPTER_CYCLE 로 실패한다`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "순환책")
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        // a(root) → b(parent a)  (부모 우선 배치)
        postBatch(
            item("CHAPTER", a, cua(1), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "A")),
            item("CHAPTER", b, cua(1), mapOf("bookClientUuid" to bookUuid.toString(), "parentClientUuid" to a.toString(), "position" to 1, "title" to "B")),
        )
        // a 의 parent 를 b 로 → a→b→a 순환
        val res = postBatch(
            item("CHAPTER", a, cua(2), mapOf("bookClientUuid" to bookUuid.toString(), "parentClientUuid" to b.toString(), "position" to 1, "title" to "A")),
        )
        assertNotEquals("OK", resultCode(res, a))
        assertEquals("CHAPTER_CYCLE", resultOf(res, a)["code"])
    }

    @Test
    fun `깊이 6 챕터 생성은 CHAPTER_DEPTH_EXCEEDED 로 실패한다(상한 5)`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "깊이책")
        val c = Array(6) { UUID.randomUUID() }
        // c0(depth1) .. c4(depth5) — 상한 이내, 부모 우선 배치로 한 요청에
        val chain = (0..4).map { i ->
            val payload = mutableMapOf<String, Any?>("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "L$i")
            if (i > 0) payload["parentClientUuid"] = c[i - 1].toString()
            item("CHAPTER", c[i], cua(1), payload)
        }.toTypedArray()
        val built = postBatch(*chain)
        (0..4).forEach { assertEquals("OK", resultCode(built, c[it]), "깊이 ${it + 1} 는 허용") }

        // c5(depth6) → 초과
        val res = postBatch(
            item("CHAPTER", c[5], cua(2), mapOf("bookClientUuid" to bookUuid.toString(), "parentClientUuid" to c[4].toString(), "position" to 1, "title" to "L5")),
        )
        assertNotEquals("OK", resultCode(res, c[5]))
        assertEquals("CHAPTER_DEPTH_EXCEEDED", resultOf(res, c[5])["code"])
    }

    @Test
    fun `CHAPTER 의 소속 book 변경 시도는 FAILED INVALID_REQUEST 이다`() {
        val bookX = UUID.randomUUID(); val bookY = UUID.randomUUID()
        val xId = insertBook(uuid = bookX, title = "책X")
        insertBook(uuid = bookY, title = "책Y")
        val ch = UUID.randomUUID()
        insertChapter(bookId = xId, position = 1, uuid = ch, title = "X소속")

        val res = postBatch(
            item("CHAPTER", ch, cua(9), mapOf("bookClientUuid" to bookY.toString(), "position" to 1, "title" to "옮기기시도")),
        )
        assertEquals("FAILED", resultCode(res, ch))
        assertEquals("INVALID_REQUEST", resultOf(res, ch)["code"])
    }

    @Test
    fun `fragment 를 타 책 챕터로 이동하려는 upsert 는 FAILED INVALID_REQUEST 이다`() {
        val bookX = UUID.randomUUID(); val bookY = UUID.randomUUID()
        val xId = insertBook(uuid = bookX, title = "책X")
        val yId = insertBook(uuid = bookY, title = "책Y")
        val chX = UUID.randomUUID(); val chY = UUID.randomUUID()
        val chXId = insertChapter(bookId = xId, position = 1, uuid = chX)
        insertChapter(bookId = yId, position = 1, uuid = chY)
        val frag = UUID.randomUUID()
        insertFragment(chapterId = chXId, uuid = frag)

        // chX(책X) 소속 fragment 를 chY(책Y) 로 이동 시도
        val res = postBatch(
            item("FRAGMENT", frag, cua(9), mapOf("chapterClientUuid" to chY.toString(), "kind" to "THOUGHT", "memo" to "이동시도")),
        )
        assertEquals("FAILED", resultCode(res, frag))
        assertEquals("INVALID_REQUEST", resultOf(res, frag)["code"])
    }
}
