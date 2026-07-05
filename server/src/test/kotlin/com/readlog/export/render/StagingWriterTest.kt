package com.readlog.export.render

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * ★blind (spec StagingWriter 행 + D-1)★
 *
 * 구현자 전제:
 *   class StagingWriter { fun write(tree: RenderedTree, targetDir: Path) }
 *   - targetDir 아래에 tree.entries 의 각 상대경로대로 파일을 기록한다(필요 디렉토리 생성).
 *   - 내용은 UTF-8, tree 의 값 문자열과 정확히 일치한다.
 *   - staging 기록만 담당(원자 교체는 phase-03 폴러 소유, D-1).
 */
class StagingWriterTest {

    private val writer = StagingWriter()

    @Test
    fun `맵의 상대경로대로 파일을 기록하고 내용이 일치한다`(@TempDir dir: Path) {
        val tree = RenderedTree()
        tree.add("책-b1/00-목차.md", "목차 내용")
        tree.add("책-b1/01-장.md", "# 장\n본문")

        writer.write(tree, dir)

        val toc = dir.resolve("책-b1/00-목차.md")
        val chapter = dir.resolve("책-b1/01-장.md")
        assertTrue(Files.exists(toc), "00-목차.md 가 기록되어야 한다")
        assertTrue(Files.exists(chapter))
        assertEquals("목차 내용", Files.readString(toc))
        assertEquals("# 장\n본문", Files.readString(chapter))
    }

    @Test
    fun `중첩 디렉토리를 생성하며 기록한다`(@TempDir dir: Path) {
        val tree = RenderedTree()
        tree.add("책-b2/02-부모/00-정리.md", "정리")
        tree.add("책-b2/02-부모/01-자식.md", "자식본문")

        writer.write(tree, dir)

        assertTrue(Files.isDirectory(dir.resolve("책-b2/02-부모")), "중첩 디렉토리 생성")
        assertEquals("정리", Files.readString(dir.resolve("책-b2/02-부모/00-정리.md")))
        assertEquals("자식본문", Files.readString(dir.resolve("책-b2/02-부모/01-자식.md")))
    }

    @Test
    fun `한글 경로와 내용을 UTF-8 로 정확히 보존한다`(@TempDir dir: Path) {
        val tree = RenderedTree()
        tree.add("데미안-b5/01-1장.md", "『데미안』 한 문장 압축 → 결정론")

        writer.write(tree, dir)

        val f = dir.resolve("데미안-b5/01-1장.md")
        assertTrue(Files.exists(f))
        assertEquals("『데미안』 한 문장 압축 → 결정론", Files.readString(f))
    }
}
