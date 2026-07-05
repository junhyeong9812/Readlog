package com.readlog.export.worker

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.concurrent.thread

/**
 * ★blind★ 폴러(ExportWorker)·admin·E2E 공용 베이스 (phase-03).
 *
 * 계약 원천: phase-03/spec.md §2(ExportJobDao·ExportWorker·ExportAdminController 행) + definition §2 폴러·admin 행.
 * **구현 코드(export/worker 패키지)는 미열람** — 이 파일이 가정하는 프로덕션 심볼은 최종 리포트 "구현자 전제"에 전부 명시.
 *
 * 아키텍처 결정(왜 이렇게 짜는가):
 *  - **비-@Transactional(실 커밋 경계).** 워커는 자기 트랜잭션(짧은 클레임 tx → 렌더/git(tx 밖) → 짧은 전이 tx)과
 *    BookSnapshotDao 의 독립 REPEATABLE_READ tx 로 **별 커넥션**에서 조회한다. 테스트를 롤백 tx 로 감싸면
 *    워커가 fixture 를 못 본다. 따라서 SyncTestBase 처럼 실 커밋 + 데이터 격리(book_id 단위)로 간다.
 *  - **git 은 file:// bare remote.** 셋업/검증용 git 은 GitTestSupport 와 동일한 격리 env 로 시스템 git 을 직접
 *    구동한다(검증 대상 GitWorkspace 를 셋업에 쓰면 순환). GitTestSupport 는 @TempDir·비-Spring 계약이라 상속이
 *    불가 — 그 격리 runRaw 패턴을 companion 에 이식(수정 아님, 재사용).
 *  - **컨텍스트당 단일 공유 repo.** @DynamicPropertySource 가 컨텍스트 기동 전에 임시 bare+work(origin 등록)를
 *    만들고 poller.enabled=false 로 스케줄러를 끈다. 워커 dir/remote 프로퍼티가 고정이라 컨텍스트가 캐시된다.
 *    테스트 간 격리는 book_id, 검증은 bare 를 독립 clone 해 해당 책 폴더만 확인 → 공유 repo 로도 안전.
 */
@AutoConfigureMockMvc
abstract class ExportWorkerTestBase : PostgresTestBase() {

    @Autowired
    protected lateinit var worker: ExportWorker

    @Autowired
    protected lateinit var mockMvc: MockMvc

    @Autowired
    protected lateinit var objectMapper: ObjectMapper

    companion object {
        /** 컨텍스트 1회 셋업(첫 @DynamicPropertySource 호출 시). */
        private var initialized = false
        lateinit var bareRepo: Path
        lateinit var workRepo: Path

        @JvmStatic
        @DynamicPropertySource
        fun exportProps(registry: DynamicPropertyRegistry) {
            ensureRepo()
            // 구현자 전제 1: 폴러 게이트 프로퍼티(테스트에서 스케줄러 off — 워커는 수동 호출).
            registry.add("readlog.export.poller.enabled") { "false" }
            // 구현자 전제 2: 워커 작업 repo 경로·remote(이미 init 된 work repo → clone 스킵).
            registry.add("readlog.export.git.dir") { workRepo.toString() }
            registry.add("readlog.export.git.remote") { bareRepo.toUri().toString() }
        }

        @Synchronized
        private fun ensureRepo() {
            if (initialized) return
            val root = Files.createTempDirectory("readlog-worker-it")
            root.toFile().deleteOnExit()
            bareRepo = root.resolve("remote.git")
            workRepo = root.resolve("work")
            Files.createDirectories(bareRepo)
            Files.createDirectories(workRepo)
            rawGit(bareRepo, "init", "--bare", "--initial-branch=main")
            rawGit(workRepo, "init", "--initial-branch=main")
            rawGit(workRepo, "remote", "add", "origin", bareRepo.toUri().toString())
            // main 을 born 상태로 확립(워커 normalize 의 reset --hard HEAD 가 unborn 에서 실패하지 않도록).
            Files.write(workRepo.resolve(".seed"), byteArrayOf())
            rawGit(workRepo, "add", "-A")
            rawGit(workRepo, "commit", "-m", "seed")
            rawGit(workRepo, "push", "origin", "HEAD:refs/heads/main")
            initialized = true
        }

        // ── 격리 env 시스템 git (GitTestSupport.runRaw 패턴 이식) ──────────────────
        data class Raw(val exit: Int, val stdout: String, val stderr: String)

        fun runRaw(dir: Path, args: List<String>): Raw {
            val base = listOf(
                "git", "-c", "core.quotepath=false",
                "-c", "user.name=Readlog IT", "-c", "user.email=it@readlog.test",
                "-c", "init.defaultBranch=main", "-c", "commit.gpgsign=false",
                "-c", "protocol.file.allow=always",
            )
            val pb = ProcessBuilder(base + args).directory(dir.toFile())
            val env = pb.environment()
            env.clear()
            env["PATH"] = System.getenv("PATH") ?: "/usr/bin:/bin"
            env["HOME"] = dir.toString()
            env["GIT_CONFIG_GLOBAL"] = "/dev/null"
            env["GIT_CONFIG_SYSTEM"] = "/dev/null"
            env["GIT_TERMINAL_PROMPT"] = "0"
            val p = pb.start()
            p.outputStream.close()
            var out = ""; var err = ""
            val tOut = thread { out = p.inputStream.readBytes().toString(Charsets.UTF_8) }
            val tErr = thread { err = p.errorStream.readBytes().toString(Charsets.UTF_8) }
            p.waitFor(); tOut.join(); tErr.join()
            return Raw(p.exitValue(), out, err)
        }

        fun rawGit(dir: Path, vararg args: String): String {
            val r = runRaw(dir, args.toList())
            if (r.exit != 0) throw AssertionError("[it-harness] git ${args.joinToString(" ")} exit=${r.exit}\n${r.stderr}")
            return r.stdout
        }
    }

    /**
     * 잡 처리 격리(핵심): runCycle 은 **전역에서 가장 오래된 PENDING 책**을 클레임한다. 앞선 테스트가
     * 남긴 PENDING(예: 스윕/divergence 테스트)이 있으면 단일 사이클이 엉뚱한 책을 처리해 단정이 깨진다.
     * 워커-테스트 컨텍스트는 자기 프로퍼티 소스라 **별 컨테이너**(sync/reading 과 DB 분리) — job 테이블을
     * 매 테스트 앞에서 비워도 다른 스위트에 영향 없다. (공유 git repo 는 누적돼도 검증이 clone·per-book 이라 무해.)
     */
    @BeforeEach
    fun clearExportJobs() {
        jdbc.update("DELETE FROM export_job")
    }

    // ── DB 시드(sync 우회 직접 INSERT — 모두 autocommit 로 커밋됨) ──────────────────

    protected fun seedBook(title: String, exportDir: String? = null): Long =
        insertBook(title = title, exportDir = exportDir)

    /** 완성 entry 시드(V2 chk_entry_completed 충족 — one_line + completed_at). */
    protected fun seedCompleted(chapterId: Long, oneLine: String, at: OffsetDateTime = OffsetDateTime.now()): Long =
        jdbc.queryForObject(
            "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
                "VALUES (?, ?, ?, ?, now()) RETURNING id",
            Long::class.java, UUID.randomUUID(), chapterId, oneLine, at,
        )!!

    /** export_job 을 원하는 상태·attempts 로 직접 시드(트리거 우회). RETURNING id. */
    protected fun seedJob(
        bookId: Long,
        message: String,
        status: String = "PENDING",
        attempts: Int = 0,
    ): Long = jdbc.queryForObject(
        "INSERT INTO export_job(book_id, commit_message, status, attempts) VALUES (?, ?, ?, ?) RETURNING id",
        Long::class.java, bookId, message, status, attempts,
    )!!

    // ── export_job / book 관측 ────────────────────────────────────────────────

    protected fun jobStatus(id: Long): String =
        jdbc.queryForObject("SELECT status FROM export_job WHERE id = ?", String::class.java, id)!!

    protected fun jobAttempts(id: Long): Int =
        jdbc.queryForObject("SELECT attempts FROM export_job WHERE id = ?", Int::class.java, id)!!

    protected fun jobLastError(id: Long): String? =
        jdbc.queryForList("SELECT last_error AS v FROM export_job WHERE id = ?", id).firstOrNull()?.get("v") as String?

    protected fun bookExportDir(bookId: Long): String? =
        jdbc.queryForList("SELECT export_dir AS v FROM book WHERE id = ?", bookId).firstOrNull()?.get("v") as String?

    /** 지정 잡이 status 에 도달할 때까지 폴링(autocommit 조회로 워커의 커밋된 클레임/전이를 관측). */
    protected fun waitForStatus(id: Long, status: String, timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (jobStatus(id) == status) return
            Thread.sleep(20)
        }
        throw AssertionError("job $id 가 ${timeoutMs}ms 안에 $status 에 도달하지 못함(현재=${jobStatus(id)})")
    }

    // ── git 검증 헬퍼(공유 repo → 항상 독립 clone 으로 원격 사실 확인) ─────────────

    /** bare 원격 main 커밋 수(초기 seed 포함). */
    protected fun remoteCommitCount(): Int =
        rawGit(bareRepo, "rev-list", "--count", "main").trim().toInt()

    protected fun remoteSubject(): String =
        rawGit(bareRepo, "log", "-1", "--format=%s", "main").trim()

    protected fun remoteBody(): String =
        rawGit(bareRepo, "log", "-1", "--format=%B", "main").trimEnd()

    /** bare 를 새 경로로 clone 해 검증용 작업본을 만든다. */
    protected fun cloneRemote(): Path {
        val dest = Files.createTempDirectory("readlog-verify")
        dest.toFile().deleteOnExit()
        rawGit(dest.parent, "clone", bareRepo.toUri().toString(), dest.toString())
        return dest
    }

    /** clone 안에서 `-b{bookId}` 로 끝나는 책 폴더를 찾는다(slug 계산 의존 회피). */
    protected fun bookFolder(clone: Path, bookId: Long): Path? {
        val rx = Regex(".*-b$bookId$")
        Files.newDirectoryStream(clone).use { s ->
            return s.firstOrNull { Files.isDirectory(it) && rx.matches(it.fileName.toString()) }
        }
    }

    /** HEAD 커밋이 건드린 파일 경로 목록(오염 검증용). */
    protected fun headChangedFiles(repo: Path): List<String> =
        rawGit(repo, "show", "--name-only", "--format=", "HEAD").trim().lines().filter { it.isNotBlank() }

    /** 남은 PENDING 이 없을 때까지 사이클을 돌린다(다중 책 드레인, 상한 방어). */
    protected fun drainCycles(max: Int = 20): Int {
        var n = 0
        while (n < max && worker.runCycle()) n++
        return n
    }
}
