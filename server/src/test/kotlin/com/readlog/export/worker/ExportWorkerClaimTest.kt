package com.readlog.export.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.concurrent.thread

/**
 * ★blind★ 클레임(묶음)·다음 사이클·전이 CAS.
 *
 * 계약(definition §2 폴러 행 C-9/C-10/C-11 + spec §2 ExportJobDao·ExportWorker):
 *  - 한 사이클 = 한 책. 같은 book_id 의 PENDING 전부(job id asc)를 한 묶음으로 RUNNING→처리→DONE.
 *  - 커밋 1개(묶음 = 단일 커밋), 다른 책은 이 사이클에서 손대지 않음(다음 사이클).
 *  - 병합 메시지(C-10): job id asc 전 메시지 연결 + 최신(job id 최대) 메시지를 첫 줄로 승격.
 *  - 전이 CAS(D-10): 성공 확정 후 DONE 은 `WHERE id IN(..) AND status='RUNNING'` — 처리 중 외부가 FAILED 로
 *    바꾼 잡은 덮어쓰지 않는다(rowcount 검증 동작).
 */
class ExportWorkerClaimTest : ExportWorkerTestBase() {

    @Test
    fun `같은 책 PENDING 3개는 한 사이클에 한 묶음으로 DONE 되고 커밋은 1개다`() {
        val book = seedBook("묶음책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "묶음 완성 한 줄")

        // 같은 책 3 + 다른 책 1 (id asc 로 메시지 예측 가능하게 시드).
        val j1 = seedJob(book, "[묶음책] 시작")
        val j2 = seedJob(book, "[묶음책] 목차 갱신")
        val j3 = seedJob(book, "묶음 완성 한 줄")           // 최신(최대 id) = 완성 one_line
        val other = seedBook("다른책")
        val otherJob = seedJob(other, "[다른책] 시작")

        val before = remoteCommitCount()
        assertTrue(worker.runCycle(), "PENDING 이 있으니 한 책을 처리한다")

        // 같은 책 3개만 DONE.
        listOf(j1, j2, j3).forEach { assertEquals("DONE", jobStatus(it), "묶음 잡 $it 은 DONE") }
        // 다른 책은 이 사이클에서 손대지 않음(다음 사이클).
        assertEquals("PENDING", jobStatus(otherJob), "다른 책 잡은 다음 사이클로 미룸")
        // 커밋 1개(묶음 = 단일 커밋).
        assertEquals(before + 1, remoteCommitCount(), "묶음 처리는 원격에 커밋 1개만 추가")

        // 병합 메시지: 첫 줄 = 최신(j3) 메시지, 본문에 세 메시지 모두 포함.
        assertEquals("묶음 완성 한 줄", remoteSubject(), "첫 줄 = 최신 완성 one_line 승격")
        val body = remoteBody()
        listOf("[묶음책] 시작", "[묶음책] 목차 갱신", "묶음 완성 한 줄").forEach {
            assertTrue(body.contains(it), "병합 본문에 '$it' 포함되어야 함:\n$body")
        }
    }

    @Test
    fun `다른 책은 다음 사이클에서 처리된다`() {
        val bookA = seedBook("A책"); insertChapter(bookA, position = 1, title = "a"); val ja = seedJob(bookA, "[A책] 시작")
        val bookB = seedBook("B책"); insertChapter(bookB, position = 1, title = "b"); val jb = seedJob(bookB, "[B책] 시작")

        assertTrue(worker.runCycle())
        assertTrue(worker.runCycle())
        assertEquals("DONE", jobStatus(ja))
        assertEquals("DONE", jobStatus(jb), "두 번째 사이클에서 다른 책 처리")
    }

    @Test
    fun `처리 중 외부가 잡을 FAILED 로 바꾸면 전이가 덮어쓰지 않는다(CAS)`() {
        val book = seedBook("CAS책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "CAS 완성")
        val jKeep = seedJob(book, "[CAS책] 시작")   // 정상 DONE 될 잡
        val jFlip = seedJob(book, "CAS 완성")        // 처리 중 외부가 FAILED 로 뒤집을 잡

        // pre-push 훅으로 push 지점에 창을 만든다 → 그 사이 jFlip 을 FAILED 로 뒤집는다.
        val hooks = workRepo.resolve(".git/hooks")
        java.nio.file.Files.createDirectories(hooks)
        val hook = hooks.resolve("pre-push")
        java.nio.file.Files.write(hook, "#!/bin/sh\nsleep 1\nexit 0\n".toByteArray())
        java.nio.file.Files.setPosixFilePermissions(
            hook, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"),
        )
        try {
            val t = thread { worker.runCycle() }
            // 클레임(짧은 커밋 tx)이 RUNNING 을 확정할 때까지 대기 → 외부 개입.
            waitForStatus(jFlip, "RUNNING")
            jdbc.update("UPDATE export_job SET status = 'FAILED' WHERE id = ?", jFlip)
            t.join(15_000)

            assertEquals("DONE", jobStatus(jKeep), "RUNNING 이던 잡은 정상 DONE")
            assertEquals("FAILED", jobStatus(jFlip), "외부가 FAILED 로 바꾼 잡은 전이가 덮어쓰지 않음(CAS)")
        } finally {
            java.nio.file.Files.deleteIfExists(hook)
        }
        assertNotEquals("DONE", jobStatus(jFlip))
    }
}
