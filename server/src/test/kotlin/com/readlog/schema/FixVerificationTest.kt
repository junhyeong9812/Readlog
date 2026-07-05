package com.readlog.schema

/*
 * fix-verification (리뷰 루프1 반영 검증 — blind 설계 아님).
 *
 * phase-01 리뷰 루프1·루프2에서 채택한 finding 의 반영을 검증한다.
 * blind 설계 계약(구현 diff 미열람)과 구분되는, 수정 사후 확인용 테스트다.
 *  - R6: sync_seq 인덱스의 키 컬럼이 정확히 sync_seq 인가 (indexdef LIKE 가 아니라 pg_index/pg_attribute 로)
 *  - R7: 4 동기화 테이블 각각 — 대상 컬럼 변경 시 재발급 / 비대상·무변경 시 미재발급 (트리거 함수 구현 기준)
 *  - R8: JPA(EntityManager) 경로 — Book·Chapter·Fragment·Entry persist/flush 후 DB 생성값 재적재, update 시 재발급, ExportJob R1
 *  - R4/R9: chapter position CHECK, export_job(book_id) 인덱스 존재 (스키마 변경 확인)
 *  - R2: export_job UPDATE(status) 시 updated_at touch 트리거가 서버 시계로 진행 + book 삭제 CASCADE
 *  - R11: fragment·entry 의 chapter_id 이동도 sync_seq 재발급 대상
 *  - R12: entry.completed_at 최초 설정 후 변경·NULL 복귀 불가 (set-once, DB 소유)
 *  - R14: 위 R2·R11·R12 fix-verification 케이스 추가 (이 파일)
 */

import com.readlog.domain.Book
import com.readlog.domain.Chapter
import com.readlog.domain.Entry
import com.readlog.domain.ExportJob
import com.readlog.domain.Fragment
import com.readlog.support.PostgresTestBase
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import java.time.OffsetDateTime
import java.util.UUID

class FixVerificationTest : PostgresTestBase() {

    @PersistenceContext
    private lateinit var em: EntityManager

    /** mutate 전후 sync_seq 를 비교 — 재발급(증가)됐으면 true. */
    private fun reissues(table: String, id: Long, mutate: () -> Unit): Boolean {
        val before = syncSeq(table, id)
        mutate()
        return syncSeq(table, id) > before
    }

    // ─────────────────────────── R6: 인덱스 키 컬럼 정합 ───────────────────────────

    @Test
    fun `4 동기화 테이블의 sync_seq 인덱스는 키 컬럼이 정확히 sync_seq 다`() {
        // indexdef LIKE '%sync_seq%' 는 "sync_seq 가 어딘가 들어간" 인덱스도 통과시킨다.
        // pg_index.indkey(첫 키 컬럼) → pg_attribute.attname 으로 "키 컬럼이 딱 sync_seq 하나"임을 검증한다.
        for (t in listOf("book", "chapter", "fragment", "entry")) {
            val cnt = jdbc.queryForObject(
                """
                SELECT count(*) FROM pg_index i
                JOIN pg_class rel ON rel.oid = i.indrelid
                JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                WHERE rel.relname = ? AND i.indnkeyatts = 1 AND a.attname = 'sync_seq'
                """.trimIndent(),
                Int::class.java, t,
            )!!
            assertEquals(1, cnt, "$t 에 키 컬럼이 정확히 sync_seq 인 단일컬럼 인덱스가 하나 있어야 한다")
        }
    }

    // ─────────────────────────── R7: 컬럼별 재발급/미재발급 ───────────────────────────

    @Test
    fun `book - 대상 컬럼 변경은 재발급, export_dir(비대상)과 무변경은 미재발급`() {
        val id = insertBook(title = "t", author = null, exportDir = null)
        assertTrue(reissues("book", id) { jdbc.update("UPDATE book SET title = 't2' WHERE id = ?", id) }, "title 변경 → 재발급")
        assertTrue(reissues("book", id) { jdbc.update("UPDATE book SET author = 'a' WHERE id = ?", id) }, "author 변경 → 재발급")
        assertTrue(
            reissues("book", id) { jdbc.update("UPDATE book SET client_updated_at = client_updated_at + interval '1 hour' WHERE id = ?", id) },
            "client_updated_at 변경 → 재발급",
        )
        assertFalse(
            reissues("book", id) { jdbc.update("UPDATE book SET export_dir = 'd' || ? WHERE id = ?", id, id) },
            "export_dir(서버 내부 비대상 컬럼) → 미재발급",
        )
        assertFalse(reissues("book", id) { jdbc.update("UPDATE book SET title = title WHERE id = ?", id) }, "무변경(같은 값) → 미재발급")
    }

    @Test
    fun `chapter - 대상 컬럼(title position parent_id client_updated_at book_id) 변경은 재발급, 무변경은 미재발급`() {
        val b1 = insertBook()
        val b2 = insertBook()
        val parent = insertChapter(b1, position = 1)
        val c = insertChapter(b1, parentId = null, position = 2, title = "c")
        assertTrue(reissues("chapter", c) { jdbc.update("UPDATE chapter SET title = 'c2' WHERE id = ?", c) }, "title → 재발급")
        assertTrue(reissues("chapter", c) { jdbc.update("UPDATE chapter SET position = 3 WHERE id = ?", c) }, "position → 재발급")
        assertTrue(reissues("chapter", c) { jdbc.update("UPDATE chapter SET parent_id = ? WHERE id = ?", parent, c) }, "parent_id → 재발급")
        assertTrue(
            reissues("chapter", c) { jdbc.update("UPDATE chapter SET client_updated_at = client_updated_at + interval '1 hour' WHERE id = ?", c) },
            "client_updated_at → 재발급",
        )
        // book_id 변경은 복합 FK(book_id, parent_id) 회피를 위해 parent 없는 별도 챕터로 검증한다.
        val cb = insertChapter(b1, parentId = null, position = 10)
        assertTrue(reissues("chapter", cb) { jdbc.update("UPDATE chapter SET book_id = ? WHERE id = ?", b2, cb) }, "book_id → 재발급")
        assertFalse(reissues("chapter", c) { jdbc.update("UPDATE chapter SET title = title WHERE id = ?", c) }, "무변경 → 미재발급")
    }

    @Test
    fun `fragment - 대상 컬럼(location kind memo deleted_at client_updated_at) 변경은 재발급, 무변경은 미재발급`() {
        val f = insertFragment(insertChapter(insertBook()), kind = "THOUGHT", memo = "m")
        assertTrue(reissues("fragment", f) { jdbc.update("UPDATE fragment SET location = 'p10' WHERE id = ?", f) }, "location → 재발급")
        assertTrue(reissues("fragment", f) { jdbc.update("UPDATE fragment SET kind = 'FEELING' WHERE id = ?", f) }, "kind → 재발급")
        assertTrue(reissues("fragment", f) { jdbc.update("UPDATE fragment SET memo = 'm2' WHERE id = ?", f) }, "memo → 재발급")
        assertTrue(reissues("fragment", f) { jdbc.update("UPDATE fragment SET deleted_at = now() WHERE id = ?", f) }, "deleted_at(soft delete) → 재발급")
        assertTrue(
            reissues("fragment", f) { jdbc.update("UPDATE fragment SET client_updated_at = client_updated_at + interval '1 hour' WHERE id = ?", f) },
            "client_updated_at → 재발급",
        )
        assertFalse(reissues("fragment", f) { jdbc.update("UPDATE fragment SET memo = memo WHERE id = ?", f) }, "무변경 → 미재발급")
    }

    @Test
    fun `entry - 대상 컬럼(summary refined one_line completed_at client_updated_at) 변경은 재발급, 무변경은 미재발급`() {
        val e = insertEntry(insertChapter(insertBook()), oneLine = null)
        assertTrue(reissues("entry", e) { jdbc.update("UPDATE entry SET summary = 's' WHERE id = ?", e) }, "summary → 재발급")
        assertTrue(reissues("entry", e) { jdbc.update("UPDATE entry SET refined = 'r' WHERE id = ?", e) }, "refined → 재발급")
        // V2 정합화: chk_entry_completed(완성이면 completed_at 필수) 때문에 completed_at 을 먼저 채운 뒤(미완성 상태에서 허용)
        //   one_line 을 완성으로 전이해야 두 재발급을 모두 검증할 수 있다(set-once 라 순서를 바꿔야 함 — assert 는 불변).
        assertTrue(reissues("entry", e) { jdbc.update("UPDATE entry SET completed_at = now() WHERE id = ?", e) }, "completed_at → 재발급")
        assertTrue(reissues("entry", e) { jdbc.update("UPDATE entry SET one_line = '한 문장' WHERE id = ?", e) }, "one_line(완성) → 재발급")
        assertTrue(
            reissues("entry", e) { jdbc.update("UPDATE entry SET client_updated_at = client_updated_at + interval '1 hour' WHERE id = ?", e) },
            "client_updated_at → 재발급",
        )
        assertFalse(reissues("entry", e) { jdbc.update("UPDATE entry SET summary = summary WHERE id = ?", e) }, "무변경 → 미재발급")
    }

    // ─────────────────────────── R8: JPA(EntityManager) 경로 ───────────────────────────

    @Test
    fun `Book JPA persist 는 DB 생성값을 재적재하고 update 는 sync_seq 재발급과 updated_at 갱신을 반영한다`() {
        val book = Book(clientUuid = UUID.randomUUID(), title = "jpa-old", clientUpdatedAt = OffsetDateTime.now())
        tx.executeWithoutResult {
            em.persist(book)
            em.flush() // INSERT 트리거 발급값(@Generated)이 이 시점에 재적재된다
        }
        val id = book.id
        assertNotNull(id, "IDENTITY id 가 채워져야 한다")
        val seq1 = book.syncSeq
        val createdAt = book.createdAt
        assertNotNull(seq1, "INSERT 트리거가 발급한 sync_seq 가 재적재돼야 한다")
        assertNotNull(createdAt, "created_at 이 재적재돼야 한다")
        assertNotNull(book.updatedAt, "updated_at 이 재적재돼야 한다")
        assertTrue(seq1!! > 0, "sync_seq 는 nextval(양수)이어야 한다")

        // 별도 트랜잭션에서 update — now() 가 달라져 updated_at > created_at 비교가 성립한다.
        tx.executeWithoutResult {
            val loaded = em.find(Book::class.java, id)
            loaded.title = "jpa-new"
            em.flush()
            assertTrue(loaded.syncSeq!! > seq1, "동기화 대상(title) 변경 UPDATE → sync_seq 재발급")
            assertTrue(loaded.updatedAt!!.isAfter(createdAt), "UPDATE 트리거가 updated_at 을 서버 시계로 갱신")
        }
    }

    @Test
    fun `ExportJob JPA persist 는 성공하고 status PENDING attempts 0 으로 저장된다 (R1)`() {
        val bookId = insertBook()
        val job = ExportJob(bookId = bookId, commitMessage = "msg")
        tx.executeWithoutResult {
            em.persist(job)
            em.flush() // status/attempts 가 nullable 이던 시절엔 NULL INSERT 로 NOT NULL 위반 — 이제 즉시 flush 성공해야 한다
        }
        val jid = job.id
        assertNotNull(jid, "export_job id 가 채워져야 한다")
        assertNotNull(job.createdAt, "created_at 이 재적재돼야 한다")
        // 엔티티 기본값이 실제 DB 에 non-null 로 INSERT 됐는지 순수 SQL 로 재확인
        val status = jdbc.queryForObject("SELECT status FROM export_job WHERE id = ?", String::class.java, jid)
        val attempts = jdbc.queryForObject("SELECT attempts FROM export_job WHERE id = ?", Int::class.java, jid)
        assertEquals("PENDING", status, "JPA 가 status 를 NULL 이 아닌 'PENDING' 으로 INSERT 해야 한다(R1)")
        assertEquals(0, attempts, "attempts 는 0 으로 저장돼야 한다(R1)")
    }

    @Test
    fun `Chapter JPA persist 는 DB 생성값을 재적재하고 update 는 sync_seq 를 재발급한다`() {
        val chapter = Chapter(
            clientUuid = UUID.randomUUID(), bookId = insertBook(),
            position = 1, title = "jpa-ch", clientUpdatedAt = OffsetDateTime.now(),
        )
        tx.executeWithoutResult {
            em.persist(chapter)
            em.flush() // INSERT 트리거 발급값(@Generated)이 이 시점에 재적재된다
        }
        val id = chapter.id
        val seq1 = chapter.syncSeq
        assertNotNull(id, "IDENTITY id 가 채워져야 한다")
        assertNotNull(chapter.createdAt, "created_at 이 재적재돼야 한다")
        assertNotNull(seq1, "INSERT 트리거가 발급한 sync_seq 가 재적재돼야 한다")
        assertTrue(seq1!! > 0, "sync_seq 는 nextval(양수)이어야 한다")
        tx.executeWithoutResult {
            val loaded = em.find(Chapter::class.java, id)
            loaded.title = "jpa-ch2"
            em.flush()
            assertTrue(loaded.syncSeq!! > seq1, "동기화 대상(title) 변경 UPDATE → sync_seq 재발급")
        }
    }

    @Test
    fun `Fragment JPA persist 는 DB 생성값을 재적재하고 update 는 sync_seq 를 재발급한다`() {
        val fragment = Fragment(
            clientUuid = UUID.randomUUID(), chapterId = insertChapter(insertBook()),
            kind = "THOUGHT", memo = "m", clientUpdatedAt = OffsetDateTime.now(),
        )
        tx.executeWithoutResult {
            em.persist(fragment)
            em.flush()
        }
        val id = fragment.id
        val seq1 = fragment.syncSeq
        assertNotNull(id, "IDENTITY id 가 채워져야 한다")
        assertNotNull(fragment.createdAt, "created_at 이 재적재돼야 한다")
        assertNotNull(seq1, "INSERT 트리거가 발급한 sync_seq 가 재적재돼야 한다")
        assertTrue(seq1!! > 0, "sync_seq 는 nextval(양수)이어야 한다")
        tx.executeWithoutResult {
            val loaded = em.find(Fragment::class.java, id)
            loaded.memo = "m2"
            em.flush()
            assertTrue(loaded.syncSeq!! > seq1, "동기화 대상(memo) 변경 UPDATE → sync_seq 재발급")
        }
    }

    @Test
    fun `Entry JPA persist 는 DB 생성값을 재적재하고 update 는 sync_seq 를 재발급한다`() {
        val entry = Entry(
            clientUuid = UUID.randomUUID(), chapterId = insertChapter(insertBook()),
            clientUpdatedAt = OffsetDateTime.now(),
        )
        tx.executeWithoutResult {
            em.persist(entry)
            em.flush()
        }
        val id = entry.id
        val seq1 = entry.syncSeq
        assertNotNull(id, "IDENTITY id 가 채워져야 한다")
        assertNotNull(entry.createdAt, "created_at 이 재적재돼야 한다")
        assertNotNull(seq1, "INSERT 트리거가 발급한 sync_seq 가 재적재돼야 한다")
        assertTrue(seq1!! > 0, "sync_seq 는 nextval(양수)이어야 한다")
        tx.executeWithoutResult {
            val loaded = em.find(Entry::class.java, id)
            loaded.summary = "s"
            em.flush()
            assertTrue(loaded.syncSeq!! > seq1, "동기화 대상(summary) 변경 UPDATE → sync_seq 재발급")
        }
    }

    // ─────────────────────────── R11: chapter_id 이동 재발급 ───────────────────────────

    @Test
    fun `fragment·entry 의 chapter_id 변경(챕터 이동)도 sync_seq 재발급이다 (R11)`() {
        val book = insertBook()
        val f = insertFragment(insertChapter(book, position = 1))
        val c2 = insertChapter(book, position = 2)
        assertTrue(
            reissues("fragment", f) { jdbc.update("UPDATE fragment SET chapter_id = ? WHERE id = ?", c2, f) },
            "fragment chapter_id 이동 → 재발급",
        )
        // entry 는 chapter 당 1개(UNIQUE) — 비어있는 챕터로 이동한다.
        val e = insertEntry(insertChapter(book, position = 3))
        val c4 = insertChapter(book, position = 4)
        assertTrue(
            reissues("entry", e) { jdbc.update("UPDATE entry SET chapter_id = ? WHERE id = ?", c4, e) },
            "entry chapter_id 이동 → 재발급",
        )
    }

    // ─────────────────────────── R12: completed_at set-once ───────────────────────────

    @Test
    fun `entry completed_at 은 최초 설정 후 변경·NULL 복귀가 불가능하다 (R12)`() {
        val e = insertEntry(insertChapter(insertBook()))
        // 최초 완성 시점 설정.
        jdbc.update("UPDATE entry SET completed_at = TIMESTAMPTZ '2024-01-01 00:00:00+00' WHERE id = ?", e)
        val first = jdbc.queryForObject("SELECT completed_at FROM entry WHERE id = ?", OffsetDateTime::class.java, e)
        assertNotNull(first, "최초 completed_at 이 설정돼야 한다")

        // 다른 값으로 덮기 시도 → 값 유지 + 무효화됐으므로 completed_at 로 인한 재발급도 없다(논리 일관).
        val bumped = reissues("entry", e) {
            jdbc.update("UPDATE entry SET completed_at = TIMESTAMPTZ '2025-06-06 00:00:00+00' WHERE id = ?", e)
        }
        assertEquals(
            first, jdbc.queryForObject("SELECT completed_at FROM entry WHERE id = ?", OffsetDateTime::class.java, e),
            "다른 값으로 UPDATE 시도해도 최초 값이 유지된다",
        )
        assertFalse(bumped, "무효화된 completed_at 덮기 시도는 sync_seq 재발급을 유발하지 않는다")

        // NULL 로 되돌리기 시도 → 값 유지.
        jdbc.update("UPDATE entry SET completed_at = NULL WHERE id = ?", e)
        assertEquals(
            first, jdbc.queryForObject("SELECT completed_at FROM entry WHERE id = ?", OffsetDateTime::class.java, e),
            "NULL 로 UPDATE 시도해도 최초 값이 유지된다",
        )
    }

    // ─────────────────────────── R2: export_job updated_at touch + CASCADE ───────────────────────────

    @Test
    fun `export_job UPDATE(status 변경)는 updated_at 을 서버 시계로 진행시킨다 (R2)`() {
        val job = ExportJob(bookId = insertBook(), commitMessage = "msg")
        tx.executeWithoutResult {
            em.persist(job)
            em.flush()
        }
        val jid = job.id
        val insertedAt = job.updatedAt
        assertNotNull(insertedAt, "INSERT 시 updated_at 이 재적재돼야 한다")
        // 별도 트랜잭션에서 status UPDATE — touch 트리거가 updated_at 을 새 now() 로 갱신한다.
        tx.executeWithoutResult {
            val loaded = em.find(ExportJob::class.java, jid)
            loaded.status = "RUNNING"
            em.flush()
            assertTrue(loaded.updatedAt!!.isAfter(insertedAt), "export_job UPDATE 트리거가 updated_at 을 진행시킨다(R2)")
        }
    }

    @Test
    fun `book 삭제 시 export_job 이 CASCADE 로 함께 삭제된다`() {
        val bookId = insertBook()
        jdbc.update("INSERT INTO export_job(book_id, commit_message) VALUES (?, 'msg')", bookId)
        assertTrue(count("export_job", "book_id = ?", bookId) >= 1, "export_job 이 생성돼 있어야 한다")
        jdbc.update("DELETE FROM book WHERE id = ?", bookId)
        assertEquals(0, count("export_job", "book_id = ?", bookId), "book 삭제 시 export_job 이 CASCADE 소멸")
    }

    // ─────────────────────────── R4 / R9: 스키마 변경 확인 ───────────────────────────

    @Test
    fun `chapter position 0 은 CHECK(position 이상 1)로 거부된다 (R4)`() {
        val book = insertBook()
        assertThrows(DataIntegrityViolationException::class.java) {
            insertChapter(book, position = 0)
        }
    }

    @Test
    fun `export_job 에 book_id 단일컬럼 인덱스가 존재한다 (R9)`() {
        val cnt = jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_index i
            JOIN pg_class rel ON rel.oid = i.indrelid
            JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
            WHERE rel.relname = 'export_job' AND i.indnkeyatts = 1 AND a.attname = 'book_id'
            """.trimIndent(),
            Int::class.java,
        )!!
        assertTrue(cnt >= 1, "export_job(book_id) 인덱스(idx_export_job_book)가 있어야 한다")
    }
}
