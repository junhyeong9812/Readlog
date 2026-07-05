package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 응답 항목별 처리 — revision 게이트 (definition §2·§6 C-1·C-2 · design §4·§5).
 *
 * 규칙(claim revision 대비 현재 pending revision):
 *  - OK           일치 → 제거 / 불일치(재편집) → 유지
 *  - SKIPPED_STALE 일치 → current 를 로컬에 적용 + 제거 / 불일치 → 미적용·유지
 *  - FAILED·GROUP_FAILED → 항상 유지(재시도)
 * 요청-응답 매칭은 clientUuid 로만(응답 순서·미지의 uuid·누락 응답에 견고).
 */
class OutboxResponseTest {

    private fun snapshot(uuid: String, at: Long, payload: SyncPayload) =
        ServerSnapshot(clientUuid = uuid, clientUpdatedAt = Fx.t(at), payload = payload)

    @Test
    fun `OK 이고 revision 일치면 항목을 제거한다`() {
        val u = "book-1"
        val pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book())
        val claim = Outbox.claim(pending)

        val out = Outbox.applyResults(pending, claim, listOf(ItemResult(u, ItemResultCode.OK)))

        assertTrue("OK 일치 → 제거", out.newPending.isEmpty())
        assertEquals(listOf(u), out.removed)
        assertTrue(out.applyToLocal.isEmpty())
    }

    @Test
    fun `OK 이지만 claim 후 재편집으로 revision 불일치면 항목을 유지한다`() {
        val u = "book-1"
        val claimed = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "클레임분"))
        val claim = Outbox.claim(claimed)
        val live = Outbox.stage(claimed, u, Fx.t(2), Fx.book(title = "재편집분"))  // revision 2 vs claim 1

        val out = Outbox.applyResults(live, claim, listOf(ItemResult(u, ItemResultCode.OK)))

        assertEquals("불일치 → 유지(재편집분 재전송 대상)", 1, out.newPending.size)
        assertEquals(2L, out.newPending.single().revision)
        assertFalse(out.removed.contains(u))
    }

    @Test
    fun `SKIPPED_STALE 이고 revision 일치면 서버 current 를 로컬에 적용하고 항목을 제거한다`() {
        val u = "book-1"
        val pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "지각쓰기"))
        val claim = Outbox.claim(pending)
        val current = snapshot(u, at = 10, payload = Fx.book(title = "서버최신"))

        val out = Outbox.applyResults(
            pending, claim,
            listOf(ItemResult(u, ItemResultCode.SKIPPED_STALE, current = current)),
        )

        assertTrue("stale 일치 → 제거", out.newPending.isEmpty())
        assertEquals("stale 일치 → current 를 로컬에 적용", listOf(current), out.applyToLocal)
    }

    @Test
    fun `SKIPPED_STALE 이지만 revision 불일치면 current 를 적용하지 않고 항목을 유지한다`() {
        val u = "book-1"
        val claimed = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book(title = "클레임분"))
        val claim = Outbox.claim(claimed)
        val live = Outbox.stage(claimed, u, Fx.t(9), Fx.book(title = "재편집(더 신규)"))
        val current = snapshot(u, at = 5, payload = Fx.book(title = "서버값"))

        val out = Outbox.applyResults(
            live, claim,
            listOf(ItemResult(u, ItemResultCode.SKIPPED_STALE, current = current)),
        )

        assertEquals("불일치 → 유지", 1, out.newPending.size)
        assertTrue("불일치 → current 미적용", out.applyToLocal.isEmpty())
    }

    @Test
    fun `FAILED 와 GROUP_FAILED 는 revision 일치여도 항목을 유지한다(재시도)`() {
        var pending = Outbox.stage(emptyList(), "f-1", Fx.t(1), Fx.fragment(chapter = "c-x"))
        pending = Outbox.stage(pending, "c-1", Fx.t(1), Fx.chapter(book = "b-1"))
        val claim = Outbox.claim(pending)

        val out = Outbox.applyResults(
            pending, claim,
            listOf(
                ItemResult("f-1", ItemResultCode.FAILED, code = "SYNC_REF_NOT_FOUND"),
                ItemResult("c-1", ItemResultCode.GROUP_FAILED),
            ),
        )

        assertEquals("실패 항목은 전량 유지", 2, out.newPending.size)
        assertTrue(out.removed.isEmpty())
    }

    @Test
    fun `응답이 요청과 다른 순서로 와도 clientUuid 로 매칭한다`() {
        var pending = Outbox.stage(emptyList(), "u1", Fx.t(1), Fx.book(title = "A"))
        pending = Outbox.stage(pending, "u2", Fx.t(1), Fx.book(title = "B"))
        val claim = Outbox.claim(pending)

        // 역순 + 클레임에 없는 미지의 uuid 포함
        val out = Outbox.applyResults(
            pending, claim,
            listOf(
                ItemResult("u2", ItemResultCode.OK),
                ItemResult("u3", ItemResultCode.OK),   // 미지 — 무시
                ItemResult("u1", ItemResultCode.OK),
            ),
        )

        assertTrue("매칭된 u1·u2 모두 제거", out.newPending.isEmpty())
        assertTrue(out.removed.containsAll(listOf("u1", "u2")))
    }

    @Test
    fun `응답에 없는 클레임 항목은 유지된다(부분 응답 안전)`() {
        var pending = Outbox.stage(emptyList(), "u1", Fx.t(1), Fx.book(title = "A"))
        pending = Outbox.stage(pending, "u2", Fx.t(1), Fx.book(title = "B"))
        val claim = Outbox.claim(pending)

        val out = Outbox.applyResults(pending, claim, listOf(ItemResult("u1", ItemResultCode.OK)))

        assertEquals("응답 없는 u2 는 유지", listOf("u2"), out.newPending.map { it.clientUuid })
        assertEquals(listOf("u1"), out.removed)
    }
}
