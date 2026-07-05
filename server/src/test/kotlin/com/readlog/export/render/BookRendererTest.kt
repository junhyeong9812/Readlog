package com.readlog.export.render

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * ★blind (spec BookRenderer 행 + design §6 파일구조·템플릿 + 설계메모 D-3/D-5)★
 *
 * ── 구현자 전제: snapshot DTO shape (렌더에 필요한 전 필드) ──
 *   data class BookSnapshot(
 *       val id: Long, val title: String,
 *       val author: String? = null,
 *       val chapters: List<ChapterNode> = emptyList(),   // 최상위(parent=null) 챕터들
 *   )
 *   data class ChapterNode(
 *       val id: Long, val position: Int, val title: String,
 *       val entry: EntrySnapshot? = null,                 // 없으면 null = 미완성
 *       val fragments: List<FragmentSnapshot> = emptyList(),
 *       val children: List<ChapterNode> = emptyList(),
 *   )
 *   data class EntrySnapshot(
 *       val summary: String? = null, val refined: String? = null,
 *       val oneLine: String? = null,                      // 완성 판정: oneLine != null (I3)
 *       val completedAt: OffsetDateTime? = null,          // KST 완성일 원천 (완성 시 non-null)
 *   )
 *   data class FragmentSnapshot(
 *       val kind: String,                                 // "THOUGHT" | "FEELING" | "SENSE"
 *       val memo: String, val location: String? = null,
 *   )
 *
 * ── 구현자 전제: 렌더러 ──
 *   class BookRenderer { fun render(snapshot: BookSnapshot): RenderedTree }
 *
 * 규칙:
 *   - 책 폴더 = "{책slug}-b{id}". slug = Slug.slugify(title).
 *   - 항상 "{책폴더}/00-목차.md" 생성(체크박스 트리, 들여쓰기=깊이 2칸/레벨).
 *   - 완성(oneLine != null) entry 만 파일 생성.
 *   - 리프 챕터 → "{NN}-{챕터slug}.md" (NN = position 2자리 zero-pad).
 *   - 자식 있는 챕터 → 폴더 "{NN}-{챕터slug}/", 그 안:
 *       · 부모 자신이 완성이면 "00-정리.md" (D-3: 미완성 부모면 없음)
 *       · 자식 파일들.
 *   - 템플릿(design §6): 헤더 "# {완성일 KST yyyy-MM-dd} | 『{책제목}』 — {챕터경로}",
 *       "## 1. 뽑아내기" / "### 내용 정리 (사실)" {summary} /
 *       "### 나의 반응 (조각)" 각 조각 "- ({생각|감정|감각}) {memo} — {location}",
 *       "## 2. 다듬고 줄이기" {refined}, "## 3. 한 문장 압축" "> {oneLine}".
 *   - kind 표기: THOUGHT→생각, FEELING→감정, SENSE→감각.
 *   - 챕터경로 = 최상위 챕터는 자기 제목 하나(중첩 구분자는 상세 미지정 → 최상위만 정확 검증).
 *   - 완성일 = completedAt 을 Asia/Seoul LocalDate 로.
 *   - 결정론(C-8): 같은 snapshot → 완전 동일 Map. 형제는 position 오름차순.
 */
class BookRendererTest {

    private val renderer = BookRenderer()

    // ── 완성 entry 헬퍼 (completedAt 은 명시 UTC 순간) ──
    private fun done(
        summary: String? = null,
        refined: String? = null,
        oneLine: String = "한문장",
        completedAt: OffsetDateTime = OffsetDateTime.of(2026, 7, 4, 3, 0, 0, 0, ZoneOffset.UTC),
    ) = EntrySnapshot(summary = summary, refined = refined, oneLine = oneLine, completedAt = completedAt)

    private fun book(vararg chapters: ChapterNode, id: Long = 1, title: String = "책") =
        BookSnapshot(id = id, title = title, chapters = chapters.toList())

    private fun files(snapshot: BookSnapshot): Map<String, String> = renderer.render(snapshot).entries

    // ────────────────────────────────────────────────────────────────

    @Test
    fun `완성 챕터만 파일이 생기고 미완성 챕터는 파일이 없다`() {
        val done1 = ChapterNode(id = 10, position = 1, title = "완성장", entry = done(oneLine = "완성됨"))
        val undone = ChapterNode(id = 11, position = 2, title = "미완장", entry = null)
        val out = files(book(done1, undone, id = 1, title = "책"))

        assertTrue(out.containsKey("책-b1/00-목차.md"), "00-목차.md 는 항상 있어야 한다")
        assertTrue(out.containsKey("책-b1/01-완성장.md"), "완성 리프는 NN-slug.md")
        assertFalse(out.keys.any { it.contains("미완장") }, "미완성 챕터 파일은 없어야 한다")

        val toc = out["책-b1/00-목차.md"]!!
        assertTrue(toc.contains("- [x] 완성장"), "완성 챕터는 체크됨")
        assertTrue(toc.contains("- [ ] 미완장"), "미완성 챕터는 미체크")
    }

    @Test
    fun `미완성 부모 아래 완성 자식이면 폴더는 생기고 00-정리는 없다 (D-3)`() {
        val child = ChapterNode(id = 21, position = 1, title = "자식", entry = done(oneLine = "자식완성"))
        val parent = ChapterNode(id = 20, position = 1, title = "부모", entry = null, children = listOf(child))
        val out = files(book(parent, id = 2))

        assertTrue(out.containsKey("책-b2/01-부모/01-자식.md"), "자식 파일이 부모 폴더 안에 놓인다(폴더 생성)")
        assertFalse(out.containsKey("책-b2/01-부모/00-정리.md"), "미완성 부모는 00-정리.md 없음")

        val toc = out["책-b2/00-목차.md"]!!
        assertTrue(toc.contains("- [ ] 부모"), "미완성 부모는 미체크")
        assertTrue(toc.contains("- [x] 자식"), "완성 자식은 체크")
    }

    @Test
    fun `완성 부모는 폴더 안에 00-정리md 를 갖는다`() {
        val child = ChapterNode(id = 31, position = 1, title = "자식", entry = done(oneLine = "자식완성"))
        val parent = ChapterNode(id = 30, position = 1, title = "부모", entry = done(oneLine = "부모완성"), children = listOf(child))
        val out = files(book(parent, id = 3))

        assertTrue(out.containsKey("책-b3/01-부모/00-정리.md"), "완성 부모는 00-정리.md 생성")
        assertTrue(out.containsKey("책-b3/01-부모/01-자식.md"))
    }

    @Test
    fun `헤더는 완성일 KST 와 책제목 챕터경로를 포함한다`() {
        // completedAt = 2026-07-04T03:00Z → KST 2026-07-04T12:00 → 2026-07-04
        val ch = ChapterNode(
            id = 40, position = 1, title = "1장",
            entry = done(oneLine = "요약된 한 문장", completedAt = OffsetDateTime.of(2026, 7, 4, 3, 0, 0, 0, ZoneOffset.UTC)),
        )
        val out = files(book(ch, id = 5, title = "데미안"))
        val content = out["데미안-b5/01-1장.md"]!!
        val header = content.lineSequence().first { it.startsWith("# ") }
        assertEquals("# 2026-07-04 | 『데미안』 — 1장", header)
    }

    @Test
    fun `완성일은 UTC 를 Asia_Seoul 로 변환한 날짜다 (경계 케이스)`() {
        // 2026-07-03T15:00:00Z → KST 2026-07-04T00:00 → 2026-07-04
        val late = ChapterNode(id = 50, position = 1, title = "장",
            entry = done(oneLine = "x", completedAt = OffsetDateTime.parse("2026-07-03T15:00:00Z")))
        val header1 = files(book(late, id = 6, title = "책"))["책-b6/01-장.md"]!!
            .lineSequence().first { it.startsWith("# ") }
        assertTrue(header1.startsWith("# 2026-07-04 |"), "15:00Z 는 KST 로 다음날: $header1")

        // 2026-07-03T14:59:59Z → KST 2026-07-03T23:59 → 2026-07-03
        val early = ChapterNode(id = 51, position = 1, title = "장",
            entry = done(oneLine = "x", completedAt = OffsetDateTime.parse("2026-07-03T14:59:59Z")))
        val header2 = files(book(early, id = 7, title = "책"))["책-b7/01-장.md"]!!
            .lineSequence().first { it.startsWith("# ") }
        assertTrue(header2.startsWith("# 2026-07-03 |"), "14:59:59Z 는 KST 로 같은날: $header2")
    }

    @Test
    fun `템플릿 섹션과 조각 종류 표기와 한문장 압축 인용이 렌더된다`() {
        val frags = listOf(
            FragmentSnapshot(kind = "THOUGHT", memo = "생각메모", location = "p12"),
            FragmentSnapshot(kind = "FEELING", memo = "감정메모", location = "p13"),
            FragmentSnapshot(kind = "SENSE", memo = "감각메모", location = "p14"),
        )
        val ch = ChapterNode(
            id = 60, position = 1, title = "1장", fragments = frags,
            entry = done(summary = "사실정리내용", refined = "다듬은글내용", oneLine = "압축한문장"),
        )
        val content = files(book(ch, id = 8, title = "책"))["책-b8/01-1장.md"]!!

        assertTrue(content.contains("## 1. 뽑아내기"))
        assertTrue(content.contains("### 내용 정리 (사실)"))
        assertTrue(content.contains("사실정리내용"))
        assertTrue(content.contains("### 나의 반응 (조각)"))
        assertTrue(content.contains("- (생각) 생각메모 — p12"), "THOUGHT→생각")
        assertTrue(content.contains("- (감정) 감정메모 — p13"), "FEELING→감정")
        assertTrue(content.contains("- (감각) 감각메모 — p14"), "SENSE→감각")
        assertTrue(content.contains("## 2. 다듬고 줄이기"))
        assertTrue(content.contains("다듬은글내용"))
        assertTrue(content.contains("## 3. 한 문장 압축"))
        assertTrue(content.contains("> 압축한문장"), "한문장압축은 인용(>) 으로")
    }

    @Test
    fun `같은 snapshot 을 두 번 렌더하면 완전히 동일한 Map 이다 (결정론)`() {
        val ch1 = ChapterNode(id = 71, position = 1, title = "가", entry = done(oneLine = "일"))
        val ch2 = ChapterNode(id = 72, position = 2, title = "나", entry = done(oneLine = "이"),
            children = listOf(ChapterNode(id = 73, position = 1, title = "나-1", entry = done(oneLine = "삼"))))
        val snap = book(ch1, ch2, id = 9, title = "결정론책")

        assertEquals(files(snap), files(snap))
    }

    @Test
    fun `형제 챕터는 position 오름차순으로 렌더된다`() {
        // 리스트 순서를 position 과 반대로 넣어도 출력은 position 순이어야 한다.
        val chB = ChapterNode(id = 82, position = 2, title = "둘째", entry = done(oneLine = "b"))
        val chA = ChapterNode(id = 81, position = 1, title = "첫째", entry = done(oneLine = "a"))
        val out = files(book(chB, chA, id = 4, title = "책"))  // 역순 입력

        // NN 접두사 = position (2자리)
        assertTrue(out.containsKey("책-b4/01-첫째.md"), "position 1 → 01-")
        assertTrue(out.containsKey("책-b4/02-둘째.md"), "position 2 → 02-")

        // 목차의 챕터 나열도 position 오름차순
        val toc = out["책-b4/00-목차.md"]!!
        assertTrue(toc.indexOf("첫째") < toc.indexOf("둘째"), "목차는 position 순: 첫째가 먼저")
    }

    @Test
    fun `00-목차 체크박스는 트리 깊이만큼 들여쓰기된다`() {
        val child = ChapterNode(id = 91, position = 1, title = "자식장", entry = done(oneLine = "c"))
        val parent = ChapterNode(id = 90, position = 1, title = "부모장", entry = done(oneLine = "p"), children = listOf(child))
        val toc = files(book(parent, id = 12, title = "책"))["책-b12/00-목차.md"]!!

        val parentLine = toc.lineSequence().first { it.contains("부모장") }
        val childLine = toc.lineSequence().first { it.contains("자식장") }
        assertFalse(parentLine.startsWith(" "), "최상위 부모는 들여쓰기 없음: '$parentLine'")
        assertTrue(childLine.startsWith(" "), "자식은 들여쓰기됨: '$childLine'")
        assertTrue(childLine.contains("- [x] 자식장"))
    }
}
