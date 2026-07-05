package com.readlog.export.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * ★blind★ 실패·재시도·백오프·성공 확정(definition §2 폴러 실패 전이 C-9 + spec 설계메모 실패 전이/성공 확정).
 *
 *  - push 실패 주입(bare rename) → 묶음 PENDING 복귀 + attempts++. 복원 후 재사이클 → DONE(같은 잡 재사용).
 *  - attempts 4 에서 실패 → 5 도달 시 FAILED + last_error(예외 클래스+1줄 truncate, 개인 글 미포함).
 *  - 성공 확정 단일 지점 = isSyncedWithRemote()==true:
 *      · diff 0(이미 push 됨 재시도) → 커밋/push 없어도 DONE.
 *      · 로컬 ahead 인데 push 실패(원격 미일치) → DONE 금지.
 *
 * bare 를 물리적으로 치워 push 를 실패시키므로 **반드시 finally 로 복원**(공유 repo 보호).
 */
class ExportWorkerRetryTest : ExportWorkerTestBase() {

    private val moved by lazy { bareRepo.resolveSibling(bareRepo.fileName.toString() + ".moved") }

    private fun <T> withRemoteRemoved(block: () -> T): T {
        Files.move(bareRepo, moved)
        try {
            return block()
        } finally {
            if (Files.exists(moved)) Files.move(moved, bareRepo)
        }
    }

    @Test
    fun `push 실패는 묶음을 PENDING 으로 되돌리고 attempts 를 올린다 그리고 복원 후 재사이클로 DONE 된다`() {
        val book = seedBook("재시도책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "재시도 완성")
        val job = seedJob(book, "재시도 완성")

        withRemoteRemoved {
            worker.runCycle()   // 렌더·커밋은 되지만 push 실패
            assertEquals("PENDING", jobStatus(job), "push 실패 시 묶음은 PENDING 복귀")
            assertEquals(1, jobAttempts(job), "실패마다 attempts++")
        }
        // 원격 복원 후 재사이클: 같은 잡을 재클레임 → 보존된 커밋 push → DONE.
        assertTrue(worker.runCycle())
        assertEquals("DONE", jobStatus(job), "복원 후 재사이클에서 같은 잡이 DONE(잡 재사용)")

        // 원격에 실제 반영 확인.
        val clone = cloneRemote()
        assertNotEquals(null, bookFolder(clone, book), "재시도 push 로 책 폴더가 원격에 반영")
    }

    @Test
    fun `attempts 가 4 인 잡이 실패하면 5 에 도달하며 FAILED 로 태우고 last_error 에 개인 글을 담지 않는다`() {
        val secret = "은밀한개인글MARKER"
        val book = seedBook("소진책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = secret)              // 완성 one_line = 개인 글
        val job = seedJob(book, secret, attempts = 4)    // 다음 실패가 5회째

        withRemoteRemoved {
            worker.runCycle()
        }
        assertEquals(5, jobAttempts(job), "4 → 5 도달")
        assertEquals("FAILED", jobStatus(job), "attempts 5 도달 시 FAILED")

        val err = jobLastError(job)
        assertTrue(err != null && err.isNotBlank(), "FAILED 는 last_error 를 남긴다")
        assertFalse(err!!.contains(secret), "last_error 에 개인 글(one_line)이 새면 안 된다: $err")
        assertTrue(err.lines().size <= 2, "last_error 는 클래스+1줄 수준으로 truncate: $err")
    }

    @Test
    fun `이미 push 되어 diff 0 인 재시도는 커밋 없이 DONE 이다(성공 확정=원격 일치)`() {
        val book = seedBook("멱등책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "멱등 완성")
        val first = seedJob(book, "멱등 완성")

        assertTrue(worker.runCycle())
        assertEquals("DONE", jobStatus(first))
        val afterFirst = remoteCommitCount()

        // 같은 책·같은 내용으로 새 PENDING(=이미 반영된 상태 재시도) → diff 0.
        val again = seedJob(book, "멱등 완성 재시도")
        assertTrue(worker.runCycle())
        assertEquals("DONE", jobStatus(again), "diff 0 이어도 원격 일치면 DONE")
        assertEquals(afterFirst, remoteCommitCount(), "no-op 재시도는 새 커밋을 만들지 않는다")
    }

    @Test
    fun `로컬이 ahead 인데 push 실패로 원격과 불일치면 DONE 되지 않는다`() {
        val book = seedBook("불일치책")
        val ch = insertChapter(book, position = 1, title = "장")
        seedCompleted(ch, oneLine = "불일치 완성")
        val job = seedJob(book, "불일치 완성")

        withRemoteRemoved {
            worker.runCycle()   // 커밋(로컬 ahead) 되지만 push 실패 → 원격 미일치
            assertNotEquals("DONE", jobStatus(job), "원격과 일치하지 않으면 성공 확정 불가 → DONE 금지")
        }
    }
}
