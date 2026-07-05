package com.readlog.sync

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * V2 마이그레이션 불변식 — chk_entry_completed:
 *   CHECK (one_line IS NULL OR completed_at IS NOT NULL)
 * "완성(one_line 존재)인데 completed_at 이 NULL" 인 직접 INSERT/UPDATE 를 DB 가 차단한다(I3 강제).
 *
 * MockMvc 불필요 — 스키마 제약 검증이라 PostgresTestBase 직접 상속(순수 SQL).
 */
class EntryCompletedInvariantV2Test : PostgresTestBase() {

    private fun chapter(): Long = insertChapter(insertBook())

    @Test
    fun `one_line 이 있고 completed_at 이 NULL 인 INSERT 는 CHECK 위반이다`() {
        val ch = chapter()
        assertThrows(DataAccessException::class.java) {
            jdbc.update(
                "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
                    "VALUES (?, ?, ?, NULL, now())",
                UUID.randomUUID(), ch, "완성인데 completed_at 없음",
            )
        }
    }

    @Test
    fun `완성 상태로 one_line 을 채우면서 completed_at 을 안 채우는 UPDATE 도 CHECK 위반이다`() {
        val ch = chapter()
        val uuid = UUID.randomUUID()
        // 미완성으로 INSERT (허용)
        jdbc.update(
            "INSERT INTO entry(client_uuid, chapter_id, one_line, client_updated_at) VALUES (?, ?, NULL, now())",
            uuid, ch,
        )
        assertThrows(DataAccessException::class.java) {
            jdbc.update("UPDATE entry SET one_line = ? WHERE client_uuid = ?", "완성 전이", uuid)
        }
    }

    @Test
    fun `one_line 이 있고 completed_at 도 있으면 통과한다`() {
        val ch = chapter()
        assertDoesNotThrow {
            jdbc.update(
                "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
                    "VALUES (?, ?, ?, ?, now())",
                UUID.randomUUID(), ch, "완성", OffsetDateTime.of(2030, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC),
            )
        }
    }

    @Test
    fun `미완성(one_line NULL, completed_at NULL)은 통과한다`() {
        val ch = chapter()
        assertDoesNotThrow {
            jdbc.update(
                "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
                    "VALUES (?, ?, NULL, NULL, now())",
                UUID.randomUUID(), ch,
            )
        }
    }
}
