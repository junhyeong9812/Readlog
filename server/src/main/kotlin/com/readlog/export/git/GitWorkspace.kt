package com.readlog.export.git

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * 단일 작업 repo 위의 git 고수준 연산 — 정상화·커밋·push·동기 판정.
 *
 * 대상 ref 는 `refs/heads/main` 고정(D-9), 원격은 `origin`. 성공 판정은 push exit 이 아니라
 * **원격 refs/heads/main OID == 로컬 main OID**(C-4) — no-op 재시도(crash 후 재실행)도 이 판정으로 DONE.
 *
 * 동시성 전제(D-11): 단일 JVM·워커 스레드가 이 repo 를 **직렬 소유**한다 —
 *  정상화 시점에 다른 git 프로세스가 없으므로 잔존 `*.lock` 은 무조건 stale(mtime 판정 불요).
 */
class GitWorkspace(
    private val root: Path,
    private val cli: GitCli,
) {

    /**
     * crash 잔재 정리(C-5): 재귀 stale `*.lock` 제거 → `reset --hard HEAD` → `clean -fd`.
     *  - reset --hard 는 **워킹트리만** HEAD 로 복원(HEAD 이동 없음) → ahead(미push) 커밋 보존.
     *  - clean -fd 로 미추적 파일·디렉토리 제거.
     */
    fun normalize() {
        removeStaleLocks()
        // unborn HEAD(커밋이 하나도 없는 repo)면 reset --hard HEAD 가 "fatal: ambiguous argument" 로
        // 실패하므로 reset 만 스킵한다(P2R5). clean 은 crash 잔재(미추적 파일) 제거를 위해 항상 수행(F2-3).
        if (revParse("HEAD") != null) {
            runOrThrow("reset", "--hard", "HEAD")
        }
        runOrThrow("clean", "-fd")
    }

    /**
     * `add -A` 후 스테이지 diff 가 있으면 커밋한다.
     * @return 커밋을 생성했으면 true, 변경 없음(diff 0)이면 false(no-op).
     */
    fun addAllCommit(message: String): Boolean {
        runOrThrow("add", "-A")
        // diff --cached --quiet: exit 0 = 변경 없음, exit 1 = 변경 있음. 그 외는 오류.
        val diff = cli.run(root, listOf("diff", "--cached", "--quiet"))
        when (diff.exitCode) {
            0 -> return false
            1 -> { /* 변경 있음 → 아래에서 커밋 */ }
            else -> throw GitCommandException(
                "git diff --cached --quiet 실패(exit ${diff.exitCode}): ${diff.stderr.trim()}",
            )
        }
        runOrThrow("commit", "-m", message)
        return true
    }

    /**
     * 로컬 main 이 원격보다 앞서 있으면(unpushed) `origin refs/heads/main` 으로 push.
     *  - 이미 동기(원격 OID == 로컬)면 조용한 no-op.
     *  - non-fast-forward(원격이 로컬 조상이 아님)면 [GitDivergedException] — force push 하지 않는다.
     *  - 그 외 push 실패(원격 소실·인증·네트워크)는 재시도 가능 [GitCommandException].
     *
     * divergence 판정은 문자열 파싱이 아니라 **OID ancestry**(`merge-base --is-ancestor`)로 한다(D-8·D-10).
     */
    fun pushIfAhead() {
        val local = revParse("refs/heads/main") ?: return // 커밋이 없으면 push 할 것도 없음.
        val remoteBefore = remoteMainOid() // 원격 도달·main 부재면 null(미도달은 GitCommandException).

        // 이미 동기 → no-op.
        if (remoteBefore != null && remoteBefore == local) return

        // push 전 divergence 선판정: 원격 OID 를 알고, 그것이 로컬의 조상이 아니면 갈라진 것.
        // (원격 OID 가 로컬에 없으면 merge-base 가 오류→false→여기서 divergence 로 분류. 로컬이
        //  원격을 조상으로 가진다면 그 객체는 반드시 로컬에 존재하므로, 부재=진짜 갈라짐이다.)
        if (remoteBefore != null && !isAncestor(remoteBefore, local)) {
            throw GitDivergedException(
                "로컬 main 이 원격과 갈라짐(non-fast-forward): remote=$remoteBefore local=$local",
            )
        }

        // ahead(원격이 조상) 또는 원격 미도달/빈 원격 → push 시도. source 를 refs/heads/main 로 고정(P2R3):
        // HEAD 는 detached·다른 브랜치를 가리킬 수 있어 의도치 않은 ref 를 push 할 위험.
        val push = cli.run(root, listOf("push", "origin", "refs/heads/main:refs/heads/main"))

        // 판정 완결(P2R4): push exit code 를 단독으로 신뢰하지 않고 원격 OID 를 재확인한다.
        //  - 원격이 로컬과 일치하면 exit code 와 무관하게 성공(예: 훅이 ref 를 갱신하고도 non-zero exit).
        //  - exit 0 이어도 원격이 로컬과 다르면 실패(예: 훅이 push 후 ref 를 다른 커밋으로 전진/되돌림).
        val remoteAfter = remoteMainOid()
        if (remoteAfter == local) return

        if (remoteAfter != null && !isAncestor(remoteAfter, local)) {
            throw GitDivergedException(
                "push 후에도 원격이 갈라짐(non-fast-forward): remote=$remoteAfter local=$local — ${push.stderr.trim()}",
            )
        }
        throw GitCommandException(
            "git push 실패(원격 미반영, exit ${push.exitCode}): remote=$remoteAfter local=$local — ${push.stderr.trim()}",
        )
    }

    /** 성공 판정(C-4): `ls-remote origin refs/heads/main` OID == `rev-parse refs/heads/main`. */
    fun isSyncedWithRemote(): Boolean {
        val local = revParse("refs/heads/main") ?: return false
        val remote = remoteMainOid() ?: return false
        return local == remote
    }

    // ── 내부 헬퍼 ────────────────────────────────────────────────────────────

    /**
     * ref 의 OID 를 반환. **"ref 부재"(정상 null)와 "명령 실패"(예외)를 구분한다**(P2R6):
     *  `rev-parse --verify --quiet` 는 유효하지 않은 ref 만 조용히(빈 stderr) non-zero 로 끝내므로,
     *  non-zero + 빈 stderr = 부재(unborn HEAD·미존재 브랜치)로 보고 null, 그 외 non-zero = GitCommandException.
     */
    private fun revParse(ref: String): String? {
        val r = cli.run(root, listOf("rev-parse", "--verify", "--quiet", ref))
        if (r.exitCode == 0) return r.stdout.trim().ifEmpty { null }
        if (r.stderr.isBlank()) return null // 유효하지 않은 ref(부재) — 정상 null.
        throw GitCommandException("git rev-parse --verify $ref 실패(exit ${r.exitCode}): ${r.stderr.trim()}")
    }

    /**
     * 원격 `refs/heads/main` OID. **원격 도달·main 부재면 null**(정상), **미도달(네트워크·원격 소실)은
     * GitCommandException**(재시도 가능)으로 구분한다(P2R6). ls-remote 출력 `<oid>\trefs/heads/main`.
     */
    private fun remoteMainOid(): String? {
        val r = cli.run(root, listOf("ls-remote", "origin", "refs/heads/main"))
        if (r.exitCode != 0) {
            throw GitCommandException("git ls-remote origin refs/heads/main 실패(exit ${r.exitCode}): ${r.stderr.trim()}")
        }
        val line = r.stdout.lineSequence().firstOrNull { it.isNotBlank() } ?: return null // 도달·부재 = 정상 null.
        return line.substringBefore('\t').trim().ifEmpty { null }
    }

    /**
     * [ancestor] 가 [descendant] 의 조상(또는 동일)인가.
     * merge-base --is-ancestor 는 조상=exit 0, 비조상=exit 1, 그 외(객체 부재 등)=오류 exit 다.
     * 여기선 **exit 0 만 true**, 나머지(비조상·오류)는 false 로 접는다 — 부재=진짜 갈라짐(push 선판정 주석 참조).
     * 단 타임아웃은 [GitCli.run] 이 GitCommandException 을 던져 그대로 전파된다(false 로 삼키지 않음, P2R12).
     */
    private fun isAncestor(ancestor: String, descendant: String): Boolean =
        cli.run(root, listOf("merge-base", "--is-ancestor", ancestor, descendant)).exitCode == 0

    /**
     * 재귀로 `.git` 하위 모든 `*.lock`(index.lock, refs 하위 lock 포함) 제거.
     * 전제(P2R12): root/.git 은 **정상 디렉토리**(단일 작업 repo 소유). submodule·worktree 의 gitlink
     * (`.git` 이 파일)나 외부 GIT_DIR 은 대상이 아니다 — 그 경우 `.git` 이 디렉토리가 아니라 조용히 스킵된다.
     * 삭제 실패는 조용히 삼키지 않고 [GitCommandException] 으로 올린다(P2R7 — stale lock 잔존 은폐 방지).
     */
    private fun removeStaleLocks() {
        val gitDir = root.resolve(".git")
        if (!Files.isDirectory(gitDir)) return
        Files.walk(gitDir).use { stream ->
            stream
                .filter { p -> Files.isRegularFile(p) && p.fileName.toString().endsWith(".lock") }
                .forEach { p ->
                    try {
                        Files.deleteIfExists(p)
                    } catch (e: IOException) {
                        throw GitCommandException("stale lock 삭제 실패: $p", e)
                    }
                }
        }
    }

    /** 성공(exit 0)을 기대하는 명령 — 실패 시 [GitCommandException]. */
    private fun runOrThrow(vararg args: String): GitResult {
        val r = cli.run(root, args.toList())
        if (r.exitCode != 0) {
            throw GitCommandException("git ${args.joinToString(" ")} 실패(exit ${r.exitCode}): ${r.stderr.trim()}")
        }
        return r
    }
}
