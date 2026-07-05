package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 p02 리뷰(codex 듀얼) 반영 검증 — fix-verification (R1~R9·R12).
 *
 * 이 파일은 blind 스펙 테스트가 아니라 **리뷰 findings 의 수정이 실제로 걸렸는지** 확인하는
 * 회귀 테스트다(review-log R-id 대응). 새 예외 계약·경계·결정론을 직접 겨눈다.
 *
 * 커버:
 *  - R1 : 같은-책 챕터 그룹 201 > 200 → OversizedChapterGroupException / 200 = 경계 정상.
 *  - R9 : maxItems 0 → require(IllegalArgumentException).
 *  - R2·R7: SKIPPED_STALE current==null / current uuid 불일치 / 중복 응답 uuid → 안전측 유지.
 *  - R3 : 빈 pull → newCursor=afterSeq / maxSeq < afterSeq → CursorRegressionException.
 *  - R4 : 고아(pull) / 사이클(pull·batch) 예외.
 *  - R6 : previousOneLine blank + completedAt 잔존 상태에서 재완성 → 잔존 원값 유지(set-once).
 *  - R5 : MonotonicClock 시드(과거 벽시계 → 시드+1ms 클램프) / 미시드 첫 호출 = 벽시계.
 *  - R8 : 입력 순서 셔플 → 동일 batch 출력(결정론).
 */
class FixVerificationTest {

    // ---- 헬퍼 ----
    private fun chapterItem(uuid: String, book: String, parent: String? = null, position: Int = 1) =
        Fx.item(uuid, 1, Fx.t(1), Fx.chapter(book = book, parent = parent, position = position))

    private fun chapterRow(uuid: String, seq: Long, book: String = "b-1", parent: String? = null, position: Int = 1) =
        ChapterRow(
            clientUuid = uuid, syncSeq = seq, clientUpdatedAt = Fx.t(seq),
            bookClientUuid = book, parentClientUuid = parent, position = position, title = "장",
        )

    private fun snapshot(uuid: String, at: Long = 10L) =
        ServerSnapshot(clientUuid = uuid, clientUpdatedAt = Fx.t(at), payload = Fx.book(title = "서버"))

    // ---- R1 · R9: 그룹 상한 경계 ----

    @Test(expected = OversizedChapterGroupException::class)
    fun `R1 - 같은책 챕터 그룹이 상한 201개면 명시 예외`() {
        // 부모 체인 없이 모두 형제(사이클 아님) — 순수하게 그룹 크기 초과만 유발.
        val items = (1..201).map { chapterItem("c-$it", book = "b-1", position = it) }
        SyncBatch.build(items, maxItems = 200)
    }

    @Test
    fun `R1 - 그룹 200개는 경계 정상(단일 요청)`() {
        val items = (1..200).map { chapterItem("c-$it", book = "b-1", position = it) }
        val batches = SyncBatch.build(items, maxItems = 200)
        assertEquals("200 = 상한 이내 → 한 요청", 1, batches.size)
        assertEquals(200, batches.single().size)
    }

    @Test
    fun `R1 - 예외 메시지에 책 uuid 와 크기가 담긴다`() {
        val items = (1..3).map { chapterItem("c-$it", book = "book-oversize", position = it) }
        val ex = runCatching { SyncBatch.build(items, maxItems = 2) }.exceptionOrNull()
        assertTrue(ex is OversizedChapterGroupException)
        ex as OversizedChapterGroupException
        assertEquals("book-oversize", ex.bookClientUuid)
        assertEquals(3, ex.groupSize)
        assertTrue("메시지에 책 uuid", ex.message!!.contains("book-oversize"))
        assertTrue("메시지에 크기", ex.message!!.contains("3"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `R9 - maxItems 0 은 require 위반`() {
        SyncBatch.build(listOf(Fx.item("b-1", 1, Fx.t(1), Fx.book())), maxItems = 0)
    }

    // ---- R2 · R7: SKIPPED_STALE 안전측 유지 ----

    @Test
    fun `R2 - SKIPPED_STALE current null 이면 적용도 제거도 안 하고 유지한다`() {
        val u = "book-1"
        val pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book())
        val claim = Outbox.claim(pending)

        val out = Outbox.applyResults(
            pending, claim,
            listOf(ItemResult(u, ItemResultCode.SKIPPED_STALE, current = null)),
        )
        assertEquals("current null → 유지", listOf(u), out.newPending.map { it.clientUuid })
        assertTrue("제거 없음", out.removed.isEmpty())
        assertTrue("적용 없음", out.applyToLocal.isEmpty())
    }

    @Test
    fun `R2 - SKIPPED_STALE current uuid 가 항목과 다르면 유지한다`() {
        val u = "book-1"
        val pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book())
        val claim = Outbox.claim(pending)

        val out = Outbox.applyResults(
            pending, claim,
            listOf(ItemResult(u, ItemResultCode.SKIPPED_STALE, current = snapshot("다른-uuid"))),
        )
        assertEquals("uuid 불일치 → 유지", listOf(u), out.newPending.map { it.clientUuid })
        assertTrue(out.removed.isEmpty())
        assertTrue("엉뚱한 스냅샷 미적용", out.applyToLocal.isEmpty())
    }

    @Test
    fun `R7 - 같은 clientUuid 가 응답에 중복되면 해당 항목을 유지한다`() {
        val u = "book-1"
        val pending = Outbox.stage(emptyList(), u, Fx.t(1), Fx.book())
        val claim = Outbox.claim(pending)

        // 중복 OK 두 번 — 어느 쪽도 진실로 채택하지 않고 안전측 유지.
        val out = Outbox.applyResults(
            pending, claim,
            listOf(ItemResult(u, ItemResultCode.OK), ItemResult(u, ItemResultCode.OK)),
        )
        assertEquals("중복 응답 → 유지", listOf(u), out.newPending.map { it.clientUuid })
        assertTrue("중복이면 제거 금지", out.removed.isEmpty())
        assertTrue(out.applyToLocal.isEmpty())
    }

    // ---- R3: pull 커서 ----

    private fun emptyResponse(maxSeq: Long) = PullResponse(emptyList(), emptyList(), emptyList(), emptyList(), maxSeq)

    @Test
    fun `R3 - 빈 pull 은 새 커서를 요청 afterSeq 로 둔다`() {
        // 서버가 maxSeq 로 0 을 돌려줘도 커서는 afterSeq 유지(전진·후진 모두 금지).
        val result = PullMerge.merge(emptyResponse(maxSeq = 0), pendingClientUuids = emptySet(), afterSeq = 55)
        assertEquals(55L, result.newCursor)
    }

    @Test(expected = CursorRegressionException::class)
    fun `R3 - 비어있지 않은 응답의 maxSeq 가 afterSeq 보다 작으면 역행 예외`() {
        val resp = PullResponse(
            books = listOf(BookRow("u1", syncSeq = 10, clientUpdatedAt = Fx.t(10), title = "책", author = null)),
            chapters = emptyList(), fragments = emptyList(), entries = emptyList(),
            maxSeq = 10,
        )
        PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 20) // 10 < 20 → 역행
    }

    // ---- R4: 고아·사이클 ----

    @Test(expected = OrphanChapterException::class)
    fun `R4 - pull 고아 챕터는 예외`() {
        val resp = PullResponse(
            emptyList(), listOf(chapterRow("orphan", 5, parent = "ghost")), emptyList(), emptyList(), maxSeq = 5,
        )
        PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)
    }

    @Test(expected = CyclicChapterException::class)
    fun `R4 - pull 챕터 사이클은 예외`() {
        val resp = PullResponse(
            emptyList(),
            listOf(chapterRow("a", 5, parent = "b"), chapterRow("b", 6, parent = "a")),
            emptyList(), emptyList(), maxSeq = 6,
        )
        PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)
    }

    @Test(expected = CyclicChapterException::class)
    fun `R4 - batch 챕터 사이클은 예외`() {
        val items = listOf(
            chapterItem("a", book = "b-1", parent = "b"),
            chapterItem("b", book = "b-1", parent = "a"),
        )
        SyncBatch.build(items)
    }

    // ---- R6: set-once 재완성 ----

    @Test
    fun `R6 - previousOneLine blank 이나 completedAt 이 잔존하면 재완성은 잔존 원값을 유지한다`() {
        // 불일치 상태(oneLine 은 비었는데 completedAt 이 남음)에서 다시 완성해도 원 completedAt 을 보존(set-once).
        val leftover = Fx.t(2)
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = "   ",           // blank(불일치 잔존 상태)
            previousCompletedAt = leftover,
            newOneLine = "다시 완성",
            now = Fx.t(9),
        )
        assertEquals("재완성이라도 원 completedAt 유지", leftover, result)
    }

    @Test
    fun `R6 - 최초 완성 전이는 now`() {
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = null, previousCompletedAt = null, newOneLine = "완성", now = Fx.t(9),
        )
        assertEquals(Fx.t(9), result)
    }

    @Test
    fun `R6 - 미완성이어도 completedAt 원값은 유지된다(루프2 F2-1 — 서버 set-once 미러)`() {
        // 루프1의 "미완성→null" 계약은 루프2 F2-1 로 대체됨: 서버 트리거가 완성 취소에도
        // completed_at 을 보존하므로 로컬 미러도 지우지 않아야 취소→재완성에서 원 시각이 산다.
        val result = EntryCompletion.resolveCompletedAt(
            previousOneLine = "이전", previousCompletedAt = Fx.t(2), newOneLine = "  ", now = Fx.t(9),
        )
        assertEquals(Fx.t(2), result)
    }

    // ---- R5: Clock 시드 ----

    @Test
    fun `R5 - 시드보다 벽시계가 과거면 첫 호출은 시드 플러스 1ms 로 클램프된다`() {
        val seed = Fx.t(100)
        var wall = Fx.t(90)                    // 시드보다 과거
        val clock = MonotonicClock({ wall }, initialLast = seed)
        assertEquals("시드 클램프", seed.plusMillis(1), clock.now())
    }

    @Test
    fun `R5 - 시드보다 벽시계가 미래면 벽시계를 채택한다`() {
        val seed = Fx.t(100)
        var wall = Fx.t(150)
        val clock = MonotonicClock({ wall }, initialLast = seed)
        assertEquals(Fx.t(150), clock.now())
    }

    @Test
    fun `R5 - 미시드 클록의 첫 호출은 벽시계 그대로다`() {
        var wall = Fx.t(42)
        val clock = MonotonicClock({ wall })   // initialLast 기본 null
        assertEquals(Fx.t(42), clock.now())
    }

    // ---- R8: 결정론 ----

    @Test
    fun `R8 - 입력 순서를 섞어도 동일한 batch 출력이 나온다`() {
        val base = listOf(
            Fx.item("b-2", 1, Fx.t(1), Fx.book(title = "책2")),
            Fx.item("b-1", 1, Fx.t(1), Fx.book(title = "책1")),
            chapterItem("c-2", book = "b-1", parent = "c-1", position = 2),
            chapterItem("c-1", book = "b-1", parent = null, position = 1),
            chapterItem("cx", book = "b-2", parent = null, position = 1),
            Fx.item("f-2", 1, Fx.t(1), Fx.fragment(chapter = "c-1")),
            Fx.item("f-1", 1, Fx.t(1), Fx.fragment(chapter = "c-1")),
            Fx.item("e-2", 1, Fx.t(1), Fx.entry(chapter = "c-1", oneLine = "끝")),
            Fx.item("e-1", 1, Fx.t(1), Fx.entry(chapter = "c-1", oneLine = "끝")),
        )
        val forward = SyncBatch.build(base).flatten().map { it.clientUuid }
        val shuffledA = SyncBatch.build(base.reversed()).flatten().map { it.clientUuid }
        val shuffledB = SyncBatch.build(base.shuffled(java.util.Random(7))).flatten().map { it.clientUuid }

        assertEquals("역순 입력도 동일 출력", forward, shuffledA)
        assertEquals("랜덤 셔플도 동일 출력", forward, shuffledB)
        // 결정론 스냅샷: book(uuid순) → chapter(book uuid순, 위상+position) → fragment(uuid순) → entry(uuid순).
        assertEquals(
            listOf("b-1", "b-2", "c-1", "c-2", "cx", "f-1", "f-2", "e-1", "e-2"),
            forward,
        )
    }

    // ── 루프2 반영 검증 ──

    // F2-1: 완성→취소→재완성 연속 전이에서 원 시각 보존(로컬이 서버 set-once 를 미러)
    @org.junit.Test
    fun `취소 후 재완성해도 completedAt 원값이 유지된다`() {
        val t0 = java.time.Instant.parse("2026-07-01T00:00:00Z")
        val later = java.time.Instant.parse("2026-07-05T00:00:00Z")
        // 완성 → completedAt=t0
        val first = EntryCompletion.resolveCompletedAt(null, null, "한 문장", t0)
        org.junit.Assert.assertEquals(t0, first)
        // 취소 → 로컬 값 유지(null 아님 — 서버도 유지)
        val cancelled = EntryCompletion.resolveCompletedAt("한 문장", first, "  ", later)
        org.junit.Assert.assertEquals(t0, cancelled)
        // 재완성 → 원값 유지(now 아님)
        val recompleted = EntryCompletion.resolveCompletedAt(null, cancelled, "다시 완성", later)
        org.junit.Assert.assertEquals(t0, recompleted)
    }

    // F2-3: PullMerge 챕터 출력도 입력 순서 무관 결정론((position, clientUuid) tie-break)
    @org.junit.Test
    fun `pull 챕터 정렬은 응답 순서를 섞어도 동일하다`() {
        fun row(uuid: String, parent: String?, position: Int, seq: Long) = ChapterRow(
            clientUuid = uuid, syncSeq = seq, clientUpdatedAt = Fx.t(seq),
            bookClientUuid = "b-1", parentClientUuid = parent, position = position, title = "장",
        )
        val rows = listOf(
            row("c-b", null, 2, 5), row("c-a", null, 1, 6), row("c-a1", "c-a", 1, 7),
        )
        fun resp(cs: List<ChapterRow>) = PullResponse(emptyList(), cs, emptyList(), emptyList(), 7)
        val r1 = PullMerge.merge(resp(rows), emptySet(), emptySet(), afterSeq = 0)
        val r2 = PullMerge.merge(resp(rows.reversed()), emptySet(), emptySet(), afterSeq = 0)
        org.junit.Assert.assertEquals(r1.chapters.map { it.clientUuid }, r2.chapters.map { it.clientUuid })
    }
}
