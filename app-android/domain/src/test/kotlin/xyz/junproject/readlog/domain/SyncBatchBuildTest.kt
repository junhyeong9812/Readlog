package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * batch 구성 — 인과 순서·챕터 그룹·상한 분할 (definition §2·§6 C-13 · design §4).
 *
 * - 인과 순서: BOOK → CHAPTER → FRAGMENT → ENTRY (책→챕터→조각→정리).
 * - CHAPTER: 부모 우선(위상 순) + 같은 책 연속(서버의 같은-책 CHAPTER 그룹 트랜잭션 전제).
 * - 상한 200/요청 초과 시 분할하되 같은-책 챕터 그룹은 한 요청에 유지(분할 금지).
 */
class SyncBatchBuildTest {

    private fun flat(batches: List<List<OutboxItem>>): List<OutboxItem> = batches.flatten()
    private fun idx(items: List<OutboxItem>, uuid: String): Int = items.indexOfFirst { it.clientUuid == uuid }

    @Test
    fun `엔티티는 책 챕터 조각 정리 인과 순서로 정렬된다`() {
        // 입력은 뒤섞임
        val items = listOf(
            Fx.item("e-1", 1, Fx.t(1), Fx.entry(chapter = "c-1", oneLine = "끝")),
            Fx.item("f-1", 1, Fx.t(1), Fx.fragment(chapter = "c-1")),
            Fx.item("c-1", 1, Fx.t(1), Fx.chapter(book = "b-1")),
            Fx.item("b-1", 1, Fx.t(1), Fx.book()),
        )
        val out = flat(SyncBatch.build(items))
        assertEquals(listOf("b-1", "c-1", "f-1", "e-1"), out.map { it.clientUuid })
    }

    @Test
    fun `같은 책 챕터는 부모가 자식보다 앞선다(위상 순)`() {
        // 입력에서 자식이 부모보다 먼저
        val items = listOf(
            Fx.item("child", 1, Fx.t(1), Fx.chapter(book = "b-1", parent = "parent", position = 1)),
            Fx.item("parent", 1, Fx.t(1), Fx.chapter(book = "b-1", parent = null, position = 1)),
        )
        val out = flat(SyncBatch.build(items))
        assertTrue("부모가 자식보다 앞", idx(out, "parent") < idx(out, "child"))
    }

    @Test
    fun `서로 다른 책의 챕터는 책 단위로 연속 배치된다`() {
        val items = listOf(
            Fx.item("x1", 1, Fx.t(1), Fx.chapter(book = "bookX", position = 1)),
            Fx.item("y1", 1, Fx.t(1), Fx.chapter(book = "bookY", position = 1)),
            Fx.item("x2", 1, Fx.t(1), Fx.chapter(book = "bookX", position = 2)),
        )
        val out = flat(SyncBatch.build(items))
        // bookX 챕터(x1,x2)의 인덱스가 인접(연속) — 사이에 bookY 가 끼지 않음
        assertEquals("같은 책 챕터는 연속", 1, kotlin.math.abs(idx(out, "x1") - idx(out, "x2")))
    }

    @Test
    fun `상한 초과 시 여러 요청으로 분할된다`() {
        val items = (1..250).map { Fx.item("b-$it", 1, Fx.t(1), Fx.book(title = "책$it")) }
        val batches = SyncBatch.build(items)   // 기본 상한 200
        assertEquals(200, SyncBatch.MAX_ITEMS)
        assertEquals("250 → 200 + 50", 2, batches.size)
        assertEquals(200, batches[0].size)
        assertEquals(50, batches[1].size)
        assertTrue("각 요청 ≤ 상한", batches.all { it.size <= SyncBatch.MAX_ITEMS })
        assertEquals("전 항목 보존", 250, flat(batches).size)
    }

    @Test
    fun `같은 책 챕터 그룹은 상한 분할 시에도 한 요청에 유지된다`() {
        // maxItems=2. book(1) + 같은책 챕터 2개(그룹) → 그리디 항목 패킹이면 [book,ch1],[ch2] 로 그룹이 쪼개짐.
        // 그룹 원자성 계약: [book], [ch1,ch2] 로 그룹을 유지한다.
        val items = listOf(
            Fx.item("b-1", 1, Fx.t(1), Fx.book()),
            Fx.item("ch1", 1, Fx.t(1), Fx.chapter(book = "b-1", parent = null, position = 1)),
            Fx.item("ch2", 1, Fx.t(1), Fx.chapter(book = "b-1", parent = "ch1", position = 1)),
        )
        val batches = SyncBatch.build(items, maxItems = 2)

        val groupBatch = batches.first { b -> b.any { it.clientUuid == "ch1" } }
        assertTrue("ch1·ch2 는 같은 요청", groupBatch.map { it.clientUuid }.containsAll(listOf("ch1", "ch2")))
        assertEquals("책 항목은 그룹을 쪼개지 않으려 앞 요청에 분리", 2, batches.size)
        assertEquals(listOf("b-1"), batches[0].map { it.clientUuid })
    }

    @Test
    fun `빈 pending 은 요청을 만들지 않는다`() {
        assertTrue(SyncBatch.build(emptyList()).isEmpty())
    }
}
