package com.readlog.export.render

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * ★blind (spec 변경파일 RenderedTree 행 + D-2)★
 *
 * 구현자 전제 — 값 객체:
 *   class RenderedTree {
 *       fun add(path: String, content: String)   // 경로 검증·중복 즉시 예외
 *       val entries: Map<String, String>          // 경로 오름차순 순회(정렬 맵)
 *   }
 * 예외 계약:
 *   - 상대경로만 허용. 절대경로('/' 시작)·'..' 세그먼트 포함 → IllegalArgumentException.
 *   - 이미 존재하는 경로 재추가 → IllegalStateException (중복 즉시 예외, D-2).
 * 순회 계약: entries 는 경로(key) 오름차순으로 순회된다(삽입 순서 무관).
 */
class RenderedTreeTest {

    @Test
    fun `엔트리는 경로 오름차순으로 순회된다`() {
        val tree = RenderedTree()
        tree.add("02-b.md", "B")
        tree.add("00-목차.md", "T")
        tree.add("01-a/00-정리.md", "A")

        val keys = tree.entries.keys.toList()
        assertEquals(keys.sorted(), keys, "entries 는 경로 오름차순이어야 한다")
        assertEquals(listOf("00-목차.md", "01-a/00-정리.md", "02-b.md"), keys)
    }

    @Test
    fun `추가한 내용이 경로별로 보존된다`() {
        val tree = RenderedTree()
        tree.add("00-목차.md", "목차내용")
        tree.add("01-장.md", "장내용")

        assertEquals("목차내용", tree.entries["00-목차.md"])
        assertEquals("장내용", tree.entries["01-장.md"])
        assertEquals(2, tree.entries.size)
    }

    @Test
    fun `중복 경로 추가는 즉시 예외다`() {
        val tree = RenderedTree()
        tree.add("00-목차.md", "first")
        assertThrows(IllegalStateException::class.java) {
            tree.add("00-목차.md", "second")
        }
    }

    @Test
    fun `절대경로는 거부된다`() {
        val tree = RenderedTree()
        assertThrows(IllegalArgumentException::class.java) {
            tree.add("/etc/passwd", "x")
        }
    }

    @Test
    fun `상위참조 경로는 거부된다`() {
        val tree = RenderedTree()
        assertThrows(IllegalArgumentException::class.java) {
            tree.add("../outside.md", "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            tree.add("a/../../b.md", "x")
        }
    }

    @Test
    fun `정상적인 중첩 상대경로는 허용된다`() {
        val tree = RenderedTree()
        tree.add("책-b1/02-장/01-소장.md", "내용")
        assertEquals("내용", tree.entries["책-b1/02-장/01-소장.md"])
    }
}
