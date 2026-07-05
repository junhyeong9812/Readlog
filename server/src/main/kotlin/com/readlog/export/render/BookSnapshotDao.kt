package com.readlog.export.render

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * 렌더용 책 스냅샷 조회 DAO (JdbcTemplate — 엔티티/JPA 미사용, 조회 전용).
 *
 * C-7/D-4: 단일 public @Transactional(readOnly, REPEATABLE_READ) 메서드 load() 가 전 조회를 수행해
 * 하나의 스냅샷 위에서 책·챕터·entry·조각을 읽는다(부분 갱신 불일치 차단). 렌더는 이 산출물 위 순수 함수.
 *
 * 정렬(C-8 결정론): chapter = position,id / fragment = created_at,id.
 * 조각은 미삭제(deleted_at IS NULL)만 포함. completed_at 은 OffsetDateTime 으로 읽는다(D-5, LocalDateTime 금지).
 *
 * self-invocation 금지: 조회 헬퍼는 @Transactional 없는 private 메서드로 두어 load() 의 트랜잭션에 참여시킨다.
 * 프록시를 우회하는 self-invocation(같은 빈의 다른 @Transactional 메서드 호출)을 만들지 않는다.
 */
@Repository
class BookSnapshotDao(private val jdbc: JdbcTemplate) {

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun load(bookId: Long): BookSnapshot {
        val (title, author) = loadBook(bookId)
        val entries = loadEntries(bookId)
        val fragments = loadFragments(bookId)
        val childrenByParent = loadChapters(bookId, entries, fragments)
        return BookSnapshot(
            id = bookId,
            title = title,
            author = author,
            chapters = childrenByParent[null].orEmpty(),
        )
    }

    // ── private 조회 헬퍼 (load() 의 트랜잭션에 참여 — @Transactional 없음) ──

    private fun loadBook(bookId: Long): Pair<String, String?> = jdbc.query(
        "SELECT title, author FROM book WHERE id = ?",
        { rs, _ -> rs.getString("title") to rs.getString("author") },
        bookId,
    ).firstOrNull() ?: throw NoSuchElementException("book not found: $bookId")

    // entry.chapter_id 는 V1 스키마에서 UNIQUE(챕터당 최대 1 entry)라 결과 행이 chapter_id 로 유일하다 —
    // toMap() 충돌·순서 의존이 없으므로 ORDER BY 가 불요하다(P1R4 근거 명시).
    private fun loadEntries(bookId: Long): Map<Long, EntrySnapshot> = jdbc.query(
        """
        SELECT e.chapter_id, e.summary, e.refined, e.one_line, e.completed_at
          FROM entry e
          JOIN chapter c ON c.id = e.chapter_id
         WHERE c.book_id = ?
        """.trimIndent(),
        { rs, _ ->
            rs.getLong("chapter_id") to EntrySnapshot(
                summary = rs.getString("summary"),
                refined = rs.getString("refined"),
                oneLine = rs.getString("one_line"),
                completedAt = rs.getObject("completed_at", OffsetDateTime::class.java),
            )
        },
        bookId,
    ).toMap()

    /** fragment: created_at,id asc · 미삭제만. chapter_id 별 그룹(조회 순서 보존). */
    private fun loadFragments(bookId: Long): Map<Long, List<FragmentSnapshot>> {
        val grouped = linkedMapOf<Long, MutableList<FragmentSnapshot>>()
        jdbc.query(
            """
            SELECT f.chapter_id, f.kind, f.memo, f.location
              FROM fragment f
              JOIN chapter c ON c.id = f.chapter_id
             WHERE c.book_id = ? AND f.deleted_at IS NULL
             ORDER BY f.created_at, f.id
            """.trimIndent(),
            { rs, _ ->
                val chapterId = rs.getLong("chapter_id")
                grouped.getOrPut(chapterId) { mutableListOf() }.add(
                    FragmentSnapshot(
                        kind = rs.getString("kind"),
                        memo = rs.getString("memo"),
                        location = rs.getString("location"),
                    ),
                )
            },
            bookId,
        )
        return grouped
    }

    /** chapter: position,id asc → parent_id 별 자식 리스트(조회 순서 보존 = position,id 순). */
    private fun loadChapters(
        bookId: Long,
        entries: Map<Long, EntrySnapshot>,
        fragments: Map<Long, List<FragmentSnapshot>>,
    ): Map<Long?, List<ChapterNode>> {
        data class Row(val id: Long, val parentId: Long?, val position: Int, val title: String)

        val rows = jdbc.query(
            "SELECT id, parent_id, position, title FROM chapter WHERE book_id = ? ORDER BY position, id",
            { rs, _ ->
                // wasNull() 는 직전 get 컬럼 반영 — parent_id 읽은 직후 판정.
                val parent = rs.getLong("parent_id")
                val parentId = if (rs.wasNull()) null else parent
                Row(rs.getLong("id"), parentId, rs.getInt("position"), rs.getString("title"))
            },
            bookId,
        )

        val rowsByParent = linkedMapOf<Long?, MutableList<Row>>()
        for (r in rows) rowsByParent.getOrPut(r.parentId) { mutableListOf() }.add(r)

        // 방문 가드(P1R9): parent_id 가 사이클을 이루면(데이터 손상) 재귀가 무한 반복하므로,
        // 조상 집합으로 방문을 추적해 사이클을 조용한 drop 이 아니라 IllegalStateException 으로 드러낸다.
        fun build(row: Row, ancestors: Set<Long>): ChapterNode {
            check(row.id !in ancestors) { "챕터 트리에 사이클이 있음: chapterId=${row.id}" }
            val nextAncestors = ancestors + row.id
            return ChapterNode(
                id = row.id,
                position = row.position,
                title = row.title,
                entry = entries[row.id],
                fragments = fragments[row.id].orEmpty(),
                children = rowsByParent[row.id].orEmpty().map { build(it, nextAncestors) },
            )
        }

        return rowsByParent.mapValues { (_, rs) -> rs.map { build(it, emptySet()) } }
    }
}
