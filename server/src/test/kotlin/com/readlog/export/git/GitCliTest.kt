package com.readlog.export.git

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.text.Normalizer
import java.time.Duration

/**
 * GitCli(ProcessBuilder 래퍼) 원시 계약:
 *  타임아웃 시 프로세스 강제 종료+실패 / 대량 stdout 교착 없음 / env·config 격리 / quotepath=false.
 *
 * 구현자 전제:
 *  - `fun GitCli.run(workingDir: Path, args: List<String>, timeout: Duration = defaultTimeout): GitResult`
 *  - `data class GitResult(val exitCode: Int, val stdout: String, val stderr: String)`
 *  - run 은 프로세스 종료 코드와 무관하게 GitResult 반환(비정상 exit 에 예외 던지지 않음).
 *    단 **타임아웃**은 GitCommandException(재시도 가능) 을 던진다.
 */
class GitCliTest : GitTestSupport() {

    private fun repoWithInitialCommit(name: String): Path {
        val bare = initBare("$name-bare")
        val work = initWork("$name-work", bare)
        writeFile(work, "seed.txt", "seed\n")
        git(work, "add", "-A")
        git(work, "commit", "-m", "seed")
        return work
    }

    // ── 타임아웃: 느린 git 명령(느린 pre-commit 훅으로 재현) → 종료+실패 ─────────────
    @Test
    fun `타임아웃이 걸리면 프로세스를 강제 종료하고 실패(예외)한다`() {
        val work = repoWithInitialCommit("timeout")
        // git commit 이 pre-commit 훅에서 sleep 5s 대기하도록 만든다(느린 git 명령 재현).
        installHook(work, "pre-commit", "#!/bin/sh\nsleep 5\nexit 0\n")

        val start = System.nanoTime()
        assertThrows(GitCommandException::class.java) {
            cli.run(work, listOf("commit", "--allow-empty", "-m", "slow"), timeout = Duration.ofMillis(700))
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        // 700ms 타임아웃에 프로세스를 죽였다면 sleep(5s) 을 끝까지 기다리지 않는다.
        // (leak 된 sleep 자식은 orphan 이 될 수 있으나, git 프로세스 종료 즉시 run 은 반환해야 한다.)
        assertTrue(elapsedMs < 3_000, "타임아웃 시 프로세스를 죽여야 한다(경과 ${elapsedMs}ms — sleep 5s 를 기다리면 안 됨)")
    }

    // ── 대량 stdout: 파이프 버퍼 초과 출력에도 교착 없이 완주 ───────────────────────
    @Test
    fun `stdout 이 OS 파이프 버퍼를 초과해도 교착 없이 완주한다`() {
        val work = repoWithInitialCommit("bigout")
        // ~1MB 추적 파일(OS 파이프 버퍼 64KB 를 크게 초과) → git show 로 통째로 stdout 방출.
        val big = buildString { repeat(20_000) { append("line-").append(it).append("-0123456789abcdef\n") } }
        writeFile(work, "big.txt", big)
        git(work, "add", "-A")
        git(work, "commit", "-m", "big")

        // drain 이 없으면 git 이 파이프 가득참에서 블록 → run 이 자체 타임아웃까지 hang 하다 예외.
        // 정상 구현이면 완주하며 exit 0 을 준다. (타임아웃을 넉넉히)
        val result = cli.run(work, listOf("show", "HEAD:big.txt"), timeout = Duration.ofSeconds(20))
        assertEquals(0, result.exitCode, "대량 출력 명령은 정상 종료해야 한다(교착 아님)")
        assertTrue(result.stdout.isNotEmpty(), "stdout 이 캡처돼야 한다(64KB 상한 절단은 허용, 비어있으면 안 됨)")
    }

    // ── env 화이트리스트: git 자식 프로세스 환경이 격리돼 있다 ──────────────────────
    @Test
    fun `git 자식 프로세스 환경이 화이트리스트로 격리된다(외부 GIT_DIR·설정 무시)`() {
        val bare = initBare("env-bare")
        val work = initWork("env-work", bare)
        // post-commit 훅이 자신이 받은 환경(= GitCli 가 구성한 env)을 파일로 덤프한다.
        // post-commit 은 exit code 가 무시되므로 커밋을 방해하지 않는다.
        val dump = tempRoot.resolve("envdump.txt").toAbsolutePath()
        installHook(work, "post-commit", "#!/bin/sh\nenv > \"$dump\"\nexit 0\n")

        writeFile(work, "a.txt", "x\n")
        // GitWorkspace 경로로 커밋(같은 GitCli env 사용) → post-commit 발화.
        GitWorkspace(work, cli).addAllCommit("env dump")

        val lines = java.nio.file.Files.readAllLines(dump)
        val envMap = lines.mapNotNull { l ->
            val i = l.indexOf('='); if (i <= 0) null else l.substring(0, i) to l.substring(i + 1)
        }.toMap()

        // (1) 격리 변수 주입 확인.
        assertEquals("/dev/null", envMap["GIT_CONFIG_GLOBAL"], "전역 config 무력화")
        assertEquals("/dev/null", envMap["GIT_CONFIG_SYSTEM"], "시스템 config 무력화")
        assertEquals("0", envMap["GIT_TERMINAL_PROMPT"], "대화형 프롬프트 차단")
        // (2) askpass 류 상속 없음.
        assertFalse(envMap.containsKey("SSH_ASKPASS"), "SSH_ASKPASS 가 상속되면 안 된다")
        assertFalse(envMap.containsKey("GIT_ASKPASS"), "GIT_ASKPASS 가 상속되면 안 된다")
        // (3) 환경이 clear 후 재구성됐다는 증거: GIT_* (git 이 훅에 스스로 주입) 를 제외한
        //     non-GIT 키가 화이트리스트(+ sh 가 붙이는 변수)에 국한된다.
        //     상속 그대로였다면 USER/LOGNAME/JAVA_HOME/GRADLE_* 등 수십 개가 새어 나온다.
        val allowedNonGit = setOf(
            "PATH", "HOME", "PWD", "OLDPWD", "SHLVL", "_", "TERM", "TZ", "TMPDIR",
            "LANG", "LC_ALL", "LC_CTYPE", "LC_MESSAGES",
        )
        val leaked = envMap.keys.filter { !it.startsWith("GIT_") && it !in allowedNonGit }
        assertTrue(
            leaked.isEmpty(),
            "화이트리스트 밖 상속 환경이 새어나옴: $leaked (env 를 clear 후 재구성해야 함)",
        )
    }

    // ── quotepath=false: 비ASCII(한글) 경로가 이스케이프 없이 그대로 노출 ────────────
    @Test
    fun `core_quotepath false 로 한글 경로가 이스케이프되지 않는다`() {
        val work = initWork("quote-work", initBare("quote-bare"))
        val name = Normalizer.normalize("한글파일.md", Normalizer.Form.NFC)
        writeFile(work, name, "내용\n")

        val result = cli.run(work, listOf("status", "--porcelain"))
        assertEquals(0, result.exitCode)
        // quotepath=true 였다면 "\355\225\234..." 처럼 8진 이스케이프된다.
        assertTrue(
            result.stdout.contains(name),
            "quotepath=false 라면 한글 경로가 원문 그대로 보여야 한다. actual=<${result.stdout}>",
        )
        assertFalse(result.stdout.contains("\\355"), "8진 이스케이프가 나오면 quotepath 주입이 빠진 것")
    }

    // ── identity 주입: 로컬 config 를 -c user.name/email 이 오버라이드 ───────────────
    @Test
    fun `커밋 author 는 주입 identity 로 고정된다(로컬 config 무시)`() {
        val work = initWork("ident-work", initBare("ident-bare"))
        // 로컬 config 를 일부러 오염 — GitCli 의 -c 주입이 이겨야 한다.
        git(work, "config", "user.name", "WRONG NAME")
        git(work, "config", "user.email", "wrong@nope.test")

        writeFile(work, "a.txt", "x\n")
        val created = GitWorkspace(work, cli).addAllCommit("identity")
        assertTrue(created, "변경이 있으니 커밋이 생성돼야 한다")

        assertEquals(USER_NAME, authorName(work), "주입한 user.name 이 로컬 config 를 이겨야 한다")
        assertEquals(USER_EMAIL, authorEmail(work), "주입한 user.email 이 로컬 config 를 이겨야 한다")
    }

    @Test
    fun `run 은 존재하지 않는 작업 디렉토리 등 실행 불가에서 조용히 성공하지 않는다`() {
        // 안전망: 잘못된 리비전 조회는 non-zero exit 로 관측돼야 한다(성공 위장 금지).
        val work = repoWithInitialCommit("nz")
        val result = cli.run(work, listOf("rev-parse", "--verify", "does-not-exist"))
        assertNotNull(result)
        assertFalse(result.exitCode == 0, "없는 ref 조회는 non-zero exit 여야 한다")
    }
}
