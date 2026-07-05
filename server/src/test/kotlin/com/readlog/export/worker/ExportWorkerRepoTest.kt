package com.readlog.export.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * ★blind★ 기동 스윕 · rename 멱등 · crash 잔재 소거(normalize 오염 격리).
 *
 * 계약:
 *  - 기동 스윕(D-7): RUNNING 잔존(=crash) → 전부 PENDING(단일 인스턴스: 기동 시 RUNNING 은 잔재뿐).
 *  - rename 멱등(설계메모 원자교체): old export_dir 폴더 삭제 → 새 폴더 생성 → export_dir 갱신.
 *      · export_dir 가 null(첫 export)·불일치(crash 흉내)여도 전체 재생성으로 정합.
 *  - crash 잔재 소거(D-2): 사이클 첫 단계 normalize 가 이전 실패 잔재(미커밋 쓰레기·폴더)를 소거 →
 *      다음 책 커밋에 오염 0(커밋 파일 목록이 그 책 폴더에 국한).
 */
class ExportWorkerRepoTest : ExportWorkerTestBase() {

    @Test
    fun `기동 스윕은 RUNNING 잔존을 전부 PENDING 으로 되돌린다`() {
        val book = seedBook("스윕책")
        val r1 = seedJob(book, "[스윕책] 시작", status = "RUNNING")
        val r2 = seedJob(book, "[스윕책] 목차 갱신", status = "RUNNING")
        val donePrev = seedJob(book, "완료된 것", status = "DONE")

        worker.recoverStaleRunning()

        assertEquals("PENDING", jobStatus(r1), "RUNNING 잔재 → PENDING")
        assertEquals("PENDING", jobStatus(r2), "RUNNING 잔재 → PENDING")
        assertEquals("DONE", jobStatus(donePrev), "DONE 은 스윕 대상 아님")
    }

    @Test
    fun `제목 변경으로 slug 가 바뀌면 old export_dir 폴더를 지우고 새 폴더를 만들며 export_dir 를 갱신한다`() {
        // 1) 최초 export → export_dir 확립.
        val book = seedBook("원제목")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "원제목 완성")
        seedJob(book, "[원제목] 시작")
        assertTrue(worker.runCycle())
        val oldDir = bookExportDir(book)
        assertNotNull(oldDir, "최초 export 후 export_dir 확립")
        assertTrue(cloneRemote().let { Files.exists(it.resolve(oldDir!!)) }, "원격에 old 폴더 존재")

        // 2) 제목 변경(slug 변화) 후 다시 export.
        jdbc.update("UPDATE book SET title = ? WHERE id = ?", "새제목완전다름", book)
        seedJob(book, "[새제목완전다름] 갱신")
        assertTrue(worker.runCycle())

        val newDir = bookExportDir(book)
        assertNotNull(newDir)
        assertNotEqualsPath(oldDir!!, newDir!!)
        val clone = cloneRemote()
        assertFalse(Files.exists(clone.resolve(oldDir)), "old export_dir 폴더는 원격에서 삭제되어야 한다")
        assertTrue(Files.exists(clone.resolve(newDir)), "새 폴더가 생성되어야 한다")
    }

    @Test
    fun `export_dir 가 null 이거나 불일치여도 전체 재생성으로 정합하다(멱등)`() {
        // export_dir 를 실재하지 않는 폴더로 오염(crash 흉내) — 삭제 힌트가 빗나가도 재생성은 정합해야 한다.
        val book = seedBook("멱등폴더책", exportDir = "존재하지-않는-폴더-b999999")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "멱등 폴더 완성")
        seedJob(book, "[멱등폴더책] 시작")

        assertTrue(worker.runCycle(), "빗나간 export_dir 힌트로도 예외 없이 처리")
        val dir = bookExportDir(book)
        assertNotNull(dir)
        val clone = cloneRemote()
        assertNotNull(bookFolder(clone, book), "-b{id} 폴더가 재생성")
        assertTrue(Files.exists(clone.resolve(dir!!).resolve("00-목차.md")), "재생성 폴더에 00-목차.md")
    }

    @Test
    fun `사이클 첫 단계 normalize 가 이전 crash 잔재를 소거해 다음 책 커밋을 오염시키지 않는다`() {
        val book = seedBook("청결책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "청결 완성")
        val job = seedJob(book, "청결 완성")

        // crash 로 남은 미커밋 쓰레기 + 이전 실패 책 폴더 잔재를 work repo 에 심는다.
        Files.write(workRepo.resolve("garbage.tmp"), "junk".toByteArray())
        val stale = workRepo.resolve("실패한책-b111111")
        Files.createDirectories(stale)
        Files.write(stale.resolve("partial.md"), "찌꺼기".toByteArray())

        assertTrue(worker.runCycle())
        assertEquals("DONE", jobStatus(job))

        // normalize(clean -fd)가 잔재를 소거 — 워킹트리에 남지 않는다.
        assertFalse(Files.exists(workRepo.resolve("garbage.tmp")), "미커밋 쓰레기 소거")
        assertFalse(Files.exists(stale), "이전 실패 책 폴더 잔재 소거")

        // 이 책 커밋의 변경 파일은 그 책 폴더에 국한(오염 0).
        val clone = cloneRemote()
        val changed = headChangedFiles(clone)
        assertTrue(changed.isNotEmpty(), "커밋에 변경 파일이 있어야 함")
        assertTrue(
            changed.all { it.contains("-b$book/") },
            "HEAD 커밋 파일은 -b$book 책 폴더에만 국한되어야 한다(잔재 오염 0): $changed",
        )
    }

    private fun assertNotEqualsPath(a: String, b: String) =
        assertTrue(a != b, "old('$a') 와 new('$b') 폴더명이 달라야 한다(slug 변화)")
}
