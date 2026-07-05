package com.readlog.export.git

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

/**
 * ★fix-verification (리뷰 반영 회귀 — P2 findings)★
 *
 * phase-02(export/git) 리뷰 수정의 계약 실증. blind 원칙 유지: 기존 blind 테스트 assert 약화 없이 추가만.
 *
 * 커버:
 *  - P2R1/P2R2/A-2  타임아웃 시 자손(백그라운드 sleep)까지 강제 종료(kill 루프, 부모 destroy 전 자손 확보)
 *  - P2R4  ① push exit≠0 이어도 원격==로컬이면 성공 판정 (pre-receive 가 ref 갱신 후 non-zero exit)
 *          ② push exit 0 이어도 원격!=로컬이면 실패 판정 (post-receive 가 ref 를 되돌림)
 *  - P2R6  hostile env(GIT_DIR·GIT_WORK_TREE·SSH_ASKPASS)가 자식 git 에 전달되지 않음(env clear+화이트리스트)
 *  - P2R7  stale lock 삭제가 권한으로 실패하면 normalize 가 조용히 넘어가지 않고 예외
 */
class GitFixVerificationTest : GitTestSupport() {

    private fun installBareHook(bare: Path, name: String, script: String) {
        val hooks = bare.resolve("hooks")
        Files.createDirectories(hooks)
        val hook = hooks.resolve(name)
        Files.write(hook, script.toByteArray(Charsets.UTF_8))
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    // ── ① P2R1/P2R2/A-2: 타임아웃 시 백그라운드 자손 프로세스까지 죽인다 ──────────────────
    @Test
    fun `타임아웃 시 훅이 띄운 백그라운드 자손 sleep 까지 강제 종료된다 (P2R1)`() {
        val bare = initBare("desckill-bare")
        val work = initWork("desckill-work", bare)
        writeFile(work, "seed.txt", "seed\n")
        git(work, "add", "-A")
        git(work, "commit", "-m", "seed")

        val pidFile = tempRoot.resolve("bgsleep.pid").toAbsolutePath()
        // pre-commit 이 백그라운드 sleep(장수명)을 띄우고 그 pid 를 기록한 뒤, 자신도 오래 대기.
        installHook(
            work, "pre-commit",
            "#!/bin/sh\nsleep 300 &\necho \$! > \"$pidFile\"\nsleep 300\n",
        )

        assertThrows(GitCommandException::class.java) {
            cli.run(work, listOf("commit", "--allow-empty", "-m", "slow"), timeout = Duration.ofMillis(800))
        }

        val pid = Files.readString(pidFile).trim().toLong()
        // 자손 kill 루프가 백그라운드 sleep 까지 죽였는지 — 잠시 폴링 후 사망 단언.
        val handle = ProcessHandle.of(pid)
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline && handle.map { it.isAlive }.orElse(false)) {
            Thread.sleep(50)
        }
        assertFalse(
            handle.map { it.isAlive }.orElse(false),
            "타임아웃 후 백그라운드 자손 sleep(pid=$pid)이 살아있으면 안 된다(자손 kill 실패)",
        )
    }

    // ── ② P2R4: push exit≠0 이어도 원격==로컬이면 성공 반환 ───────────────────────────────
    @Test
    fun `pre-receive 가 ref 를 갱신하고 non-zero exit 해도 원격==로컬이면 성공이다 (P2R4)`() {
        val bare = initBare("recv-bare")
        val work = initWork("recv-work", bare)
        val ws = GitWorkspace(work, cli)
        writeFile(work, "a.md", "a\n")
        assertTrue(ws.addAllCommit("c1"))

        // pre-receive 가 ref 파일을 새 값으로 직접 써 넣고도 exit 1 → push 는 비-zero 로 끝나지만 원격 ref 는 전진.
        // (git update-ref 는 quarantine 환경에서 금지되므로 ref 파일을 직접 기록해 같은 조건을 재현.)
        installBareHook(
            bare, "pre-receive",
            "#!/bin/sh\nwhile read old new ref; do echo \"\$new\" > \"\$GIT_DIR/\$ref\"; done\nexit 1\n",
        )

        // 성공 반환(예외 없음) 단언 — 원격 일치는 ls-remote(ref 읽기)로 관측(isSyncedWithRemote).
        // (pre-receive rejection 은 push 객체를 quarantine 에서 폐기하므로 bare 의 rev-parse 대신 ref 읽기로 확인.)
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote(), "원격 ref==로컬 이므로 push exit 과 무관하게 성공")
    }

    // ── ② P2R4: push exit 0 이어도 원격!=로컬이면 실패(분류) ──────────────────────────────
    @Test
    fun `post-receive 가 ref 를 되돌려 원격!=로컬이면 exit 0 이어도 실패로 분류된다 (P2R4)`() {
        val bare = initBare("post-bare")
        val work = initWork("post-work", bare)
        val ws = GitWorkspace(work, cli)

        // 1) c1 정상 push(훅 없음).
        writeFile(work, "a.md", "a\n")
        assertTrue(ws.addAllCommit("c1"))
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote())
        val c1 = remoteOid(bare)

        // 2) post-receive 가 push 수락 직후 ref 를 old(c1)로 되돌린다 → push exit 0 이지만 원격≠로컬.
        installBareHook(
            bare, "post-receive",
            "#!/bin/sh\nwhile read old new ref; do git update-ref \"\$ref\" \"\$old\"; done\nexit 0\n",
        )
        writeFile(work, "b.md", "b\n")
        assertTrue(ws.addAllCommit("c2"))
        val c2 = localOid(work)

        val ex = assertThrows(GitCommandException::class.java) { ws.pushIfAhead() }
        // 원격(c1)이 로컬(c2)의 조상(되돌림)이므로 divergence 가 아니라 재시도 가능 실패로 분류돼야 한다.
        assertFalse(
            GitDivergedException::class.java.isInstance(ex),
            "되돌려진 원격은 divergence 가 아니라 GitCommandException(재시도 가능)이어야 한다",
        )
        assertEquals(c1, remoteOid(bare), "원격은 c1 로 되돌려진 상태")
        assertNotEquals(c2, remoteOid(bare), "원격 != 로컬(c2)")
    }

    // ── ④ P2R6: hostile env(외부 GIT_CONFIG·SSH_ASKPASS 등)가 자식 git 에 전달되지 않음 ──
    @Test
    fun `자식 git 환경이 clear 후 화이트리스트로 격리돼 자격증명·외부설정 벡터가 상속되지 않는다 (P2R6)`() {
        val bare = initBare("env-bare")
        val work = initWork("env-work", bare)
        val dump = tempRoot.resolve("hostile-envdump.txt").toAbsolutePath()
        // post-commit 이 자신이 받은 환경(= GitCli 가 구성한 env)을 덤프한다(exit 무시 → 커밋 방해 없음).
        installHook(work, "post-commit", "#!/bin/sh\nenv > \"$dump\"\nexit 0\n")

        writeFile(work, "a.txt", "x\n")
        GitWorkspace(work, cli).addAllCommit("env probe")

        val env = Files.readAllLines(dump).mapNotNull { l ->
            val i = l.indexOf('='); if (i <= 0) null else l.substring(0, i) to l.substring(i + 1)
        }.toMap()

        // 자격증명 탈취/외부 config 주입 벡터 — git 이 훅에 스스로 넣지 않는 변수들 → clear 됐으면 부재여야 한다.
        // (GIT_DIR·GIT_WORK_TREE·GIT_INDEX_FILE 은 git 이 훅 컨텍스트에 스스로 주입하므로 여기서 판정 대상이 아니다.)
        for (hostile in listOf("SSH_ASKPASS", "GIT_ASKPASS", "GIT_CONFIG", "GIT_CONFIG_COUNT")) {
            assertFalse(env.containsKey(hostile), "$hostile 가 자식 git 에 전달되면 안 된다")
        }
        // 화이트리스트 밖 상속 키가 새지 않았다는 직접 증거(env 를 clear 후 재구성).
        val allowedNonGit = setOf(
            "PATH", "HOME", "PWD", "OLDPWD", "SHLVL", "_", "TERM", "TZ", "TMPDIR",
            "LANG", "LC_ALL", "LC_CTYPE", "LC_MESSAGES",
        )
        val leaked = env.keys.filter { !it.startsWith("GIT_") && it !in allowedNonGit }
        assertTrue(leaked.isEmpty(), "화이트리스트 밖 상속 환경이 새어나옴: $leaked")
        // clear+재구성이 실제로 일어났다는 대조군(화이트리스트 주입 존재).
        assertEquals("/dev/null", env["GIT_CONFIG_GLOBAL"])
        assertEquals("0", env["GIT_TERMINAL_PROMPT"])
    }

    // ── ⑤ P2R7: stale lock 삭제가 권한으로 실패하면 normalize 가 예외를 던진다 ──────────────
    @Test
    fun `stale lock 삭제가 권한으로 실패하면 normalize 가 조용히 넘어가지 않고 예외다 (P2R7)`() {
        val bare = initBare("lockfail-bare")
        val work = initWork("lockfail-work", bare)
        val ws = GitWorkspace(work, cli)
        writeFile(work, "seed.md", "s\n")
        assertTrue(ws.addAllCommit("seed"))

        // .git 하위에 삭제 불가한 *.lock 을 심는다: 부모 디렉토리의 쓰기 권한을 제거 → Files.delete 가 AccessDenied.
        val lockDir = work.resolve(".git/readlog-locktest")
        Files.createDirectories(lockDir)
        Files.write(lockDir.resolve("stuck.lock"), byteArrayOf())
        Files.setPosixFilePermissions(lockDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertThrows(GitCommandException::class.java) { ws.normalize() }
        } finally {
            // @TempDir 정리가 가능하도록 권한 복구.
            Files.setPosixFilePermissions(lockDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }
}
