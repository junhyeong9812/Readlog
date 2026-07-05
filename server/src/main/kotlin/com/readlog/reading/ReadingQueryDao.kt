package com.readlog.reading

import com.readlog.reading.dto.BookListItem
import com.readlog.reading.dto.BookSummary
import com.readlog.reading.dto.ChapterSummary
import com.readlog.reading.dto.EntryDto
import com.readlog.reading.dto.FragmentDto
import com.readlog.reading.dto.Progress
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.LocalDate
import java.util.UUID

/**
 * 조회 전용 DAO — JdbcTemplate 로 DTO 를 직접 매핑한다(엔티티/JPA 미사용 — N+1 원천 차단, 조회/쓰기 경로 분리).
 * 시각·집계 의미는 SQL 이 소유(예: Asia/Seoul date), 트리 조립·streak 는 서비스(코틀린).
 */
@Repository
class ReadingQueryDao(private val jdbc: JdbcTemplate) {

    /** 트리 조립용 평면 행 — 조회 순서에 부모-자식 순서를 가정하지 않는다(서비스가 2-pass 조립). */
    data class ChapterRow(
        val id: Long,
        val parentId: Long?,
        val position: Int,
        val title: String,
        val done: Boolean,
        val fragmentCount: Int,
    )

    /** 롤업 재료 행 — 직계 하위 1개(position, 완성 one_line 또는 null). */
    data class RollupRow(val position: Int, val oneLine: String?)

    // ── /books ──

    fun listBooks(): List<BookListItem> = jdbc.query(
        """
        SELECT b.id, b.client_uuid, b.title, b.author,
               (SELECT count(*) FROM chapter c WHERE c.book_id = b.id) AS total,
               (SELECT count(*) FROM chapter c
                  JOIN entry e ON e.chapter_id = c.id
                 WHERE c.book_id = b.id AND e.one_line IS NOT NULL) AS done
          FROM book b
         ORDER BY b.id
        """.trimIndent(),
    ) { rs, _ ->
        BookListItem(
            id = rs.getLong("id"),
            clientUuid = rs.getObject("client_uuid", UUID::class.java),
            title = rs.getString("title"),
            author = rs.getString("author"),
            progress = Progress(done = rs.getInt("done"), total = rs.getInt("total")),
        )
    }

    // ── /books/{id} ──

    fun findBook(id: Long): BookSummary? = jdbc.query(
        "SELECT id, client_uuid, title, author FROM book WHERE id = ?",
        { rs, _ ->
            BookSummary(
                id = rs.getLong("id"),
                clientUuid = rs.getObject("client_uuid", UUID::class.java),
                title = rs.getString("title"),
                author = rs.getString("author"),
            )
        },
        id,
    ).firstOrNull()

    /** 책의 전 챕터를 done(one_line 존재)·fragmentCount(미삭제)와 함께 평면으로. position asc. */
    fun findChaptersByBook(bookId: Long): List<ChapterRow> = jdbc.query(
        """
        SELECT c.id, c.parent_id, c.position, c.title,
               EXISTS(SELECT 1 FROM entry e
                       WHERE e.chapter_id = c.id AND e.one_line IS NOT NULL) AS done,
               (SELECT count(*) FROM fragment f
                 WHERE f.chapter_id = c.id AND f.deleted_at IS NULL) AS fragment_count
          FROM chapter c
         WHERE c.book_id = ?
         ORDER BY c.position
        """.trimIndent(),
        { rs, _ ->
            // wasNull() 는 직전 get 컬럼을 반영 — parent_id 를 읽은 직후 판정해야 한다(다른 컬럼 read 전).
            val parent = rs.getLong("parent_id")
            val parentId = if (rs.wasNull()) null else parent
            ChapterRow(
                id = rs.getLong("id"),
                parentId = parentId,
                position = rs.getInt("position"),
                title = rs.getString("title"),
                done = rs.getBoolean("done"),
                fragmentCount = rs.getInt("fragment_count"),
            )
        },
        bookId,
    )

    // ── /chapters/{id} ──

    fun findChapter(id: Long): ChapterSummary? = jdbc.query(
        "SELECT id, book_id, parent_id, position, title FROM chapter WHERE id = ?",
        { rs, _ ->
            // wasNull() 는 직전 get 컬럼 반영 — parent_id 읽은 직후 판정.
            val parent = rs.getLong("parent_id")
            val parentId = if (rs.wasNull()) null else parent
            ChapterSummary(
                id = rs.getLong("id"),
                bookId = rs.getLong("book_id"),
                parentId = parentId,
                position = rs.getInt("position"),
                title = rs.getString("title"),
            )
        },
        id,
    ).firstOrNull()

    fun findFragments(chapterId: Long): List<FragmentDto> = jdbc.query(
        """
        SELECT id, client_uuid, location, kind, memo
          FROM fragment
         WHERE chapter_id = ? AND deleted_at IS NULL
         ORDER BY id
        """.trimIndent(),
        { rs, _ ->
            FragmentDto(
                id = rs.getLong("id"),
                clientUuid = rs.getObject("client_uuid", UUID::class.java),
                location = rs.getString("location"),
                kind = rs.getString("kind"),
                memo = rs.getString("memo"),
            )
        },
        chapterId,
    )

    fun findEntry(chapterId: Long): EntryDto? = jdbc.query(
        "SELECT id, summary, refined, one_line FROM entry WHERE chapter_id = ?",
        { rs, _ ->
            EntryDto(
                id = rs.getLong("id"),
                summary = rs.getString("summary"),
                refined = rs.getString("refined"),
                oneLine = rs.getString("one_line"),
            )
        },
        chapterId,
    ).firstOrNull()

    /** 직계 하위(parent_id = ?)의 완성 현황 재료 — position asc. */
    fun findDirectChildren(chapterId: Long): List<RollupRow> = jdbc.query(
        """
        SELECT c.position, e.one_line
          FROM chapter c
          LEFT JOIN entry e ON e.chapter_id = c.id
         WHERE c.parent_id = ?
         ORDER BY c.position
        """.trimIndent(),
        { rs, _ -> RollupRow(position = rs.getInt("position"), oneLine = rs.getString("one_line")) },
        chapterId,
    )

    // ── /stats ──

    /** 완성 entry 수(one_line 존재). */
    fun countCompletedEntries(): Int =
        jdbc.queryForObject("SELECT count(*) FROM entry WHERE one_line IS NOT NULL", Int::class.java)!!

    /** 완성 entry 의 completed_at 을 Asia/Seoul date 로 환산한 distinct 목록(asc). */
    fun completedDatesKst(): List<LocalDate> = jdbc.query(
        """
        SELECT DISTINCT (completed_at AT TIME ZONE 'Asia/Seoul')::date AS d
          FROM entry
         WHERE one_line IS NOT NULL AND completed_at IS NOT NULL
         ORDER BY d
        """.trimIndent(),
    ) { rs, _ -> rs.getObject("d", LocalDate::class.java) }
}
