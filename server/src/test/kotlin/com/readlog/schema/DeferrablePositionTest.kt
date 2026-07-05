package com.readlog.schema

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * position UNIQUE NULLS NOT DISTINCT (book_id, parent_id, position) DEFERRABLE INITIALLY DEFERRED.
 *
 * D-7: deferred 위반은 save() 가 아니라 **commit 경계**에서 터진다.
 *  → @Transactional 롤백 테스트 금지. TransactionTemplate 로 실제 commit 을 일으켜 관측한다.
 */
class DeferrablePositionTest : PostgresTestBase() {

    @Test
    fun `같은 형제 그룹의 position 중복은 commit 시점에 예외로 터진다`() {
        val book = insertBook()
        // 두 삽입은 트랜잭션 안에서는 조용하다(deferred). commit 순간 유일성 검사가 돈다.
        val ex = assertThrows(RuntimeException::class.java) {
            tx.executeWithoutResult {
                insertChapter(book, parentId = null, position = 1)
                insertChapter(book, parentId = null, position = 1)
            }
        }
        // [P1-R10] assert 강화: 예외 발생 사실뿐 아니라 근본 원인이 UNIQUE(position) 위반(SQLState 23505)임을 확인.
        //   래퍼 예외 타입(TransactionSystemException 등)은 tx manager 구현 종속이라, cause 체인의 SQLException 을 좁힌다.
        //   (지연성 자체 — 중간엔 안 터지고 commit 에서 터짐 — 의 증명은 케이스2(교환 성공)의 소관. 여기선 위반의 정체를 좁힌다.)
        val sqlEx = generateSequence(ex as Throwable) { it.cause }
            .filterIsInstance<java.sql.SQLException>()
            .firstOrNull()
        assertNotNull(sqlEx, "지연 제약 위반의 근본 원인은 SQLException(PSQLException) 이어야 한다")
        assertEquals("23505", sqlEx!!.sqlState, "position 유일성(UNIQUE) 위반 → SQLState 23505(unique_violation)")
        // 롤백됐음을 증명 — 부분 적용이 남으면 안 된다.
        assertEquals(0, count("chapter", "book_id = ?", book), "commit 실패 시 두 삽입 모두 롤백돼야 한다")
    }

    @Test
    fun `단일 트랜잭션 안에서 형제 position 1과 2를 교환하면 commit이 성공한다`() {
        val book = insertBook()
        val c1 = insertChapter(book, parentId = null, position = 1)
        val c2 = insertChapter(book, parentId = null, position = 2)

        // 교환 도중 순간적으로 position 이 겹치지만 deferred 라 commit 까지 검사가 미뤄진다.
        assertDoesNotThrow {
            tx.executeWithoutResult {
                jdbc.update("UPDATE chapter SET position = 2 WHERE id = ?", c1)
                jdbc.update("UPDATE chapter SET position = 1 WHERE id = ?", c2)
            }
        }

        assertEquals(2, jdbc.queryForObject("SELECT position FROM chapter WHERE id = ?", Int::class.java, c1))
        assertEquals(1, jdbc.queryForObject("SELECT position FROM chapter WHERE id = ?", Int::class.java, c2))
    }

    @Test
    fun `최상위 챕터(parent NULL)도 NULLS NOT DISTINCT로 position 유일성이 강제된다`() {
        val book = insertBook()
        // 둘 다 parent_id NULL, position 1 — NULLS NOT DISTINCT 라 NULL 을 같은 값으로 취급해 충돌.
        assertThrows(RuntimeException::class.java) {
            tx.executeWithoutResult {
                insertChapter(book, parentId = null, position = 1)
                insertChapter(book, parentId = null, position = 1)
            }
        }
    }
}
