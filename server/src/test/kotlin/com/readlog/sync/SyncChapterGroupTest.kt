package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * CHAPTER 같은-책 연속 구간 그룹 트랜잭션 (definition §2·§4 · spec 계약상세·D3-3).
 *
 * - 그룹 = 배열에서 연속한 같은 책 CHAPTER — 단일 트랜잭션(DEFERRABLE position reorder 허용).
 * - 그룹 내 1개 오류 → 커밋 경계 예외 → 그룹 전체 GROUP_FAILED + DB 미적용, 그룹 밖은 계속.
 * - 책이 다르거나 비-CHAPTER 삽입 시 그룹 분리 → 앞/뒤 독립 처리.
 *
 * ★ 이 클래스는 실제 커밋 경계가 필수(SyncTestBase 가 @Transactional 미부착) — deferred 제약은
 *   커밋 때 검사되므로 롤백 트랜잭션 안에서는 reorder 통과/GROUP_FAILED 를 재현할 수 없다.
 */
class SyncChapterGroupTest : SyncTestBase() {

    @Test
    fun `같은 책 연속 CHAPTER 의 형제 순서 교환(1↔2)이 한 요청 그룹으로 통과한다`() {
        val bookUuid = UUID.randomUUID()
        val bId = insertBook(uuid = bookUuid, title = "reorder책")
        val c1 = UUID.randomUUID(); val c2 = UUID.randomUUID()
        insertChapter(bookId = bId, position = 1, uuid = c1, title = "1장")
        insertChapter(bookId = bId, position = 2, uuid = c2, title = "2장")

        // 연속 배치 + 위치 교환 → 그룹 단일 tx, 커밋 시 deferred unique 통과
        val res = postBatch(
            item("CHAPTER", c1, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "1장")),
            item("CHAPTER", c2, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "2장")),
        )
        assertEquals("OK", resultCode(res, c1))
        assertEquals("OK", resultCode(res, c2))
        assertEquals(2, chapterPosition(c1), "c1 이 2번으로")
        assertEquals(1, chapterPosition(c2), "c2 가 1번으로")
    }

    @Test
    fun `그룹 중 한 항목이 position 중복이면 그룹 전체 GROUP_FAILED 이고 DB 는 불변 그룹 밖 항목은 적용된다`() {
        val bookUuid = UUID.randomUUID()
        val bId = insertBook(uuid = bookUuid, title = "그룹실패책")
        val c1 = UUID.randomUUID(); val c2 = UUID.randomUUID()
        insertChapter(bookId = bId, position = 1, uuid = c1, title = "1장")
        insertChapter(bookId = bId, position = 2, uuid = c2, title = "2장")
        val outsideBook = UUID.randomUUID()  // 그룹 밖(다른 엔티티) — 계속 처리돼야 함

        // c1, c2 를 둘 다 position=2 로 → 커밋 시 (book, NULL, 2) 중복 → 그룹 abort
        val res = postBatch(
            item("CHAPTER", c1, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "1장")),
            item("CHAPTER", c2, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "2장")),
            item("BOOK", outsideBook, cua(10), mapOf("title" to "그룹밖책", "author" to null)),
        )
        assertEquals("GROUP_FAILED", resultCode(res, c1))
        assertEquals("GROUP_FAILED", resultCode(res, c2))
        assertEquals(1, chapterPosition(c1), "그룹 실패 → c1 position 불변")
        assertEquals(2, chapterPosition(c2), "그룹 실패 → c2 position 불변")
        assertEquals("OK", resultCode(res, outsideBook), "그룹 밖 항목은 계속 처리")
        assertTrue(rowExists("book", outsideBook), "그룹 밖 BOOK 은 실제 적용")
    }

    @Test
    fun `책이 다른 CHAPTER 는 그룹이 분리되어 각각 독립 적용된다`() {
        val bookX = UUID.randomUUID(); val bookY = UUID.randomUUID()
        insertBook(uuid = bookX, title = "책X")
        insertBook(uuid = bookY, title = "책Y")
        val cx = UUID.randomUUID(); val cy = UUID.randomUUID()

        val res = postBatch(
            item("CHAPTER", cx, cua(5), mapOf("bookClientUuid" to bookX.toString(), "position" to 1, "title" to "X-1")),
            item("CHAPTER", cy, cua(5), mapOf("bookClientUuid" to bookY.toString(), "position" to 1, "title" to "Y-1")),
        )
        assertEquals("OK", resultCode(res, cx))
        assertEquals("OK", resultCode(res, cy))
        assertTrue(rowExists("chapter", cx))
        assertTrue(rowExists("chapter", cy))
    }

    @Test
    fun `비-CHAPTER 항목이 사이에 끼면 그룹이 분리되고 그 항목 실패가 앞뒤 CHAPTER 에 전파되지 않는다`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "분리책")
        val c1 = UUID.randomUUID(); val c2 = UUID.randomUUID()
        val badFragment = UUID.randomUUID()

        // c1 (CHAPTER) | fragment(참조 실패) | c2 (CHAPTER) — fragment 가 앞뒤 그룹을 분리
        val res = postBatch(
            item("CHAPTER", c1, cua(5), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "1장")),
            item("FRAGMENT", badFragment, cua(5), mapOf("chapterClientUuid" to UUID.randomUUID().toString(), "kind" to "THOUGHT", "memo" to "고아")),
            item("CHAPTER", c2, cua(5), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "2장")),
        )
        assertEquals("OK", resultCode(res, c1), "앞 그룹은 독립 성공")
        assertNotEquals("OK", resultCode(res, badFragment), "가운데 fragment 는 참조 실패")
        assertEquals("SYNC_REF_NOT_FOUND", resultOf(res, badFragment)["code"])
        assertEquals("OK", resultCode(res, c2), "뒤 그룹은 독립 성공(실패 미전파)")
        assertTrue(rowExists("chapter", c1))
        assertTrue(rowExists("chapter", c2))
    }
}
