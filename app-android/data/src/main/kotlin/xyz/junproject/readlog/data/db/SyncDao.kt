package xyz.junproject.readlog.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import java.time.Instant

/** flush 응답에서 제거할 outbox 항목 — (uuid, claim 당시 revision). revision 게이트 삭제에 쓴다(R2). */
data class RemovedOutbox(val clientUuid: String, val revision: Long)

/**
 * 동기화 DAO — 미러 4엔티티·outbox·커서 (definition §2·§6 C-3·C-8·C-13·C-14).
 *
 * 원자성 계약(추상 클래스로 구현 — @Transaction 구체 메서드를 Room 이 트랜잭션으로 감싼다):
 *  · stageBookWrite / stageChapterWrite : 미러 upsert + outbox revision 원자 증분 = 한 트랜잭션(A-1).
 *    revision read-increment-write 를 하나의 tx 안 ON CONFLICT 단일문으로 수행해 동시 stage 에도
 *    revision 이 유일하다(read 후 write 사이 경합 창 제거).
 *  · applyBookWrite / applyChapterWrite : 미러 upsert + outbox upsert = 한 트랜잭션
 *    (FK 위반 등 임의 문장 실패 시 SQLite 가 전체 롤백 → 고아 outbox 금지).
 *  · applyPull : 미러 upsert + 삭제 조각 반영 + 커서 전진 = 한 트랜잭션
 *    (뒤 문장 실패 시 앞 upsert·커서까지 롤백 → 커서 원자성).
 *  · applyFlushResults : STALE current 미러 upsert + OK/STALE outbox 조건부 삭제 = 한 트랜잭션(R3·A-4).
 *
 * upsert 는 전부 **`INSERT ... ON CONFLICT(pk) DO UPDATE`(제자리 UPDATE)** — REPLACE(DELETE→INSERT)는
 * Book/Chapter FK 의 ON DELETE CASCADE 로 자식(챕터·조각·정리)을 전멸시키므로 금지(R1). 충돌 시 UPDATE 라
 * 자식 참조가 살아남는다. (@Upsert 애노테이션 대신 raw 쿼리를 쓰는 이유: Room 2.8 의 @Upsert 생성 코드가
 * INSERT 실패를 catch 해 UPDATE 로 전환하는 경로가 BundledSQLiteDriver JVM 테스트 하네스에서
 * android.database.SQLException 으로 깨진다 — 단일문 ON CONFLICT 는 정상. 의미는 동일하다.)
 */
@Dao
abstract class SyncDao {

    // ── 단건 upsert (ON CONFLICT DO UPDATE — 제자리 UPDATE, R1) ──

    @Query(
        """
        INSERT INTO book (clientUuid, title, author, syncSeq, clientUpdatedAt)
        VALUES (:clientUuid, :title, :author, :syncSeq, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            title = excluded.title, author = excluded.author,
            syncSeq = excluded.syncSeq, clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertBookRaw(
        clientUuid: String,
        title: String,
        author: String?,
        syncSeq: Long,
        clientUpdatedAt: Instant,
    )

    suspend fun upsertBook(book: BookEntity) =
        upsertBookRaw(book.clientUuid, book.title, book.author, book.syncSeq, book.clientUpdatedAt)

    @Query(
        """
        INSERT INTO chapter (clientUuid, bookClientUuid, parentClientUuid, position, title, syncSeq, clientUpdatedAt)
        VALUES (:clientUuid, :bookClientUuid, :parentClientUuid, :position, :title, :syncSeq, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            bookClientUuid = excluded.bookClientUuid, parentClientUuid = excluded.parentClientUuid,
            position = excluded.position, title = excluded.title,
            syncSeq = excluded.syncSeq, clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertChapterRaw(
        clientUuid: String,
        bookClientUuid: String,
        parentClientUuid: String?,
        position: Int,
        title: String,
        syncSeq: Long,
        clientUpdatedAt: Instant,
    )

    suspend fun upsertChapter(chapter: ChapterEntity) = upsertChapterRaw(
        chapter.clientUuid, chapter.bookClientUuid, chapter.parentClientUuid,
        chapter.position, chapter.title, chapter.syncSeq, chapter.clientUpdatedAt,
    )

    @Query(
        """
        INSERT INTO fragment (clientUuid, chapterClientUuid, location, kind, memo, deletedAt, syncSeq, clientUpdatedAt)
        VALUES (:clientUuid, :chapterClientUuid, :location, :kind, :memo, :deletedAt, :syncSeq, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            chapterClientUuid = excluded.chapterClientUuid, location = excluded.location,
            kind = excluded.kind, memo = excluded.memo, deletedAt = excluded.deletedAt,
            syncSeq = excluded.syncSeq, clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertFragmentRaw(
        clientUuid: String,
        chapterClientUuid: String,
        location: String?,
        kind: String,
        memo: String,
        deletedAt: Instant?,
        syncSeq: Long,
        clientUpdatedAt: Instant,
    )

    suspend fun upsertFragment(fragment: FragmentEntity) = upsertFragmentRaw(
        fragment.clientUuid, fragment.chapterClientUuid, fragment.location, fragment.kind,
        fragment.memo, fragment.deletedAt, fragment.syncSeq, fragment.clientUpdatedAt,
    )

    @Query(
        """
        INSERT INTO entry (clientUuid, chapterClientUuid, summary, refined, oneLine, completedAt, syncSeq, clientUpdatedAt)
        VALUES (:clientUuid, :chapterClientUuid, :summary, :refined, :oneLine, :completedAt, :syncSeq, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            chapterClientUuid = excluded.chapterClientUuid, summary = excluded.summary,
            refined = excluded.refined, oneLine = excluded.oneLine, completedAt = excluded.completedAt,
            syncSeq = excluded.syncSeq, clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertEntryRaw(
        clientUuid: String,
        chapterClientUuid: String,
        summary: String?,
        refined: String?,
        oneLine: String?,
        completedAt: Instant?,
        syncSeq: Long,
        clientUpdatedAt: Instant,
    )

    suspend fun upsertEntry(entry: EntryEntity) = upsertEntryRaw(
        entry.clientUuid, entry.chapterClientUuid, entry.summary, entry.refined,
        entry.oneLine, entry.completedAt, entry.syncSeq, entry.clientUpdatedAt,
    )

    @Query(
        """
        INSERT INTO outbox (clientUuid, revision, payloadJson, clientUpdatedAt)
        VALUES (:clientUuid, :revision, :payloadJson, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            revision = excluded.revision, payloadJson = excluded.payloadJson,
            clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertOutboxRaw(
        clientUuid: String,
        revision: Long,
        payloadJson: String,
        clientUpdatedAt: Instant,
    )

    suspend fun upsertOutbox(outbox: OutboxEntity) =
        upsertOutboxRaw(outbox.clientUuid, outbox.revision, outbox.payloadJson, outbox.clientUpdatedAt)

    @Query(
        """
        INSERT INTO sync_cursor (id, maxSeq) VALUES (:id, :maxSeq)
        ON CONFLICT(id) DO UPDATE SET maxSeq = excluded.maxSeq
        """,
    )
    abstract suspend fun upsertCursorRaw(id: Int, maxSeq: Long)

    suspend fun upsertCursor(cursor: SyncCursorEntity) = upsertCursorRaw(cursor.id, cursor.maxSeq)

    // ── 다건 upsert (pull 적용) — 단건 ON CONFLICT 를 트랜잭션 안에서 반복 ──
    @Transaction
    open suspend fun upsertBooks(books: List<BookEntity>) { for (b in books) upsertBook(b) }

    @Transaction
    open suspend fun upsertChapters(chapters: List<ChapterEntity>) { for (c in chapters) upsertChapter(c) }

    @Transaction
    open suspend fun upsertFragments(fragments: List<FragmentEntity>) { for (f in fragments) upsertFragment(f) }

    @Transaction
    open suspend fun upsertEntries(entries: List<EntryEntity>) { for (e in entries) upsertEntry(e) }

    @Query("DELETE FROM fragment WHERE clientUuid IN (:uuids)")
    abstract suspend fun deleteFragments(uuids: List<String>)

    /** revision 게이트 삭제 — claim 당시 revision 과 일치할 때만 제거(전송~적용 사이 재편집 보호, R2). */
    @Query("DELETE FROM outbox WHERE clientUuid = :clientUuid AND revision = :revision")
    abstract suspend fun deleteOutboxIfRevision(clientUuid: String, revision: Long)

    /**
     * outbox revision 원자 증분(A-1). 신규면 revision=1, 충돌이면 revision+1 로 UPDATE 하며 payload·시각 갱신.
     * INSERT ... ON CONFLICT DO UPDATE 단일문이라 동시 stage 에도 read-increment-write 경합이 없다.
     */
    @Query(
        """
        INSERT INTO outbox (clientUuid, revision, payloadJson, clientUpdatedAt)
        VALUES (:clientUuid, 1, :payloadJson, :clientUpdatedAt)
        ON CONFLICT(clientUuid) DO UPDATE SET
            revision = revision + 1,
            payloadJson = excluded.payloadJson,
            clientUpdatedAt = excluded.clientUpdatedAt
        """,
    )
    abstract suspend fun upsertOutboxIncrementingRevision(
        clientUuid: String,
        payloadJson: String,
        clientUpdatedAt: Instant,
    )

    @Query("SELECT revision FROM outbox WHERE clientUuid = :clientUuid")
    abstract suspend fun outboxRevision(clientUuid: String): Long?

    // ── 조회 ──
    @Query("SELECT * FROM outbox")
    abstract suspend fun outboxAll(): List<OutboxEntity>

    @Query("SELECT * FROM outbox WHERE clientUuid = :clientUuid")
    abstract suspend fun outboxByUuid(clientUuid: String): OutboxEntity?

    @Query("SELECT * FROM book WHERE clientUuid = :clientUuid")
    abstract suspend fun bookByUuid(clientUuid: String): BookEntity?

    @Query("SELECT * FROM chapter WHERE clientUuid = :clientUuid")
    abstract suspend fun chapterByUuid(clientUuid: String): ChapterEntity?

    @Query("SELECT * FROM fragment WHERE clientUuid = :clientUuid")
    abstract suspend fun fragmentByUuid(clientUuid: String): FragmentEntity?

    @Query("SELECT * FROM entry WHERE clientUuid = :clientUuid")
    abstract suspend fun entryByUuid(clientUuid: String): EntryEntity?

    @Query("SELECT clientUuid FROM chapter")
    abstract suspend fun allChapterUuids(): List<String>

    /** 커서 값(없으면 0). */
    @Query("SELECT COALESCE((SELECT maxSeq FROM sync_cursor WHERE id = 0), 0)")
    abstract suspend fun cursor(): Long

    /** 미전송 pending 수 = outbox 항목 수(전체 재동기화 가드 입력 — FullResync.evaluate). */
    @Query("SELECT COUNT(*) FROM outbox")
    abstract suspend fun pendingCount(): Int

    // ── :app 조회(p04) — 완성 판정 = one_line non-blank(EntryCompletion 계약 정합) ──

    /** 책 목록 + 챕터 수·완성 챕터 수(그 챕터 entry.oneLine non-blank). */
    @Query(
        """
        SELECT b.clientUuid AS clientUuid, b.title AS title, b.author AS author,
            (SELECT COUNT(*) FROM chapter c WHERE c.bookClientUuid = b.clientUuid) AS chapterCount,
            (SELECT COUNT(*) FROM chapter c
                JOIN entry e ON e.chapterClientUuid = c.clientUuid
                WHERE c.bookClientUuid = b.clientUuid
                  AND e.oneLine IS NOT NULL AND TRIM(e.oneLine) <> '') AS completedChapterCount
        FROM book b
        ORDER BY b.title
        """,
    )
    abstract suspend fun booksWithProgress(): List<BookProgress>

    /** 책의 모든 챕터 + 완성 배지(그 챕터 entry.oneLine non-blank). 트리 flatten·정렬은 UI 몫. */
    @Query(
        """
        SELECT c.clientUuid AS clientUuid, c.parentClientUuid AS parentClientUuid,
            c.position AS position, c.title AS title,
            (SELECT COUNT(*) FROM entry e
                WHERE e.chapterClientUuid = c.clientUuid
                  AND e.oneLine IS NOT NULL AND TRIM(e.oneLine) <> '') > 0 AS completed
        FROM chapter c
        WHERE c.bookClientUuid = :bookClientUuid
        ORDER BY c.position
        """,
    )
    abstract suspend fun chapterTree(bookClientUuid: String): List<ChapterNode>

    /** 살아있는(deletedAt IS NULL) 조각만. */
    @Query("SELECT * FROM fragment WHERE chapterClientUuid = :chapterClientUuid AND deletedAt IS NULL ORDER BY clientUpdatedAt")
    abstract suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity>

    /** 챕터당 정리 0/1. */
    @Query("SELECT * FROM entry WHERE chapterClientUuid = :chapterClientUuid LIMIT 1")
    abstract suspend fun entryByChapter(chapterClientUuid: String): EntryEntity?

    /** 완성(one_line non-blank)한 모든 정리의 completedAt — 스트릭 계산 재료(비 null 만). */
    @Query(
        """
        SELECT completedAt FROM entry
        WHERE oneLine IS NOT NULL AND TRIM(oneLine) <> '' AND completedAt IS NOT NULL
        """,
    )
    abstract suspend fun completedEntryCompletedAts(): List<Instant>

    /** parentClientUuid = :parent 인 하위 챕터들의 완성(one_line non-blank) 한줄 목록(롤업 재료). */
    @Query(
        """
        SELECT e.oneLine FROM chapter c
        JOIN entry e ON e.chapterClientUuid = c.clientUuid
        WHERE c.parentClientUuid = :parentChapterClientUuid
          AND e.oneLine IS NOT NULL AND TRIM(e.oneLine) <> ''
        ORDER BY c.position
        """,
    )
    abstract suspend fun rollupOneLines(parentChapterClientUuid: String): List<String>

    /** 전 미러/outbox 의 최대 clientUpdatedAt — MonotonicClock 시드원(재시작 단조성). 비면 null. */
    @Query(
        """
        SELECT MAX(v) FROM (
            SELECT MAX(clientUpdatedAt) AS v FROM book
            UNION ALL SELECT MAX(clientUpdatedAt) FROM chapter
            UNION ALL SELECT MAX(clientUpdatedAt) FROM fragment
            UNION ALL SELECT MAX(clientUpdatedAt) FROM entry
            UNION ALL SELECT MAX(clientUpdatedAt) FROM outbox
        )
        """,
    )
    abstract suspend fun maxClientUpdatedAt(): Instant?

    // ── 원자 트랜잭션 ──

    /** 미러 upsert + outbox revision 원자 증분 = 한 트랜잭션. 새 revision 을 돌려준다(A-1). */
    @Transaction
    open suspend fun stageBookWrite(book: BookEntity, payloadJson: String, clientUpdatedAt: Instant): Long {
        upsertBook(book)
        upsertOutboxIncrementingRevision(book.clientUuid, payloadJson, clientUpdatedAt)
        return outboxRevision(book.clientUuid)!!
    }

    @Transaction
    open suspend fun stageChapterWrite(chapter: ChapterEntity, payloadJson: String, clientUpdatedAt: Instant): Long {
        upsertChapter(chapter)
        upsertOutboxIncrementingRevision(chapter.clientUuid, payloadJson, clientUpdatedAt)
        return outboxRevision(chapter.clientUuid)!!
    }

    /**
     * 조각 stage — 미러(FK 있음) upsert 먼저 → outbox revision 원자 증분 = 한 트랜잭션(A-1).
     * 부모 챕터 부재 등 FK 위반 시 SQLite 가 전체 롤백 → 고아 outbox 금지(P-stage FK 안전).
     */
    @Transaction
    open suspend fun stageFragmentWrite(fragment: FragmentEntity, payloadJson: String, clientUpdatedAt: Instant): Long {
        upsertFragment(fragment)
        upsertOutboxIncrementingRevision(fragment.clientUuid, payloadJson, clientUpdatedAt)
        return outboxRevision(fragment.clientUuid)!!
    }

    @Transaction
    open suspend fun stageEntryWrite(entry: EntryEntity, payloadJson: String, clientUpdatedAt: Instant): Long {
        upsertEntry(entry)
        upsertOutboxIncrementingRevision(entry.clientUuid, payloadJson, clientUpdatedAt)
        return outboxRevision(entry.clientUuid)!!
    }

    @Transaction
    open suspend fun applyBookWrite(book: BookEntity, outbox: OutboxEntity) {
        upsertBook(book)
        upsertOutbox(outbox)
    }

    @Transaction
    open suspend fun applyChapterWrite(chapter: ChapterEntity, outbox: OutboxEntity) {
        upsertChapter(chapter)
        upsertOutbox(outbox)
    }

    @Transaction
    open suspend fun applyPull(
        books: List<BookEntity>,
        chapters: List<ChapterEntity>,
        fragments: List<FragmentEntity>,
        entries: List<EntryEntity>,
        deletedFragmentUuids: List<String>,
        newCursor: Long,
    ) {
        if (books.isNotEmpty()) upsertBooks(books)
        if (chapters.isNotEmpty()) upsertChapters(chapters)
        if (fragments.isNotEmpty()) upsertFragments(fragments)
        if (entries.isNotEmpty()) upsertEntries(entries)
        if (deletedFragmentUuids.isNotEmpty()) deleteFragments(deletedFragmentUuids)
        upsertCursor(SyncCursorEntity(id = 0, maxSeq = newCursor))
    }

    /**
     * flush 응답 적용 = STALE current 로컬 반영(미러 upsert) + OK/STALE outbox 제거 = 한 트랜잭션(R3·A-4).
     * 삭제는 revision 게이트(deleteOutboxIfRevision) — claim 이후 재편집된 항목은 revision 불일치로 남는다(R2).
     */
    @Transaction
    open suspend fun applyFlushResults(
        removedOutbox: List<RemovedOutbox>,
        books: List<BookEntity>,
        chapters: List<ChapterEntity>,
        fragments: List<FragmentEntity>,
        entries: List<EntryEntity>,
    ) {
        if (books.isNotEmpty()) upsertBooks(books)
        if (chapters.isNotEmpty()) upsertChapters(chapters)
        if (fragments.isNotEmpty()) upsertFragments(fragments)
        if (entries.isNotEmpty()) upsertEntries(entries)
        for (r in removedOutbox) deleteOutboxIfRevision(r.clientUuid, r.revision)
    }
}
