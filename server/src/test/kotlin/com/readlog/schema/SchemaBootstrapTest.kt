package com.readlog.schema

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 기동 성공 = Flyway V1 적용 + `ddl-auto: validate`(엔티티↔스키마 1:1) 통과.
 * + design §3 카탈로그 객체(시퀀스·테이블·sync_seq 인덱스) 존재 확인.
 */
class SchemaBootstrapTest : PostgresTestBase() {

    @Test
    fun `컨텍스트가 기동하면 Flyway 적용과 ddl-auto validate가 통과한 것이다`() {
        // 여기까지 왔다는 것 자체가 컨텍스트 기동 성공(Flyway migrate + validate) 증거.
        val one = jdbc.queryForObject("SELECT 1", Int::class.java)
        assertEquals(1, one, "테스트 컨텍스트에서 DB 연결이 살아있어야 한다")
    }

    @Test
    fun `readlog_sync_seq 시퀀스가 존재한다`() {
        val cnt = jdbc.queryForObject(
            "SELECT count(*) FROM pg_sequences WHERE sequencename = 'readlog_sync_seq'",
            Int::class.java,
        )
        assertEquals(1, cnt, "design §3 전역 단조 시퀀스 readlog_sync_seq 가 있어야 한다")
    }

    @Test
    fun `5개 테이블이 전부 존재한다`() {
        for (t in listOf("book", "chapter", "fragment", "entry", "export_job")) {
            val reg = jdbc.queryForObject("SELECT to_regclass(?)", String::class.java, t)
            assertNotNull(reg, "테이블 $t 가 존재해야 한다")
        }
    }

    @Test
    fun `4개 동기화 테이블에 sync_seq 인덱스가 존재한다`() {
        for (t in listOf("book", "chapter", "fragment", "entry")) {
            val cnt = jdbc.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE tablename = ? AND indexdef LIKE '%sync_seq%'",
                Int::class.java, t,
            )!!
            assertTrue(cnt >= 1, "$t 에 sync_seq 인덱스가 있어야 한다 (증분 pull 커서 성능)")
        }
    }
}
