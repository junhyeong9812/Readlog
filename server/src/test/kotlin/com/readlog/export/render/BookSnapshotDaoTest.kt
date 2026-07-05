package com.readlog.export.render

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime

/**
 * ★blind (spec BookSnapshotDao 행 + definition 렌더러 계약 C-7/C-8 + D-4/D-5)★ — 통합(PostgresTestBase 재사용).
 *
 * 구현자 전제:
 *   - Spring 관리 컴포넌트(@Repository/@Component)로 컴포넌트 스캔에 잡힌다.
 *   - 단일 public 메서드: fun load(bookId: Long): BookSnapshot
 *       · @Transactional(readOnly = true, isolation = REPEATABLE_READ) — self-invocation 없이 전 조회 수행(D-4).
 *   - 반환 DTO shape 은 BookRendererTest 의 구현자 전제(BookSnapshot/ChapterNode/EntrySnapshot/FragmentSnapshot)와 동일.
 *   - 정렬(C-8): chapter = position,id / fragment = created_at,id.
 *   - fragment 는 deleted_at IS NULL 만 포함(design §4: 조각은 미삭제만 렌더).
 *   - completed_at 은 OffsetDateTime 으로 읽는다(D-5, LocalDateTime 금지).
 *
 * PostgresTestBase 는 비-@Transactional(커밋 경계) — DAO 가 자체 REPEATABLE_READ 트랜잭션으로 조회하므로
 * fixture 는 커밋되어야 한다. 각 테스트는 자기 book 만 조회해 격리한다.
 */
class BookSnapshotDaoTest : PostgresTestBase() {

    @Autowired
    private lateinit var dao: BookSnapshotDao

    private fun setCreatedAt(table: String, id: Long, at: OffsetDateTime) =
        jdbc.update("UPDATE $table SET created_at = ? WHERE id = ?", at, id)

    @Test
    fun `최상위 챕터는 position 오름차순으로 조회된다`() {
        val book = insertBook(title = "정렬책")
        insertChapter(book, position = 2, title = "둘째")   // 먼저 삽입(높은 position)
        insertChapter(book, position = 1, title = "첫째")   // 나중 삽입(낮은 position)

        val snap = dao.load(book)

        assertEquals(listOf("첫째", "둘째"), snap.chapters.map { it.title }, "position asc")
    }

    @Test
    fun `자식 챕터가 부모의 children 으로 중첩되어 조회된다`() {
        val book = insertBook(title = "트리책")
        val parent = insertChapter(book, position = 1, title = "부모")
        insertChapter(book, parentId = parent, position = 2, title = "자식B")
        insertChapter(book, parentId = parent, position = 1, title = "자식A")

        val snap = dao.load(book)

        assertEquals(1, snap.chapters.size)
        val children = snap.chapters.single().children
        assertEquals(listOf("자식A", "자식B"), children.map { it.title }, "자식도 position asc")
    }

    @Test
    fun `완성 entry 의 one_line 과 completed_at 이 채워진다`() {
        val book = insertBook(title = "완성책")
        val ch = insertChapter(book, position = 1, title = "장")
        insertEntry(ch, oneLine = "완성한 문장")   // helper 가 completed_at=now() 세팅

        val snap = dao.load(book)
        val entry = snap.chapters.single().entry

        assertNotNull(entry, "완성 entry 는 존재해야 한다")
        assertEquals("완성한 문장", entry!!.oneLine)
        assertNotNull(entry.completedAt, "완성이면 completed_at non-null")
    }

    @Test
    fun `조각은 created_at 오름차순으로 조회되고 id 는 tie-break 다`() {
        val book = insertBook(title = "조각정렬책")
        val ch = insertChapter(book, position = 1, title = "장")
        val f1 = insertFragment(ch, kind = "THOUGHT", memo = "f1")   // 낮은 id
        val f2 = insertFragment(ch, kind = "FEELING", memo = "f2")   // 높은 id
        // created_at 을 id 순서와 반대로 만든다: f2 가 더 이르게 → created_at 이 정렬 기준임을 검증.
        setCreatedAt("fragment", f1, OffsetDateTime.parse("2026-07-04T00:00:02Z"))
        setCreatedAt("fragment", f2, OffsetDateTime.parse("2026-07-04T00:00:01Z"))

        val frags = dao.load(book).chapters.single().fragments

        assertEquals(listOf("f2", "f1"), frags.map { it.memo }, "created_at asc 가 id 보다 우선")
    }

    @Test
    fun `삭제된 조각은 스냅샷에서 제외된다`() {
        val book = insertBook(title = "삭제책")
        val ch = insertChapter(book, position = 1, title = "장")
        insertFragment(ch, kind = "THOUGHT", memo = "살아있음")
        val deleted = insertFragment(ch, kind = "SENSE", memo = "삭제됨")
        jdbc.update("UPDATE fragment SET deleted_at = now() WHERE id = ?", deleted)

        val frags = dao.load(book).chapters.single().fragments

        assertEquals(listOf("살아있음"), frags.map { it.memo }, "미삭제 조각만 렌더")
        assertFalse(frags.any { it.memo == "삭제됨" })
    }

    @Test
    fun `책 제목과 저자가 스냅샷에 담긴다`() {
        val book = insertBook(title = "제목책", author = "저자")

        val snap = dao.load(book)

        assertEquals(book, snap.id)
        assertEquals("제목책", snap.title)
        assertEquals("저자", snap.author)
    }
}
