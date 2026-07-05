package com.readlog.export.render

import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * snapshot → staging 파일 트리 (순수 함수 — 파일 IO 없음, RenderedTree 반환).
 *
 * 규칙(design §6 파일구조·템플릿 + 설계메모 D-3/D-5):
 *   - 책 폴더 = "{책slug}-b{id}". 항상 "{책폴더}/00-목차.md"(체크박스 트리, 들여쓰기=깊이 2칸/레벨).
 *   - 완성(oneLine != null) entry 만 파일 생성.
 *   - 리프 챕터 → "{NN}-{챕터slug}.md" (NN = position zero-pad, 폭은 형제 그룹 규칙 — 아래).
 *   - 자식 있는 챕터 → 폴더 "{NN}-{챕터slug}/": 부모가 완성이면 "00-정리.md"(D-3), 그리고 자식들.
 *   - 형제는 position 오름차순, 동률은 id tie-break(C-8, DAO 정렬과 통일 — P1R4).
 *   - NN pad 폭 = **형제 그룹 내 최대 position 자릿수(최소 2)**(A-1): 100+ 형제가 있어도 사전순=position순 보존.
 *     locale 비의존 padStart 사용(P1R3 — %02d 는 로케일별 숫자로 나올 위험).
 *   - 완성일 = completedAt 을 Asia/Seoul LocalDate 로(D-5).
 *   - 결정론(C-8): 같은 snapshot → 완전 동일 Map.
 */
class BookRenderer {
    private val seoul = ZoneId.of("Asia/Seoul")
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    fun render(snapshot: BookSnapshot): RenderedTree {
        val tree = RenderedTree()
        val bookFolder = "${Slug.slugify(snapshot.title)}-b${snapshot.id}"

        tree.add("$bookFolder/00-목차.md", renderToc(snapshot))

        val roots = snapshot.chapters.sortedByPositionThenId()
        val width = padWidth(roots)
        for (ch in roots) {
            renderChapter(tree, ch, bookFolder, emptyList(), snapshot.title, width)
        }
        return tree
    }

    // ── 00-목차.md (체크박스 트리) ──

    private fun renderToc(snapshot: BookSnapshot): String = buildString {
        appendLine("# 목차")
        appendLine()
        for (ch in snapshot.chapters.sortedByPositionThenId()) {
            appendTocLine(this, ch, 0)
        }
    }

    private fun appendTocLine(sb: StringBuilder, ch: ChapterNode, depth: Int) {
        val indent = "  ".repeat(depth)
        val box = if (isComplete(ch)) "[x]" else "[ ]"
        sb.appendLine("$indent- $box ${ch.title}")
        for (c in ch.children.sortedByPositionThenId()) {
            appendTocLine(sb, c, depth + 1)
        }
    }

    // ── 챕터 파일/폴더 ──

    private fun renderChapter(
        tree: RenderedTree,
        chapter: ChapterNode,
        parentPath: String,
        ancestorTitles: List<String>,
        bookTitle: String,
        padWidth: Int,
    ) {
        val nn = chapter.position.toString().padStart(padWidth, '0')
        val slug = Slug.slugify(chapter.title)
        val titlePath = ancestorTitles + chapter.title

        if (chapter.children.isNotEmpty()) {
            val folder = "$parentPath/$nn-$slug"
            // D-3: 부모가 완성일 때만 00-정리.md. 미완성 부모여도 폴더는 자식 배치로 생긴다.
            if (isComplete(chapter)) {
                tree.add("$folder/00-정리.md", renderEntry(chapter, bookTitle, titlePath))
            }
            val children = chapter.children.sortedByPositionThenId()
            val childWidth = padWidth(children)
            for (c in children) {
                renderChapter(tree, c, folder, titlePath, bookTitle, childWidth)
            }
        } else {
            if (isComplete(chapter)) {
                tree.add("$parentPath/$nn-$slug.md", renderEntry(chapter, bookTitle, titlePath))
            }
        }
    }

    /** 형제 그룹의 NN pad 폭 = 최대 position 자릿수(최소 2). 같은 snapshot → 같은 폭(결정론). */
    private fun padWidth(siblings: List<ChapterNode>): Int =
        maxOf(2, siblings.maxOfOrNull { it.position.toString().length } ?: 2)

    private fun List<ChapterNode>.sortedByPositionThenId(): List<ChapterNode> =
        sortedWith(compareBy({ it.position }, { it.id }))

    // ── 완성 entry 템플릿(design §6) ──

    private fun renderEntry(chapter: ChapterNode, bookTitle: String, titlePath: List<String>): String {
        val entry = chapter.entry!!
        // V2 CHECK(oneLine 존재 ⇒ completedAt 존재)의 DTO 측 방어(P1R6): 완성인데 완성시각이 없으면
        // 헤더 날짜를 조용히 빈칸으로 흘리지 않고 명시적으로 실패시킨다(스냅샷 불변식 위반 조기 노출).
        require(entry.completedAt != null) {
            "완성(oneLine != null) entry 인데 completedAt 이 null: chapterId=${chapter.id}"
        }
        val dateStr = entry.completedAt.atZoneSameInstant(seoul).toLocalDate().format(dateFmt)
        val pathStr = titlePath.joinToString(" / ")

        return buildString {
            appendLine("# $dateStr | 『$bookTitle』 — $pathStr")
            appendLine()
            appendLine("## 1. 뽑아내기")
            appendLine()
            appendLine("### 내용 정리 (사실)")
            appendLine(entry.summary ?: "")
            appendLine()
            appendLine("### 나의 반응 (조각)")
            for (f in chapter.fragments) {
                val loc = f.location?.let { " — $it" } ?: ""
                appendLine("- (${kindLabel(f.kind)}) ${f.memo}$loc")
            }
            appendLine()
            appendLine("## 2. 다듬고 줄이기")
            appendLine(entry.refined ?: "")
            appendLine()
            appendLine("## 3. 한 문장 압축")
            appendLine("> ${entry.oneLine}")
        }
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "THOUGHT" -> "생각"
        "FEELING" -> "감정"
        "SENSE" -> "감각"
        else -> kind
    }

    private fun isComplete(chapter: ChapterNode): Boolean = chapter.entry?.oneLine != null
}
