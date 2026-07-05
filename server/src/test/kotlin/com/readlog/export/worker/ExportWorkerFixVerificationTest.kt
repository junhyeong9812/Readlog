package com.readlog.export.worker

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.nio.file.Files

/**
 * ★fix-verification★ (blind 아님) — phase-03 리뷰 반영(P3R1~R7)의 **실증 테스트**.
 *
 * blind 스위트(ExportWorker*Test)와 달리 이 파일은 수정 의도를 알고 그 관측 가능한 결과를 못박는다.
 * 각 케이스는 "수정 전이라면 실패, 수정 후 통과"가 되도록 구성한다:
 *  - ① 폴러 게이트(@ConditionalOnProperty): poller.enabled=false 컨텍스트에 ExportPoller 빈 부재·ExportWorker 빈 존재.
 *       (git.dir 없는 기본 컨텍스트의 빈 부재는 [ExportWorkerGateOffTest] 가 담당.)
 *  - ② P3R1 드레인 제거: 한 poll() = 한 책만 처리(PENDING 2책 중 1책).
 *  - ③ P3R1 즉시 소진 차단: 실패 잡이 한 poll() 에서 attempts 1 만 증가(드레인이면 5까지 소진).
 *  - ④ P3R4 스턱 회수: 10분 초과 RUNNING 만 회수(신선 RUNNING 은 임계값 아래라 미회수). recover 는 첫 poll 1회뿐(P3R2).
 *  - ⑤ P3R3 소속 검증: export_dir 힌트가 남의 책 폴더면 삭제 스킵(오염 방어).
 *  - ⑥ P3R5 subject 첫 줄: 다줄 commit_message 는 subject 로 첫 줄만 승격.
 *  - ⑦ 커밋 후 push 전 crash 재진입: 로컬 ahead 커밋만 존재(원격 미push)+PENDING → poll() → 보존 커밋 push → DONE.
 *
 * 공유 git repo 보호: 실패 주입으로 남긴 unpushed 커밋은 각 케이스 끝에서 원격에 흘려보내 다른 스위트를 오염시키지 않는다.
 */
class ExportWorkerFixVerificationTest : ExportWorkerTestBase() {

    @Autowired
    private lateinit var applicationContext: ApplicationContext

    private val moved by lazy { bareRepo.resolveSibling(bareRepo.fileName.toString() + ".moved") }

    /** bare 원격을 잠시 치워 push 를 실패시킨다 — 반드시 finally 로 복원(공유 repo). */
    private fun <T> withRemoteRemoved(block: () -> T): T {
        Files.move(bareRepo, moved)
        try {
            return block()
        } finally {
            if (Files.exists(moved)) Files.move(moved, bareRepo)
        }
    }

    /** export_job 은 INSERT 트리거가 없어(UPDATE 트리거만) updated_at 을 명시 삽입하면 과거로 심을 수 있다. */
    private fun seedRunningAged(bookId: Long, minutesAgo: Int): Long = jdbc.queryForObject(
        "INSERT INTO export_job(book_id, commit_message, status, attempts, updated_at) " +
            "VALUES (?, ?, 'RUNNING', 0, now() - make_interval(mins => ?)) RETURNING id",
        Long::class.java, bookId, "stuck-$minutesAgo", minutesAgo,
    )!!

    // ── ① 폴러 게이트(@ConditionalOnProperty) ────────────────────────────────────

    @Test
    fun `poller_enabled=false 컨텍스트는 ExportPoller 빈을 만들지 않고 ExportWorker 빈은 만든다`() {
        assertTrue(
            applicationContext.getBeanNamesForType(ExportWorker::class.java).isNotEmpty(),
            "git.dir 이 설정된 컨텍스트는 ExportWorker 빈을 만든다",
        )
        assertTrue(
            applicationContext.getBeanNamesForType(ExportPoller::class.java).isEmpty(),
            "poller.enabled=false 면 ExportPoller 빈은 만들지 않는다(스케줄러 off)",
        )
    }

    // ── ② P3R1: 한 poll = 한 책(드레인 제거) ─────────────────────────────────────

    @Test
    fun `한 poll 은 PENDING 2책 중 1책만 처리한다(드레인 제거)`() {
        val a = seedBook("가책"); insertChapter(a, position = 1, title = "장").let { seedCompleted(it, "가완성") }
        val ja = seedJob(a, "가완성")
        val b = seedBook("나책"); insertChapter(b, position = 1, title = "장").let { seedCompleted(it, "나완성") }
        val jb = seedJob(b, "나완성")

        ExportPoller(worker).poll()

        val statuses = listOf(jobStatus(ja), jobStatus(jb))
        assertEquals(1, statuses.count { it == "DONE" }, "한 poll 은 한 책만 DONE(드레인이면 둘 다): $statuses")
        assertEquals(1, statuses.count { it == "PENDING" }, "나머지 책은 다음 poll 로 미룸: $statuses")

        drainCycles()   // 남은 책 처리로 공유 repo 정리.
    }

    // ── ③ P3R1: 실패 잡의 즉시 소진 차단(한 poll = attempts 1) ─────────────────────

    @Test
    fun `실패 잡은 한 poll 에서 attempts 1 만 증가한다(드레인 즉시 소진 차단)`() {
        val book = seedBook("실패책")
        val ch = insertChapter(book, position = 1, title = "장"); seedCompleted(ch, "실패 완성")
        val job = seedJob(book, "실패 완성")

        withRemoteRemoved {
            ExportPoller(worker).poll()   // 렌더·커밋은 되지만 push 실패 → 한 사이클만 실패 처리
            assertEquals(1, jobAttempts(job), "한 poll = 한 사이클 → attempts 1 만(드레인이면 5까지 소진)")
            assertEquals("PENDING", jobStatus(job), "5 미만이면 PENDING 복귀")
        }
        // cleanup: 원격 복원 후 보존 커밋 push → DONE (leftover unpushed 커밋 제거).
        worker.runCycle()
        assertEquals("DONE", jobStatus(job))
    }

    // ── ④ P3R4: 스턱 RUNNING 회수(10분 임계) + P3R2 recover 1회성 ───────────────────

    @Test
    fun `poll 은 10분 초과 스턱 RUNNING 만 회수하고 신선한 RUNNING 은 건드리지 않는다`() {
        val poller = ExportPoller(worker)
        poller.poll()   // 첫 poll: recover 1회 소비(아직 잡 없음 — no-op). 이후 poll 은 recover 재실행 안 함(P3R2).

        val freshBook = seedBook("신선책")
        val fresh = seedRunningAged(freshBook, minutesAgo = 0)     // 방금 RUNNING(임계 아래)
        val stuckBook = seedBook("스턱책")
        val stuck = seedRunningAged(stuckBook, minutesAgo = 20)    // 20분 전 RUNNING(스턱)

        poller.poll()   // recover 재실행 없음 → sweepStuckRunning 만: stuck→PENDING, fresh 는 유지 → runCycle 이 stuck 처리

        assertEquals("RUNNING", jobStatus(fresh), "신선 RUNNING 은 임계 아래라 회수 대상 아님(+recover 재실행 안 함)")
        assertEquals("DONE", jobStatus(stuck), "스턱 RUNNING 은 PENDING 회수 후 이어진 사이클로 처리")
    }

    // ── ⑤ P3R3: export_dir 소속 위반 힌트 → 삭제 스킵 ─────────────────────────────

    @Test
    fun `export_dir 힌트가 남의 책 폴더면 삭제하지 않는다(소속 검증)`() {
        // 어느 책 소속도 아닌 무연고 폴더(-b999999)를 작업 repo 에 커밋·push — "존재하는 남의 폴더"를 만든다.
        // (book.export_dir 는 UNIQUE 라 두 책이 같은 힌트를 공유할 수 없어, 소속 없는 폴더로 위반을 구성한다.)
        val foreignDir = "무연고폴더-b999999"
        val fdir = workRepo.resolve(foreignDir)
        Files.createDirectories(fdir)
        Files.writeString(fdir.resolve("keep.md"), "남의 것")
        rawGit(workRepo, "add", "-A")
        rawGit(workRepo, "commit", "-m", "seed foreign folder")
        rawGit(workRepo, "push", "origin", "HEAD:refs/heads/main")

        // B 책의 export_dir 힌트를 무연고 폴더로 오염(소속 위반: -b999999 로 끝나 -b{b} 아님).
        val b = seedBook("비책", exportDir = foreignDir)
        insertChapter(b, position = 1, title = "장").let { seedCompleted(it, "비완성") }
        seedJob(b, "비완성")
        assertTrue(worker.runCycle())   // deleteOldFolder(foreignDir, b): b 소속 아님 → 삭제 스킵(warn)

        val clone = cloneRemote()
        assertTrue(
            Files.exists(clone.resolve(foreignDir).resolve("keep.md")),
            "소속 위반 힌트로 남의 폴더가 지워지면 안 된다",
        )
        assertNotNull(bookFolder(clone, b), "B 폴더는 정상 생성")
    }

    // ── ⑥ P3R5: 다줄 commit_message → subject 첫 줄만 ────────────────────────────

    @Test
    fun `다줄 commit_message 는 subject 로 첫 줄만 승격한다`() {
        val book = seedBook("다줄책")
        val ch = insertChapter(book, position = 1, title = "장"); seedCompleted(ch, "다줄 완성")
        // 빈 줄 없는 다줄 메시지 — 수정 전이면 subject 영역이 두 줄이 되어 git %s 가 공백 결합("제목줄 본문줄").
        seedJob(book, "제목줄\n본문줄내용")

        assertTrue(worker.runCycle())
        assertEquals("제목줄", remoteSubject(), "subject = max-id 메시지의 첫 줄만")
        assertTrue(remoteBody().contains("본문줄내용"), "본문은 원문을 온전히 보존")
    }

    // ── ⑦ 커밋 후 push 전 crash 재진입: 보존된 unpushed 커밋 push → DONE ──────────────

    @Test
    fun `로컬 ahead 커밋만 있고 잡이 PENDING 인 재진입에서 poll 이 보존 커밋을 push 하고 DONE 한다`() {
        val book = seedBook("재진입책")
        val ch = insertChapter(book, position = 1, title = "장"); seedCompleted(ch, "재진입 완성")
        val job = seedJob(book, "재진입 완성")
        val before = remoteCommitCount()

        // 커밋 후 push 전 crash 재현: push 실패로 로컬 ahead 커밋만 남고 잡은 PENDING.
        withRemoteRemoved { worker.runCycle() }
        assertEquals("PENDING", jobStatus(job), "push 실패 → PENDING(로컬 ahead 커밋만 존재)")
        assertEquals(1, jobAttempts(job))

        // 재진입 poll: normalize 가 ahead 커밋 보존 → 렌더 diff 0 이어도 unpushed push → isSynced → DONE.
        ExportPoller(worker).poll()
        assertEquals("DONE", jobStatus(job), "보존된 unpushed 커밋을 push 하고 DONE")
        assertTrue(remoteCommitCount() >= before + 1, "보존 커밋이 원격에 도달")
        assertNotNull(bookFolder(cloneRemote(), book), "원격에 책 폴더 반영")
    }
}

/**
 * ★fix-verification★ ① 나머지: **git.dir 없는 기본 컨텍스트**(reading/sync 스위트와 공유)에서
 * ExportWorker·ExportPoller 빈이 모두 부재함을 실증한다 — @ConditionalOnProperty(git.dir) 게이트가
 * 기존 컨텍스트를 보호(회귀 0)함을 못박는다. ExportJobDao·ExportAdminController 는 DB-only 라 게이트 밖(항상 존재).
 */
class ExportWorkerGateOffTest : PostgresTestBase() {

    @Autowired
    private lateinit var applicationContext: ApplicationContext

    @Test
    fun `git_dir 없는 컨텍스트는 워커·폴러 빈을 만들지 않는다(기존 컨텍스트 보호)`() {
        assertTrue(
            applicationContext.getBeanNamesForType(ExportWorker::class.java).isEmpty(),
            "git.dir 미설정 → ExportWorker 빈 부재(reading/sync 컨텍스트 회귀 0)",
        )
        assertTrue(
            applicationContext.getBeanNamesForType(ExportPoller::class.java).isEmpty(),
            "git.dir 미설정 → ExportPoller 빈 부재",
        )
    }
}
