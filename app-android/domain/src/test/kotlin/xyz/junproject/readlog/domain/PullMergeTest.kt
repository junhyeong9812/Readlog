package xyz.junproject.readlog.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 증분 pull 병합 (definition §2·§6 C-3 · design §4·§5).
 *
 * - pending row skip: outbox 에 pending 인 clientUuid 는 서버 echo 로 덮지 않는다(로컬 우선).
 * - chapter 위상 재정렬: 부모가 자식보다 먼저 적용되도록 2-pass(부모 미도착/로컬 존재 대비).
 * - deleted fragment: deletedAt 있는 조각은 삭제 반영 목록으로.
 * - 원자: 적용 결과와 새 커서를 하나의 PullResult 로 반환(저장 원자성은 p03).
 */
class PullMergeTest {

    private fun bookRow(uuid: String, seq: Long, title: String = "책") =
        BookRow(clientUuid = uuid, syncSeq = seq, clientUpdatedAt = Fx.t(seq), title = title, author = null)

    private fun chapterRow(uuid: String, seq: Long, book: String = "b-1", parent: String? = null, position: Int = 1) =
        ChapterRow(
            clientUuid = uuid, syncSeq = seq, clientUpdatedAt = Fx.t(seq),
            bookClientUuid = book, parentClientUuid = parent, position = position, title = "장",
        )

    private fun fragmentRow(uuid: String, seq: Long, chapter: String = "c-1", deletedAt: java.time.Instant? = null) =
        FragmentRow(
            clientUuid = uuid, syncSeq = seq, clientUpdatedAt = Fx.t(seq),
            chapterClientUuid = chapter, location = null, kind = FragmentKind.THOUGHT, memo = "m", deletedAt = deletedAt,
        )

    private fun response(
        books: List<BookRow> = emptyList(),
        chapters: List<ChapterRow> = emptyList(),
        fragments: List<FragmentRow> = emptyList(),
        entries: List<EntryRow> = emptyList(),
        maxSeq: Long,
    ) = PullResponse(books, chapters, fragments, entries, maxSeq)

    @Test
    fun `pending 인 row 는 로컬 우선으로 skip 된다`() {
        val resp = response(books = listOf(bookRow("u1", 10), bookRow("u2", 11)), maxSeq = 11)
        val result = PullMerge.merge(resp, pendingClientUuids = setOf("u1"), afterSeq = 0)

        assertFalse("pending u1 은 적용 목록에서 제외", result.books.any { it.clientUuid == "u1" })
        assertTrue("비-pending u2 는 적용", result.books.any { it.clientUuid == "u2" })
        assertTrue("skip 기록", result.skippedUuids.contains("u1"))
    }

    @Test
    fun `chapter 는 부모가 자식보다 먼저 오도록 재정렬된다(응답이 자식 먼저여도)`() {
        val resp = response(
            chapters = listOf(
                chapterRow("child", 21, parent = "parent"),
                chapterRow("parent", 20, parent = null),
            ),
            maxSeq = 21,
        )
        val result = PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)
        val order = result.chapters.map { it.clientUuid }
        assertTrue("부모 먼저", order.indexOf("parent") < order.indexOf("child"))
    }

    @Test
    fun `부모가 이번 pull 에 없어도 로컬에 존재하면 자식은 그대로 적용된다(2-pass)`() {
        val resp = response(chapters = listOf(chapterRow("child", 30, parent = "localParent")), maxSeq = 30)
        val result = PullMerge.merge(
            resp, pendingClientUuids = emptySet(), localChapterUuids = setOf("localParent"), afterSeq = 0,
        )
        assertTrue("부모 로컬 존재 → 자식 적용", result.chapters.any { it.clientUuid == "child" })
    }

    // R4 반영: 부모가 (배치 ∪ 로컬 ∪ null) 어디에도 없는 고아는 조용히 적용하지 않고 예외를 던진다.
    // (기존의 "드롭 금지 → 조용히 적용" 계약이 R4 로 폐기됨 — 상세 케이스는 fix-verification 파일.)
    @Test(expected = OrphanChapterException::class)
    fun `부모가 어디에도 없으면 고아 예외를 던진다`() {
        val resp = response(chapters = listOf(chapterRow("orphan", 31, parent = "ghost")), maxSeq = 31)
        PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)
    }

    @Test
    fun `deletedAt 있는 fragment 는 삭제 반영 목록으로 분류된다`() {
        val resp = response(
            fragments = listOf(
                fragmentRow("keep", 40, deletedAt = null),
                fragmentRow("gone", 41, deletedAt = Fx.t(41)),
            ),
            maxSeq = 41,
        )
        val result = PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)

        assertTrue("삭제 조각은 deletedFragmentUuids 로", result.deletedFragmentUuids.contains("gone"))
        assertFalse("삭제 조각은 upsert 적용 목록에서 제외", result.fragments.any { it.clientUuid == "gone" })
        assertTrue("미삭제 조각은 적용", result.fragments.any { it.clientUuid == "keep" })
    }

    @Test
    fun `적용 결과와 새 커서를 하나의 값으로 반환하며 커서는 maxSeq 다`() {
        val resp = response(books = listOf(bookRow("u1", 42)), maxSeq = 42)
        val result = PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 0)
        assertEquals("새 커서 = maxSeq (적용과 원자 — 한 값으로 반환)", 42L, result.newCursor)
    }

    @Test
    fun `변경 없는 pull 은 커서를 전진시키지 않는다`() {
        // 서버는 빈 응답에서 maxSeq = 요청 afterSeq 를 그대로 돌려준다(SyncPullTest 계약).
        val resp = response(maxSeq = 7)
        val result = PullMerge.merge(resp, pendingClientUuids = emptySet(), afterSeq = 7)
        assertEquals(7L, result.newCursor)
        assertTrue(result.books.isEmpty() && result.chapters.isEmpty())
    }
}
