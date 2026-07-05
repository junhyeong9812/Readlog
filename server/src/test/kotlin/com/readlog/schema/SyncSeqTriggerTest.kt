package com.readlog.schema

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime

/**
 * sync_seq 발급 규칙 (DB 트리거 소유 — bulk/native 경로 포함 모든 write 에서 일관 발급).
 *
 * - INSERT 시 발급 / 동기화 대상 컬럼(title 등) 실변경 UPDATE 시 재발급(증가)
 * - export_dir 단독 UPDATE(서버 내부 필드) → 미재발급
 * - 같은 값 UPDATE(IS DISTINCT FROM false) → 미재발급
 * - bulk/native UPDATE 경로에서도 per-row 발급
 * - 갭 허용: 연속성(연번) assert 금지, **단조 증가만** 신뢰(PG 시퀀스 롤백 미복원).
 */
class SyncSeqTriggerTest : PostgresTestBase() {

    @Test
    fun `INSERT는 sync_seq를 발급한다`() {
        val id = insertBook()
        assertTrue(syncSeq("book", id) > 0, "INSERT 시 sync_seq(nextval)가 발급돼야 한다")
    }

    @Test
    fun `연속된 INSERT의 sync_seq는 단조 증가한다`() {
        val s1 = syncSeq("book", insertBook())
        val s2 = syncSeq("book", insertBook())
        assertTrue(s2 > s1, "나중 INSERT 의 sync_seq 가 더 커야 한다(단조 증가 — 연번은 가정 금지)")
    }

    @Test
    fun `동기화 대상 컬럼(title) 실변경 UPDATE는 sync_seq를 재발급한다`() {
        val id = insertBook(title = "old")
        val before = syncSeq("book", id)
        jdbc.update("UPDATE book SET title = ? WHERE id = ?", "new", id)
        val after = syncSeq("book", id)
        assertTrue(after > before, "title 실변경 시 sync_seq 가 증가(재발급)해야 한다: $before -> $after")
    }

    @Test
    fun `동기화 대상 컬럼 실변경 UPDATE는 updated_at도 트리거로 갱신한다`() {
        val id = insertBook(title = "old")
        val createdAt = jdbc.queryForObject(
            "SELECT created_at FROM book WHERE id = ?", OffsetDateTime::class.java, id,
        )!!
        jdbc.update("UPDATE book SET title = ? WHERE id = ?", "new", id)
        val updatedAt = jdbc.queryForObject(
            "SELECT updated_at FROM book WHERE id = ?", OffsetDateTime::class.java, id,
        )!!
        assertTrue(
            updatedAt.isAfter(createdAt),
            "UPDATE 트리거가 updated_at 을 서버 시계로 갱신해야 한다: created=$createdAt updated=$updatedAt",
        )
    }

    @Test
    fun `export_dir 단독 UPDATE는 sync_seq를 재발급하지 않는다`() {
        val id = insertBook()
        val before = syncSeq("book", id)
        jdbc.update("UPDATE book SET export_dir = ? WHERE id = ?", "dir-b$id", id)
        assertEquals(
            before, syncSeq("book", id),
            "export_dir(서버 내부 필드) 단독 변경은 동기화 대상이 아니므로 재발급 금지",
        )
    }

    @Test
    fun `같은 값으로 title을 UPDATE하면 실변경이 없어 재발급하지 않는다`() {
        val id = insertBook(title = "same")
        val before = syncSeq("book", id)
        jdbc.update("UPDATE book SET title = ? WHERE id = ?", "same", id) // IS DISTINCT FROM false
        assertEquals(
            before, syncSeq("book", id),
            "동일 값 UPDATE(실변경 없음)는 IS DISTINCT FROM 판정으로 재발급하지 않아야 한다",
        )
    }

    @Test
    fun `bulk 및 native UPDATE 경로에서도 sync_seq가 per-row 재발급된다`() {
        val a = insertBook(title = "a")
        val b = insertBook(title = "b")
        val sa = syncSeq("book", a)
        val sb = syncSeq("book", b)
        // 한 문장으로 여러 행을 갱신하는 native/bulk 경로 — JPA 콜백이 아닌 DB 트리거만이 커버한다.
        jdbc.update("UPDATE book SET title = title || '-x' WHERE id IN (?, ?)", a, b)
        assertTrue(syncSeq("book", a) > sa, "bulk UPDATE 대상 행 a 도 재발급돼야 한다")
        assertTrue(syncSeq("book", b) > sb, "bulk UPDATE 대상 행 b 도 재발급돼야 한다")
    }

    @Test
    fun `entry의 동기화 대상 컬럼 변경도 sync_seq를 재발급한다`() {
        val ch = insertChapter(insertBook())
        val id = insertEntry(ch, oneLine = null)
        val before = syncSeq("entry", id)
        // V2 정합화: chk_entry_completed 로 완성(one_line 존재)이면 completed_at 이 필수 → 함께 채운다(assert 불변).
        jdbc.update("UPDATE entry SET one_line = ?, completed_at = now() WHERE id = ?", "완성 한 문장", id)
        assertTrue(syncSeq("entry", id) > before, "entry 완성 전이(one_line 변경) 시 재발급돼야 한다")
    }
}
