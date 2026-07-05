package com.readlog.export.render

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * ★fix-verification (리뷰 반영 회귀 — P1 findings)★
 *
 * 이 파일은 phase-01(export/render) 리뷰에서 도출된 수정들이 실제로 계약을 만족하는지 못박는다.
 * blind 원칙 유지: 기존 blind 테스트의 assert 를 약화하지 않고 **강화·추가만** 한다.
 *
 * 커버:
 *  - P1R1  entries 불변성(캐스팅 변조 차단) + 순서 결정론(keys 리스트 비교)
 *  - P1R2  플랫폼 절대경로 거부(문자열 '/' 외 Path 기반 병행) + 정상 상대경로 통과 유지
 *  - P1R3  NN pad 폭 = 형제 그룹 최대 자릿수(최소 2) → 100+ 에서도 사전순=position순(3자리 pad 정렬)
 *  - P1R4  형제 정렬 position,id tie-break — 같은 position 다른 id 는 id 순(DTO 레벨 tie-break)
 *  - P1R6  완성(oneLine!=null)인데 completedAt==null → require 실패
 *  - 00-목차 정확 2칸/레벨 들여쓰기
 */
class RenderFixVerificationTest {

    private val renderer = BookRenderer()

    private fun done(
        oneLine: String = "한문장",
        completedAt: OffsetDateTime? = OffsetDateTime.of(2026, 7, 4, 3, 0, 0, 0, ZoneOffset.UTC),
    ) = EntrySnapshot(oneLine = oneLine, completedAt = completedAt)

    private fun files(snapshot: BookSnapshot) = renderer.render(snapshot).entries

    // ── P1R1: entries 불변 뷰 — 캐스팅으로 변조 시도해도 막힌다 ─────────────────────────
    @Test
    fun `entries 는 캐스팅해도 변조되지 않고 원본이 보존된다 (P1R1)`() {
        val tree = RenderedTree()
        tree.add("00-목차.md", "T")
        tree.add("01-장.md", "C")

        val view = tree.entries
        @Suppress("UNCHECKED_CAST")
        assertThrows(UnsupportedOperationException::class.java) {
            (view as MutableMap<String, String>)["침입.md"] = "x"
        }
        assertEquals(listOf("00-목차.md", "01-장.md"), tree.entries.keys.toList(), "원본은 훼손되지 않는다")
    }

    // ── P1R1: 순서 결정론 — 두 번 렌더한 keys 리스트가 동일 + 오름차순 ────────────────────
    @Test
    fun `같은 snapshot 의 keys 리스트는 두 번 렌더해도 동일하고 오름차순이다 (P1R1)`() {
        val a = ChapterNode(id = 1, position = 2, title = "나", entry = done())
        val b = ChapterNode(id = 2, position = 1, title = "가", entry = done())
        val snap = BookSnapshot(id = 1, title = "책", chapters = listOf(a, b))

        val keys1 = files(snap).keys.toList()
        val keys2 = files(snap).keys.toList()
        assertEquals(keys1, keys2, "결정론: 같은 snapshot → 같은 keys 리스트")
        assertEquals(keys1.sorted(), keys1, "keys 는 오름차순")
    }

    // ── P1R2: 플랫폼 절대경로 거부 + 정상 상대경로 통과 유지 ──────────────────────────────
    @Test
    fun `절대경로는 거부되고 정상 중첩 상대경로는 통과한다 (P1R2)`() {
        val tree = RenderedTree()
        assertThrows(IllegalArgumentException::class.java) { tree.add("/etc/passwd", "x") }
        // 새 Path 기반 검사가 정상 상대경로를 오탐하지 않아야 한다(회귀 방지).
        tree.add("책-b1/02-장/01-소장.md", "내용")
        assertEquals("내용", tree.entries["책-b1/02-장/01-소장.md"])
    }

    // ── P1R3 + P1R4: 형제 100+ → 3자리 pad, 사전순=position순 보존 ──────────────────────
    @Test
    fun `형제에 세자리 position 이 있으면 pad 폭이 3으로 커지고 사전순이 position 순과 같다 (P1R3)`() {
        val chapters = listOf(
            ChapterNode(id = 1, position = 1, title = "가", entry = done()),
            ChapterNode(id = 2, position = 2, title = "나", entry = done()),
            ChapterNode(id = 3, position = 100, title = "백", entry = done()),
        )
        val out = files(BookSnapshot(id = 9, title = "책", chapters = chapters))

        assertTrue(out.containsKey("책-b9/001-가.md"), "폭 3 zero-pad: 001")
        assertTrue(out.containsKey("책-b9/002-나.md"))
        assertTrue(out.containsKey("책-b9/100-백.md"))

        // 챕터 파일들만 뽑아 사전순 정렬 = position 순.
        val chapterKeys = out.keys.filter { it != "책-b9/00-목차.md" }
        assertEquals(listOf("책-b9/001-가.md", "책-b9/002-나.md", "책-b9/100-백.md"), chapterKeys,
            "사전순 순회가 position 오름차순과 일치해야 한다(pad 폭 결정론)")
    }

    @Test
    fun `형제가 모두 한자리면 pad 폭은 최소 2를 유지한다 (P1R3)`() {
        val chapters = listOf(
            ChapterNode(id = 1, position = 1, title = "가", entry = done()),
            ChapterNode(id = 2, position = 3, title = "다", entry = done()),
        )
        val out = files(BookSnapshot(id = 3, title = "책", chapters = chapters))
        assertTrue(out.containsKey("책-b3/01-가.md"), "한자리 형제 → 최소 폭 2")
        assertTrue(out.containsKey("책-b3/03-다.md"))
    }

    // ── P1R4: 같은 position 다른 id → id tie-break(목차/렌더 순서) ───────────────────────
    @Test
    fun `같은 position 이면 id 오름차순으로 tie-break 된다 (P1R4)`() {
        // DB(V1)에선 UNIQUE 제약으로 형제 동률 position 이 불가하지만, DTO 레벨 정렬 계약은 id tie-break 다.
        val high = ChapterNode(id = 200, position = 1, title = "나중", entry = done())
        val low = ChapterNode(id = 100, position = 1, title = "먼저", entry = done())
        val toc = files(BookSnapshot(id = 5, title = "책", chapters = listOf(high, low)))["책-b5/00-목차.md"]!!
        assertTrue(toc.indexOf("먼저") < toc.indexOf("나중"), "id 100 이 id 200 보다 먼저 나열돼야 한다")
    }

    // ── P1R6: 완성인데 completedAt==null → require 실패 ─────────────────────────────────
    @Test
    fun `완성 entry 인데 completedAt 이 null 이면 렌더가 예외를 던진다 (P1R6)`() {
        val bad = ChapterNode(id = 1, position = 1, title = "장", entry = done(oneLine = "완성", completedAt = null))
        assertThrows(IllegalArgumentException::class.java) {
            renderer.render(BookSnapshot(id = 1, title = "책", chapters = listOf(bad)))
        }
    }

    // ── 00-목차 정확 2칸/레벨 들여쓰기 ─────────────────────────────────────────────────
    @Test
    fun `목차 들여쓰기는 정확히 레벨당 2칸이다`() {
        val grand = ChapterNode(id = 3, position = 1, title = "손자", entry = done())
        val child = ChapterNode(id = 2, position = 1, title = "자식", entry = done(), children = listOf(grand))
        val parent = ChapterNode(id = 1, position = 1, title = "부모", entry = done(), children = listOf(child))
        val toc = files(BookSnapshot(id = 1, title = "책", chapters = listOf(parent)))["책-b1/00-목차.md"]!!

        val parentLine = toc.lineSequence().first { it.contains("부모") }
        val childLine = toc.lineSequence().first { it.contains("자식") }
        val grandLine = toc.lineSequence().first { it.contains("손자") }
        assertEquals("- [x] 부모", parentLine, "깊이 0 = 들여쓰기 없음")
        assertEquals("  - [x] 자식", childLine, "깊이 1 = 정확히 2칸")
        assertEquals("    - [x] 손자", grandLine, "깊이 2 = 정확히 4칸")
    }

    // ── P1R5: 자모 블록 slug 보존(치환되지 않음) ──────────────────────────────────────
    @Test
    fun `한글 자모 블록 문자는 slug 에서 하이픈으로 치환되지 않는다 (P1R5)`() {
        // U+1100(Hangul Jamo), U+A960(Extended-A), U+D7B0(Extended-B) 는 화이트리스트여야 한다.
        val jamo = "ᄀꥠힰ"
        assertEquals(jamo, Slug.slugify(jamo), "자모 블록 문자는 그대로 보존")
        assertFalse(Slug.slugify(jamo).contains('-'), "자모가 '-'로 치환되면 안 된다")
    }
}
