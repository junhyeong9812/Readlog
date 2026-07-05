package com.readlog.sync

import com.readlog.sync.dto.BookPull
import com.readlog.sync.dto.ChapterPull
import com.readlog.sync.dto.EntryPull
import com.readlog.sync.dto.FragmentPull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.time.OffsetDateTime
import java.util.UUID

/**
 * sync 경로 전용 명시 SQL DAO — JPA 미사용(Hibernate 7.1 detached merge 제한·IDENTITY 배치 회피).
 *
 * 쓰기는 조회-후-갱신(서비스가 LWW·정규화·전이를 판정한 뒤 INSERT/UPDATE 값 확정)이며,
 * 동시 재전송 방어(D3-1)를 위해 항목 처리 시작 시 pg_advisory_xact_lock 으로 client_uuid 를 직렬화한다.
 * completed_at set-once·sync_seq 발급은 V1 트리거가 소유하므로 여기선 값만 전달한다.
 */
@Repository
class SyncDao(private val jdbc: JdbcTemplate) {

    // ── 현재 상태(before) 조회 — LWW·전이·export 판정용 ──

    data class BookState(val id: Long, val title: String, val author: String?, val clientUpdatedAt: OffsetDateTime)
    data class ChapterState(
        val id: Long, val bookId: Long, val parentId: Long?, val position: Int, val title: String,
        val clientUpdatedAt: OffsetDateTime,
    )
    data class FragmentState(
        val id: Long, val chapterId: Long, val location: String?, val kind: String, val memo: String,
        val deletedAt: OffsetDateTime?, val clientUpdatedAt: OffsetDateTime,
    )
    data class EntryState(
        val id: Long, val chapterId: Long, val summary: String?, val refined: String?, val oneLine: String?,
        val completedAt: OffsetDateTime?, val clientUpdatedAt: OffsetDateTime,
    )

    /** 참조 해석용 — chapter(id, 소속 book, parent, 소속 book title). */
    data class ChapterRef(val id: Long, val bookId: Long, val parentId: Long?, val bookTitle: String)
    data class BookRef(val id: Long, val title: String)

    private fun odt(v: Any?): OffsetDateTime? = v as OffsetDateTime?

    /** 동시 재전송 직렬화(D3-1) — 트랜잭션 종료 시 자동 해제. */
    fun advisoryLock(clientUuid: UUID) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", { _, _ -> Unit }, clientUuid.toString())
    }

    /**
     * 책 단위 xact lock(R6) — 같은 책의 CHAPTER 트리 검사·목차 export 디바운스를 직렬화한다.
     * 트랜잭션 종료까지 유지 → 동시 재부모(TOCTOU 순환)·중복 PENDING export_job 을 차단.
     * 같은 트랜잭션에서 같은 키를 재획득하면 no-op(재진입 안전).
     */
    fun advisoryLockBook(bookClientUuid: UUID) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", { _, _ -> Unit }, "book:$bookClientUuid")
    }

    fun findBook(uuid: UUID): BookState? = jdbc.query(
        "SELECT id, title, author, client_updated_at FROM book WHERE client_uuid = ? FOR UPDATE",
        { rs, _ ->
            BookState(rs.getLong("id"), rs.getString("title"), rs.getString("author"),
                rs.getObject("client_updated_at", OffsetDateTime::class.java))
        },
        uuid,
    ).firstOrNull()

    fun findChapter(uuid: UUID): ChapterState? = jdbc.query(
        "SELECT id, book_id, parent_id, position, title, client_updated_at FROM chapter WHERE client_uuid = ? FOR UPDATE",
        { rs, _ ->
            val p = rs.getLong("parent_id"); val parent = if (rs.wasNull()) null else p
            ChapterState(rs.getLong("id"), rs.getLong("book_id"), parent, rs.getInt("position"),
                rs.getString("title"), rs.getObject("client_updated_at", OffsetDateTime::class.java))
        },
        uuid,
    ).firstOrNull()

    fun findFragment(uuid: UUID): FragmentState? = jdbc.query(
        "SELECT id, chapter_id, location, kind, memo, deleted_at, client_updated_at FROM fragment WHERE client_uuid = ? FOR UPDATE",
        { rs, _ ->
            FragmentState(rs.getLong("id"), rs.getLong("chapter_id"), rs.getString("location"),
                rs.getString("kind"), rs.getString("memo"), odt(rs.getObject("deleted_at", OffsetDateTime::class.java)),
                rs.getObject("client_updated_at", OffsetDateTime::class.java))
        },
        uuid,
    ).firstOrNull()

    fun findEntry(uuid: UUID): EntryState? = jdbc.query(
        "SELECT id, chapter_id, summary, refined, one_line, completed_at, client_updated_at FROM entry WHERE client_uuid = ? FOR UPDATE",
        { rs, _ ->
            EntryState(rs.getLong("id"), rs.getLong("chapter_id"), rs.getString("summary"), rs.getString("refined"),
                rs.getString("one_line"), odt(rs.getObject("completed_at", OffsetDateTime::class.java)),
                rs.getObject("client_updated_at", OffsetDateTime::class.java))
        },
        uuid,
    ).firstOrNull()

    fun bookRefByUuid(uuid: UUID): BookRef? = jdbc.query(
        "SELECT id, title FROM book WHERE client_uuid = ?",
        { rs, _ -> BookRef(rs.getLong("id"), rs.getString("title")) }, uuid,
    ).firstOrNull()

    fun chapterRefByUuid(uuid: UUID): ChapterRef? = jdbc.query(
        """
        SELECT c.id, c.book_id, c.parent_id, b.title AS book_title
          FROM chapter c JOIN book b ON b.id = c.book_id
         WHERE c.client_uuid = ?
        """.trimIndent(),
        { rs, _ ->
            val p = rs.getLong("parent_id"); val parent = if (rs.wasNull()) null else p
            ChapterRef(rs.getLong("id"), rs.getLong("book_id"), parent, rs.getString("book_title"))
        },
        uuid,
    ).firstOrNull()

    fun bookTitleById(id: Long): String =
        jdbc.queryForObject("SELECT title FROM book WHERE id = ?", String::class.java, id)!!

    /** 챕터가 소속된 book id — fragment/entry 타책 이동 제한 판정용. */
    fun chapterBookId(chapterId: Long): Long =
        jdbc.queryForObject("SELECT book_id FROM chapter WHERE id = ?", Long::class.java, chapterId)!!

    /** parent 체인의 조상 id 목록(직상위부터 위로). 순환 방어를 위해 최대 반복 제한. */
    fun ancestorIds(startParentId: Long): List<Long> {
        val chain = mutableListOf<Long>()
        var cur: Long? = startParentId
        var guard = 0
        while (cur != null && guard < 64) {
            chain.add(cur)
            cur = jdbc.query("SELECT parent_id FROM chapter WHERE id = ?", { rs, _ ->
                val p = rs.getLong("parent_id"); if (rs.wasNull()) null else p
            }, cur).firstOrNull()
            guard++
        }
        return chain
    }

    /**
     * 챕터 서브트리의 최대 상대 깊이(자신 = 1) — 재부모 시 후손까지 포함한 깊이 초과 검사용(R5).
     * newParentDepth + subtreeHeight ≤ MAX_DEPTH 여야 후손이 상한을 넘지 않는다.
     */
    fun subtreeHeight(chapterId: Long): Int = jdbc.queryForObject(
        """
        WITH RECURSIVE sub(id, depth) AS (
            SELECT id, 1 FROM chapter WHERE id = ?
            UNION ALL
            SELECT c.id, s.depth + 1 FROM chapter c JOIN sub s ON c.parent_id = s.id
        )
        SELECT max(depth) FROM sub
        """.trimIndent(),
        Int::class.java, chapterId,
    )!!

    /** 해당 챕터에 완성 entry(one_line 존재)가 있는가 — 완성 산출물 영향 판정용. */
    fun chapterHasCompletedEntry(chapterId: Long): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM entry WHERE chapter_id = ? AND one_line IS NOT NULL)",
            Boolean::class.java, chapterId,
        )!!

    fun hasPendingExportJob(bookId: Long): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM export_job WHERE book_id = ? AND status = 'PENDING')",
            Boolean::class.java, bookId,
        )!!

    fun insertExportJob(bookId: Long, message: String) {
        jdbc.update("INSERT INTO export_job(book_id, commit_message) VALUES (?, ?)", bookId, message)
    }

    // ── 쓰기 (값은 서비스가 확정 — 트리거가 sync_seq·completed_at set-once·updated_at 소유) ──

    fun insertBook(clientUuid: UUID, title: String, author: String?, clientUpdatedAt: OffsetDateTime): Long =
        jdbc.queryForObject(
            "INSERT INTO book(client_uuid, title, author, client_updated_at) VALUES (?, ?, ?, ?) RETURNING id",
            Long::class.java, clientUuid, title, author, clientUpdatedAt,
        )!!

    fun updateBook(clientUuid: UUID, title: String, author: String?, clientUpdatedAt: OffsetDateTime) {
        jdbc.update(
            "UPDATE book SET title = ?, author = ?, client_updated_at = ? WHERE client_uuid = ?",
            title, author, clientUpdatedAt, clientUuid,
        )
    }

    fun insertChapter(
        clientUuid: UUID, bookId: Long, parentId: Long?, position: Int, title: String, clientUpdatedAt: OffsetDateTime,
    ): Long = jdbc.queryForObject(
        "INSERT INTO chapter(client_uuid, book_id, parent_id, position, title, client_updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
        Long::class.java, clientUuid, bookId, parentId, position, title, clientUpdatedAt,
    )!!

    fun updateChapter(
        clientUuid: UUID, parentId: Long?, position: Int, title: String, clientUpdatedAt: OffsetDateTime,
    ) {
        jdbc.update(
            "UPDATE chapter SET parent_id = ?, position = ?, title = ?, client_updated_at = ? WHERE client_uuid = ?",
            parentId, position, title, clientUpdatedAt, clientUuid,
        )
    }

    fun insertFragment(
        clientUuid: UUID, chapterId: Long, location: String?, kind: String, memo: String,
        deletedAt: OffsetDateTime?, clientUpdatedAt: OffsetDateTime,
    ): Long = jdbc.queryForObject(
        "INSERT INTO fragment(client_uuid, chapter_id, location, kind, memo, deleted_at, client_updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
        Long::class.java, clientUuid, chapterId, location, kind, memo, deletedAt, clientUpdatedAt,
    )!!

    fun updateFragment(
        clientUuid: UUID, chapterId: Long, location: String?, kind: String, memo: String,
        deletedAt: OffsetDateTime?, clientUpdatedAt: OffsetDateTime,
    ) {
        jdbc.update(
            "UPDATE fragment SET chapter_id = ?, location = ?, kind = ?, memo = ?, deleted_at = ?, client_updated_at = ? " +
                "WHERE client_uuid = ?",
            chapterId, location, kind, memo, deletedAt, clientUpdatedAt, clientUuid,
        )
    }

    fun insertEntry(
        clientUuid: UUID, chapterId: Long, summary: String?, refined: String?, oneLine: String?,
        completedAt: OffsetDateTime?, clientUpdatedAt: OffsetDateTime,
    ): Long = jdbc.queryForObject(
        "INSERT INTO entry(client_uuid, chapter_id, summary, refined, one_line, completed_at, client_updated_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
        Long::class.java, clientUuid, chapterId, summary, refined, oneLine, completedAt, clientUpdatedAt,
    )!!

    fun updateEntry(
        clientUuid: UUID, chapterId: Long, summary: String?, refined: String?, oneLine: String?,
        completedAt: OffsetDateTime?, clientUpdatedAt: OffsetDateTime,
    ) {
        // completed_at set-once 는 트리거가 COALESCE(OLD, NEW) 로 보존 — 여기 값은 최초 완성 시에만 유효.
        jdbc.update(
            "UPDATE entry SET chapter_id = ?, summary = ?, refined = ?, one_line = ?, completed_at = ?, client_updated_at = ? " +
                "WHERE client_uuid = ?",
            chapterId, summary, refined, oneLine, completedAt, clientUpdatedAt, clientUuid,
        )
    }

    // ── pull row 매퍼 (증분 pull 과 단건 by-uuid 조회가 공유 — R9 current 재사용) ──

    private val bookPullMapper = RowMapper { rs, _ ->
        BookPull(rs.getLong("id"), rs.getObject("client_uuid", UUID::class.java), rs.getString("title"),
            rs.getString("author"), rs.getLong("sync_seq"),
            rs.getObject("client_updated_at", OffsetDateTime::class.java))
    }
    private val chapterPullMapper = RowMapper { rs, _ ->
        ChapterPull(
            rs.getLong("id"), rs.getObject("client_uuid", UUID::class.java),
            rs.getObject("book_uuid", UUID::class.java), rs.getObject("parent_uuid", UUID::class.java),
            rs.getInt("position"), rs.getString("title"), rs.getLong("sync_seq"),
            rs.getObject("client_updated_at", OffsetDateTime::class.java),
        )
    }
    private val fragmentPullMapper = RowMapper { rs, _ ->
        FragmentPull(
            rs.getLong("id"), rs.getObject("client_uuid", UUID::class.java),
            rs.getObject("chapter_uuid", UUID::class.java), rs.getString("location"), rs.getString("kind"),
            rs.getString("memo"), rs.getObject("deleted_at", OffsetDateTime::class.java),
            rs.getLong("sync_seq"), rs.getObject("client_updated_at", OffsetDateTime::class.java),
        )
    }
    private val entryPullMapper = RowMapper { rs, _ ->
        EntryPull(
            rs.getLong("id"), rs.getObject("client_uuid", UUID::class.java),
            rs.getObject("chapter_uuid", UUID::class.java), rs.getString("summary"), rs.getString("refined"),
            rs.getString("one_line"), rs.getObject("completed_at", OffsetDateTime::class.java),
            rs.getLong("sync_seq"), rs.getObject("client_updated_at", OffsetDateTime::class.java),
        )
    }

    private companion object {
        const val BOOK_PULL_COLS =
            "SELECT id, client_uuid, title, author, sync_seq, client_updated_at FROM book"
        const val CHAPTER_PULL_COLS =
            "SELECT c.id, c.client_uuid, b.client_uuid AS book_uuid, p.client_uuid AS parent_uuid, " +
                "c.position, c.title, c.sync_seq, c.client_updated_at " +
                "FROM chapter c JOIN book b ON b.id = c.book_id LEFT JOIN chapter p ON p.id = c.parent_id"
        const val FRAGMENT_PULL_COLS =
            "SELECT f.id, f.client_uuid, c.client_uuid AS chapter_uuid, f.location, f.kind, f.memo, " +
                "f.deleted_at, f.sync_seq, f.client_updated_at " +
                "FROM fragment f JOIN chapter c ON c.id = f.chapter_id"
        const val ENTRY_PULL_COLS =
            "SELECT e.id, e.client_uuid, c.client_uuid AS chapter_uuid, e.summary, e.refined, e.one_line, " +
                "e.completed_at, e.sync_seq, e.client_updated_at " +
                "FROM entry e JOIN chapter c ON c.id = e.chapter_id"
    }

    // ── pull (sync_seq > afterSeq, asc) ──

    fun pullBooks(afterSeq: Long): List<BookPull> =
        jdbc.query("$BOOK_PULL_COLS WHERE sync_seq > ? ORDER BY sync_seq ASC", bookPullMapper, afterSeq)

    fun pullChapters(afterSeq: Long): List<ChapterPull> =
        jdbc.query("$CHAPTER_PULL_COLS WHERE c.sync_seq > ? ORDER BY c.sync_seq ASC", chapterPullMapper, afterSeq)

    fun pullFragments(afterSeq: Long): List<FragmentPull> =
        jdbc.query("$FRAGMENT_PULL_COLS WHERE f.sync_seq > ? ORDER BY f.sync_seq ASC", fragmentPullMapper, afterSeq)

    fun pullEntries(afterSeq: Long): List<EntryPull> =
        jdbc.query("$ENTRY_PULL_COLS WHERE e.sync_seq > ? ORDER BY e.sync_seq ASC", entryPullMapper, afterSeq)

    // ── 단건 pull row by client_uuid (R9 — SKIPPED_STALE current 전체 상태 반환) ──

    fun pullBookByUuid(uuid: UUID): BookPull? =
        jdbc.query("$BOOK_PULL_COLS WHERE client_uuid = ?", bookPullMapper, uuid).firstOrNull()

    fun pullChapterByUuid(uuid: UUID): ChapterPull? =
        jdbc.query("$CHAPTER_PULL_COLS WHERE c.client_uuid = ?", chapterPullMapper, uuid).firstOrNull()

    fun pullFragmentByUuid(uuid: UUID): FragmentPull? =
        jdbc.query("$FRAGMENT_PULL_COLS WHERE f.client_uuid = ?", fragmentPullMapper, uuid).firstOrNull()

    fun pullEntryByUuid(uuid: UUID): EntryPull? =
        jdbc.query("$ENTRY_PULL_COLS WHERE e.client_uuid = ?", entryPullMapper, uuid).firstOrNull()
}
