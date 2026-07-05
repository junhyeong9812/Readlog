package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * 증분 pull 커서 (definition §2·§4 · spec 계약상세·D3-9).
 *
 * - GET /api/v1/sync?afterSeq=n → 4 엔티티의 sync_seq > n (asc), maxSeq = 응답 rows max.
 * - write→pull(maxSeq)→write→pull(afterSeq): 누락 0, 중복 0.
 * - soft-deleted fragment 도 deletedAt 포함해 반환.
 * - 빈 pull 은 maxSeq = 요청 afterSeq(전진 금지).
 *
 * ★ 전역 조회라 다른 커밋 테스트와 섞인다 → 각 테스트는 자기 쓰기 직전 baseline 커서로 격리한다.
 */
class SyncPullTest : SyncTestBase() {

    @Test
    fun `write pull write pull 을 커서로 이어가면 누락도 중복도 없다`() {
        val c0 = currentCursor()
        val b1 = UUID.randomUUID()
        postBatch(item("BOOK", b1, cua(1), mapOf("title" to "첫 책", "author" to null)))

        val pull1 = pull(c0)
        assertTrue(pullHas(pull1, "books", b1), "첫 pull 에 b1 포함")
        val m1 = maxSeq(pull1)
        assertTrue(m1 > c0, "maxSeq 전진")

        val b2 = UUID.randomUUID()
        postBatch(item("BOOK", b2, cua(2), mapOf("title" to "둘째 책", "author" to null)))

        val pull2 = pull(m1)
        assertTrue(pullHas(pull2, "books", b2), "둘째 pull 에 b2 포함")
        assertFalse(pullHas(pull2, "books", b1), "이미 가져간 b1 은 중복되지 않는다(> cursor)")
    }

    @Test
    fun `soft-deleted fragment 도 deletedAt 을 담아 pull 로 전파된다`() {
        val bookUuid = UUID.randomUUID()
        val bId = insertBook(uuid = bookUuid, title = "삭제전파책")
        val chUuid = UUID.randomUUID()
        insertChapter(bookId = bId, uuid = chUuid)

        val frag = UUID.randomUUID()
        postBatch(item("FRAGMENT", frag, cua(1), mapOf("chapterClientUuid" to chUuid.toString(), "kind" to "THOUGHT", "memo" to "지울 조각")))
        val c0 = currentCursor()

        // soft delete = deletedAt 설정 (sync 경로)
        postBatch(item("FRAGMENT", frag, cua(2), mapOf("chapterClientUuid" to chUuid.toString(), "kind" to "THOUGHT", "memo" to "지울 조각", "deletedAt" to cuaAt(2).toString())))

        val pulled = pull(c0)
        val el = pullEntity(pulled, "fragments", frag)
        assertNotNull(el, "soft-deleted fragment 도 pull 에 포함")
        assertNotNull(el!!["deletedAt"], "삭제 조각은 deletedAt 필드를 담는다")
    }

    @Test
    fun `변경이 없는 pull 은 maxSeq 를 요청 afterSeq 그대로 되돌린다(전진 금지)`() {
        val cursor = currentCursor()   // 현재 전역 max
        val empty = pull(cursor)       // 이보다 큰 seq 없음
        assertEquals(cursor, maxSeq(empty), "빈 응답이면 maxSeq = 요청 afterSeq")
        assertTrue(entities(empty, "books").none { seqOf(it) > cursor }, "> cursor 인 book row 없음")
    }

    @Test
    fun `pull 결과의 sync_seq 는 오름차순으로 정렬된다`() {
        val c0 = currentCursor()
        val ids = (1..3).map { UUID.randomUUID() }
        ids.forEachIndexed { i, u -> postBatch(item("BOOK", u, cua((i + 1).toLong()), mapOf("title" to "정렬$i", "author" to null))) }
        val idStrs: Set<String> = ids.map { it.toString() }.toSet()

        val pulled = pull(c0)
        val mine = entities(pulled, "books").filter { (it["clientUuid"] as? String)?.let { s -> s in idStrs } == true }
        val seqs = mine.map { seqOf(it) }
        assertEquals(seqs.sorted(), seqs, "books 는 sync_seq asc 로 정렬돼야 한다")
        assertEquals(3, mine.size, "세 책 모두 커서 이후로 조회됨")
    }

    private fun seqOf(row: Map<String, Any?>): Long = (row["syncSeq"] as Number).toLong()
}
