package com.readlog.schema

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.springframework.dao.DataIntegrityViolationException
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * design §3 스키마 제약 전수 — Flyway SQL 이 정본이므로 엔티티가 아니라 순수 SQL 위반으로 검증한다.
 * IMMEDIATE 제약은 각 INSERT(autocommit)에서 바로 터지므로 assertThrows 로 관측한다.
 */
class ConstraintTest : PostgresTestBase() {

    // ── client_uuid UNIQUE (4 테이블 공통 멱등 키) ──

    @Test
    fun `book client_uuid 중복 INSERT는 실패한다`() {
        val u = UUID.randomUUID()
        insertBook(uuid = u)
        assertThrows(DataIntegrityViolationException::class.java) {
            insertBook(uuid = u)
        }
    }

    @Test
    fun `chapter client_uuid 중복 INSERT는 실패한다`() {
        val book = insertBook()
        val u = UUID.randomUUID()
        insertChapter(book, position = 1, uuid = u)
        assertThrows(DataIntegrityViolationException::class.java) {
            insertChapter(book, position = 2, uuid = u)
        }
    }

    @Test
    fun `fragment client_uuid 중복 INSERT는 실패한다`() {
        val ch = insertChapter(insertBook())
        val u = UUID.randomUUID()
        insertFragment(ch, uuid = u)
        assertThrows(DataIntegrityViolationException::class.java) {
            insertFragment(ch, uuid = u)
        }
    }

    @Test
    fun `entry client_uuid 중복 INSERT는 실패한다`() {
        val book = insertBook()
        val ch1 = insertChapter(book, position = 1)
        val ch2 = insertChapter(book, position = 2)
        val u = UUID.randomUUID()
        insertEntry(ch1, uuid = u)
        // 서로 다른 챕터라 chapter_id UNIQUE 가 아니라 client_uuid UNIQUE 가 걸리는 것을 격리한다.
        assertThrows(DataIntegrityViolationException::class.java) {
            insertEntry(ch2, uuid = u)
        }
    }

    // ── entry: 챕터당 1개 (chapter_id UNIQUE) + one_line CHECK ──

    @Test
    fun `한 챕터에 entry는 하나만 가능하다`() {
        val ch = insertChapter(insertBook())
        insertEntry(ch)
        assertThrows(DataIntegrityViolationException::class.java) {
            insertEntry(ch) // 같은 chapter_id, 다른 client_uuid
        }
    }

    @Test
    fun `공백뿐인 one_line은 CHECK로 거부된다`() {
        val ch = insertChapter(insertBook())
        assertThrows(DataIntegrityViolationException::class.java) {
            insertEntry(ch, oneLine = "   ")
        }
    }

    @Test
    fun `빈 문자열 one_line은 CHECK로 거부된다`() {
        val ch = insertChapter(insertBook())
        assertThrows(DataIntegrityViolationException::class.java) {
            insertEntry(ch, oneLine = "")
        }
    }

    @Test
    fun `null one_line은 미완성으로 허용된다`() {
        val ch = insertChapter(insertBook())
        val id = insertEntry(ch, oneLine = null)
        assertEquals(1, count("entry", "id = ?", id), "미완성 entry(one_line NULL)는 저장돼야 한다")
    }

    // ── fragment.kind CHECK ──

    @Test
    fun `허용되지 않은 kind 값은 CHECK로 거부된다`() {
        val ch = insertChapter(insertBook())
        assertThrows(DataIntegrityViolationException::class.java) {
            insertFragment(ch, kind = "HAPPY")
        }
    }

    @Test
    fun `허용된 세 kind 값은 저장된다`() {
        val ch = insertChapter(insertBook())
        for (k in listOf("THOUGHT", "FEELING", "SENSE")) {
            insertFragment(ch, kind = k)
        }
        assertEquals(3, count("fragment", "chapter_id = ?", ch))
    }

    // ── 복합 FK (book_id, parent_id) → chapter(book_id, id): parent 는 같은 책이어야 ──

    @Test
    fun `다른 책의 챕터를 parent로 지정하면 복합 FK로 거부된다`() {
        val book1 = insertBook()
        val book2 = insertBook()
        val parentInBook1 = insertChapter(book1, position = 1)
        assertThrows(DataIntegrityViolationException::class.java) {
            // book2 소속인데 parent_id 는 book1 의 챕터 → (book2, parentInBook1) 참조 대상 없음
            insertChapter(book2, parentId = parentInBook1, position = 1)
        }
    }

    @Test
    fun `같은 책의 챕터를 parent로 지정하면 허용된다`() {
        val book = insertBook()
        val parent = insertChapter(book, position = 1)
        val child = insertChapter(book, parentId = parent, position = 1)
        assertEquals(1, count("chapter", "id = ?", child))
    }

    // ── FK ON DELETE CASCADE: book 삭제 → 하위 전부 소멸 ──

    @Test
    fun `book 삭제는 하위 chapter fragment entry를 CASCADE로 소멸시킨다`() {
        val book = insertBook()
        val ch = insertChapter(book)
        insertFragment(ch)
        insertEntry(ch)
        jdbc.update("DELETE FROM book WHERE id = ?", book)
        assertEquals(0, count("chapter", "book_id = ?", book), "chapter 가 CASCADE 삭제돼야 한다")
        assertEquals(0, count("fragment", "chapter_id = ?", ch), "fragment 가 CASCADE 삭제돼야 한다")
        assertEquals(0, count("entry", "chapter_id = ?", ch), "entry 가 CASCADE 삭제돼야 한다")
    }

    // ── NOT NULL 주요 컬럼 ──

    @Test
    fun `book title은 NOT NULL이다`() {
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO book(client_uuid, title, client_updated_at) VALUES (?, NULL, now())",
                UUID.randomUUID(),
            )
        }
    }

    @Test
    fun `book client_updated_at은 NOT NULL이다`() {
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO book(client_uuid, title, client_updated_at) VALUES (?, 't', NULL)",
                UUID.randomUUID(),
            )
        }
    }

    @Test
    fun `fragment memo는 NOT NULL이다`() {
        val ch = insertChapter(insertBook())
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO fragment(client_uuid, chapter_id, kind, memo, client_updated_at) " +
                    "VALUES (?, ?, 'THOUGHT', NULL, now())",
                UUID.randomUUID(), ch,
            )
        }
    }

    // ── export_dir UNIQUE ──

    @Test
    fun `export_dir 중복은 UNIQUE로 거부된다`() {
        val dir = "slug-shared-${UUID.randomUUID()}"
        insertBook(exportDir = dir)
        assertThrows(DataIntegrityViolationException::class.java) {
            insertBook(exportDir = dir)
        }
    }

    @Test
    fun `export_dir이 NULL인 book은 여러 개 허용된다`() {
        // plain UNIQUE 는 NULL 을 구분(distinct)하므로 다수 NULL 이 공존한다.
        insertBook(exportDir = null)
        insertBook(exportDir = null)
    }

    // ── export_job.status CHECK ──

    @Test
    fun `export_job status는 허용 값만 가능하다`() {
        val book = insertBook()
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "INSERT INTO export_job(book_id, commit_message, status) VALUES (?, 'msg', 'BOGUS')",
                book,
            )
        }
    }

    @Test
    fun `export_job은 status 기본값 PENDING으로 생성된다`() {
        val book = insertBook()
        val id = jdbc.queryForObject(
            "INSERT INTO export_job(book_id, commit_message) VALUES (?, 'msg') RETURNING id",
            Long::class.java, book,
        )!!
        val status = jdbc.queryForObject("SELECT status FROM export_job WHERE id = ?", String::class.java, id)
        assertEquals("PENDING", status, "export_job status 기본값은 PENDING 이어야 한다")
    }
}
