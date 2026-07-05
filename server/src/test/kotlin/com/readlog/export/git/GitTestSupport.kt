package com.readlog.export.git

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.concurrent.thread

/**
 * blind 테스트 공통 지원 (구현 코드 미열람 — 계약만 사용).
 *
 * 설계 원칙:
 *  - **셋업/검증용 git 은 GitCli 를 쓰지 않는다.** 테스트가 검증하려는 대상(GitCli/GitWorkspace)을
 *    셋업에도 쓰면 순환이 되어, 버그가 서로를 가려버린다. 그래서 [runRaw]/[git] 는 ProcessBuilder 로
 *    시스템 git 을 직접 구동한다(격리 env 는 아래 [runRaw] 참조). 이것은 "구현자 전제"가 아니라
 *    테스트 하네스 자체의 도구다.
 *  - 원격은 실제 `git init --bare` + `file://` URL(definition §2·§4 "file:// bare remote").
 *  - 모든 임시물은 @TempDir 하위 → JUnit 자동 정리(definition §3 C-15).
 *
 * 구현자 전제(이 파일이 가정하는 프로덕션 심볼)는 최종 리포트 "구현자 전제" 절에 전부 명시.
 */
abstract class GitTestSupport {

    @TempDir
    protected lateinit var tempRoot: Path

    /** 테스트 대상. 구현자 전제: GitCli(userName, userEmail, defaultTimeout) 생성자. */
    protected val cli: GitCli by lazy {
        GitCli(
            userName = USER_NAME,
            userEmail = USER_EMAIL,
            defaultTimeout = Duration.ofSeconds(30),
        )
    }

    companion object {
        const val USER_NAME = "Readlog Export"
        const val USER_EMAIL = "export@readlog.test"
    }

    // ---- 디렉토리 팩토리 ------------------------------------------------------

    protected fun newDir(name: String): Path =
        Files.createDirectories(tempRoot.resolve(name))

    /** bare 원격 생성. HEAD → refs/heads/main 고정(definition D-9). */
    protected fun initBare(name: String): Path {
        val dir = newDir(name)
        git(dir, "init", "--bare", "--initial-branch=main")
        return dir
    }

    /** 작업 repo 생성 + origin=file://bare 등록. */
    protected fun initWork(name: String, bare: Path): Path {
        val dir = newDir(name)
        git(dir, "init", "--initial-branch=main")
        git(dir, "remote", "add", "origin", bare.toUri().toString())
        return dir
    }

    /** bare 를 dest 로 clone(검증용 독립 작업본). */
    protected fun cloneOf(bare: Path, name: String): Path {
        val dest = tempRoot.resolve(name)
        git(tempRoot, "clone", bare.toUri().toString(), dest.toString())
        return dest
    }

    // ---- 파일/훅 조작 --------------------------------------------------------

    protected fun writeFile(dir: Path, relPath: String, content: String) {
        val f = dir.resolve(relPath)
        Files.createDirectories(f.parent)
        Files.write(f, content.toByteArray(Charsets.UTF_8))
    }

    /** `.git/hooks/<name>` 실행 가능 훅 설치(느린 명령·env 덤프 재현용). */
    protected fun installHook(work: Path, name: String, script: String) {
        val hooks = work.resolve(".git/hooks")
        Files.createDirectories(hooks)
        val hook = hooks.resolve(name)
        Files.write(hook, script.toByteArray(Charsets.UTF_8))
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    // ---- git 관측 헬퍼 -------------------------------------------------------

    protected fun subject(dir: Path, ref: String = "HEAD"): String =
        git(dir, "log", "-1", "--format=%s", ref).trim()

    protected fun body(dir: Path, ref: String = "HEAD"): String =
        git(dir, "log", "-1", "--format=%B", ref).trimEnd()

    protected fun authorName(dir: Path, ref: String = "HEAD"): String =
        git(dir, "log", "-1", "--format=%an", ref).trim()

    protected fun authorEmail(dir: Path, ref: String = "HEAD"): String =
        git(dir, "log", "-1", "--format=%ae", ref).trim()

    /** 작업 repo 로컬 OID. */
    protected fun localOid(work: Path, ref: String = "main"): String =
        git(work, "rev-parse", ref).trim()

    /** bare 원격의 refs/heads/main OID(bare 는 gitdir 자체라 rev-parse 가능). */
    protected fun remoteOid(bare: Path, ref: String = "main"): String =
        git(bare, "rev-parse", ref).trim()

    /** 로컬 HEAD 가 origin 원격 refs/heads/main 과 일치하나(원격 직접 조회). */
    protected fun remoteHasRef(bare: Path, ref: String = "main"): Boolean =
        runRaw(bare, listOf("rev-parse", "--verify", ref)).exit == 0

    // ---- raw git 실행(격리 env) ----------------------------------------------

    protected data class RawResult(val exit: Int, val stdout: String, val stderr: String)

    /** 실패 시 AssertionError. */
    protected fun git(dir: Path, vararg args: String): String {
        val r = runRaw(dir, args.toList())
        if (r.exit != 0) {
            throw AssertionError("[test-harness] git ${args.joinToString(" ")} exit=${r.exit}\n${r.stderr}")
        }
        return r.stdout
    }

    /**
     * 시스템 git 직접 구동. 테스트 하네스의 격리 env:
     *  GIT_CONFIG_GLOBAL/SYSTEM=/dev/null(사용자 전역 설정 차단), GIT_TERMINAL_PROMPT=0,
     *  user.name/email·init.defaultBranch=main·quotepath=false 명시(definition §3 C-15).
     *  stdout/stderr 는 별 스레드 동시 drain(파이프 교착 방지).
     */
    protected fun runRaw(dir: Path, args: List<String>): RawResult {
        val base = listOf(
            "git",
            "-c", "core.quotepath=false",
            "-c", "user.name=$USER_NAME",
            "-c", "user.email=$USER_EMAIL",
            "-c", "init.defaultBranch=main",
            "-c", "commit.gpgsign=false",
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
        var out = ""
        var err = ""
        val tOut = thread { out = p.inputStream.readBytes().toString(Charsets.UTF_8) }
        val tErr = thread { err = p.errorStream.readBytes().toString(Charsets.UTF_8) }
        p.waitFor()
        tOut.join()
        tErr.join()
        return RawResult(p.exitValue(), out, err)
    }
}
