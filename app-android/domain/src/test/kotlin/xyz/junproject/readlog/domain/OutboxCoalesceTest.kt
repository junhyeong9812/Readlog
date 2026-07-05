package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * outbox row 단위 coalesce + 단조 revision (definition §2·§6 C-1·C-9 · design §5).
 *
 * - 같은 (entity, clientUuid) 연속 편집 = op 나열이 아니라 **최신 스냅샷 1건**.
 * - revision 은 편집마다 단조 증가(신규 1). flush 클레임(id+revision 동결) 후 재편집 → revision 불일치 감지 근거.
 */
class OutboxCoalesceTest {

    @Test
    fun `같은 엔티티 연속 편집은 한 항목으로 합쳐지고 최신 스냅샷을 유지한다`() {
        val u = "book-1"
        var pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "초안"))
        pending = Outbox.stage(pending, u, Fx.t(2), Fx.book(title = "수정1"))
        pending = Outbox.stage(pending, u, Fx.t(3), Fx.book(title = "최종"))

        assertEquals("연속 편집은 항목 1개로 coalesce", 1, pending.size)
        val row = pending.single()
        assertEquals(u, row.clientUuid)
        assertEquals("최신 스냅샷(payload) 유지", Fx.book(title = "최종"), row.payload)
        assertEquals("최신 clientUpdatedAt 유지", Fx.t(3), row.clientUpdatedAt)
    }

    @Test
    fun `신규 항목의 revision 은 1이고 편집마다 단조 증가한다`() {
        val u = "book-1"
        val p1 = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "v1"))
        assertEquals("신규 revision = 1", 1L, p1.single().revision)

        val p2 = Outbox.stage(p1, u, Fx.t(2), Fx.book(title = "v2"))
        assertEquals("편집 시 revision +1", 2L, p2.single().revision)

        val p3 = Outbox.stage(p2, u, Fx.t(3), Fx.book(title = "v3"))
        assertEquals(3L, p3.single().revision)
    }

    @Test
    fun `서로 다른 엔티티는 각자 항목으로 유지되고 revision 이 독립이다`() {
        var pending = Outbox.stage(emptyList(), "book-1", Fx.t(1), Fx.book())
        pending = Outbox.stage(pending, "chap-1", Fx.t(2), Fx.chapter(book = "book-1"))
        pending = Outbox.stage(pending, "chap-1", Fx.t(3), Fx.chapter(book = "book-1", title = "장수정"))

        assertEquals(2, pending.size)
        assertEquals(1L, pending.first { it.clientUuid == "book-1" }.revision)
        assertEquals("chap-1 만 2회 편집됨", 2L, pending.first { it.clientUuid == "chap-1" }.revision)
    }

    @Test
    fun `claim 은 현재 pending 을 revision 과 함께 동결한다`() {
        var pending = Outbox.stage(emptyList(), "book-1", Fx.t(1), Fx.book(title = "v1"))
        pending = Outbox.stage(pending, "book-1", Fx.t(2), Fx.book(title = "v2"))
        val claim = Outbox.claim(pending)

        assertEquals(1, claim.items.size)
        assertEquals(2L, claim.revisionOf("book-1"))
        assertNotNull("claim 은 전송용 스냅샷 items 를 보유", claim.items.single().payload)
    }

    @Test
    fun `claim 후 재편집은 pending 의 revision 을 올려 claim 과 불일치하게 만든다`() {
        val u = "book-1"
        val claimed = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "클레임분"))
        val claim = Outbox.claim(claimed)

        // flush 클레임 후 재편집 (지연 flush 중 사용자 편집)
        val reedited = Outbox.stage(claimed, u, Fx.t(2), Fx.book(title = "클레임후편집"))

        assertEquals(1L, claim.revisionOf(u))
        assertEquals("재편집으로 pending revision 이 claim 을 앞선다", 2L, reedited.single().revision)
        assertTrue(reedited.single().revision != claim.revisionOf(u))
    }
}
