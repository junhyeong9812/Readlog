package com.readlog.export.git

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * normalize(정상화, C-5): stale `.git` 하위 `*.lock` 제거 → `reset --hard HEAD` → `clean -fd`.
 * 전제: 단일 JVM·워커 스레드 직렬 소유(정상화 시점에 다른 git 프로세스 없음 — mtime 무관 stale 판정, D-11).
 *
 * 불변식:
 *  - stale lock(index.lock·refs/heads/main.lock) 잔존 → 제거 후 정상 커밋 가능.
 *  - 미추적 쓰레기 파일 → clean -fd 로 제거.
 *  - **ahead(미push) 커밋은 보존**(reset --hard HEAD 는 워킹트리만 복원, HEAD 이동 없음).
 *  - 추적 파일 수정분은 HEAD 로 복원.
 *
 * 구현자 전제: `fun GitWorkspace.normalize()` (반환 없음, 실패 시 예외).
 */
class GitWorkspaceNormalizeTest : GitTestSupport() {

    private fun seeded(name: String): Triple<Path, Path, GitWorkspace> {
        val bare = initBare("$name-bare")
        val work = initWork("$name-work", bare)
        writeFile(work, "keep.md", "v1\n")
        val ws = GitWorkspace(work, cli)
        assertTrue(ws.addAllCommit("seed"))
        ws.pushIfAhead()
        return Triple(work, bare, ws)
    }

    // ── stale lock 잔존 주입 → normalize 후 정상 동작 ──────────────────────────────
    @Test
    fun `stale index_lock 과 refs main_lock 잔존을 normalize 가 제거하고 이후 커밋이 정상 동작한다`() {
        val (work, _, ws) = seeded("lock")
        // crash 로 남은 lock 재현.
        Files.write(work.resolve(".git/index.lock"), byteArrayOf())
        Files.createDirectories(work.resolve(".git/refs/heads"))
        Files.write(work.resolve(".git/refs/heads/main.lock"), byteArrayOf())

        ws.normalize()

        assertFalse(Files.exists(work.resolve(".git/index.lock")), "index.lock 이 제거돼야 한다")
        assertFalse(Files.exists(work.resolve(".git/refs/heads/main.lock")), "refs 하위 *.lock 도 재귀 제거돼야 한다")

        // lock 이 남아있었다면 아래 커밋은 'Unable to create .git/index.lock: File exists' 로 실패했을 것.
        writeFile(work, "after.md", "after\n")
        assertTrue(ws.addAllCommit("after normalize"), "정상화 후 커밋이 정상 생성돼야 한다")
    }

    // ── 미커밋 쓰레기 파일 → clean 제거 ───────────────────────────────────────────
    @Test
    fun `normalize 는 미추적 쓰레기 파일을 clean 으로 제거한다`() {
        val (work, _, ws) = seeded("clean")
        writeFile(work, "garbage.tmp", "junk\n")
        writeFile(work, "stale-dir/orphan.md", "orphan\n")

        ws.normalize()

        assertFalse(Files.exists(work.resolve("garbage.tmp")), "미추적 파일은 clean -fd 로 제거")
        assertFalse(Files.exists(work.resolve("stale-dir")), "미추적 디렉토리도 clean -fd 로 제거")
        assertTrue(Files.exists(work.resolve("keep.md")), "추적 파일은 보존")
    }

    // ── 추적 파일 수정분 → HEAD 로 복원 ───────────────────────────────────────────
    @Test
    fun `normalize 는 추적 파일의 미커밋 수정을 HEAD 로 되돌린다`() {
        val (work, _, ws) = seeded("reset")
        writeFile(work, "keep.md", "DIRTY LOCAL EDIT\n")

        ws.normalize()

        assertEquals("v1\n", Files.readString(work.resolve("keep.md")), "reset --hard HEAD 로 원상복구")
    }

    // ── ahead(미push) 커밋 보존 ───────────────────────────────────────────────────
    @Test
    fun `normalize 는 아직 push 하지 않은 ahead 커밋을 보존한다`() {
        val (work, bare, ws) = seeded("ahead")
        // 원격보다 앞선 로컬 커밋 생성(push 하지 않음).
        writeFile(work, "ahead.md", "ahead\n")
        assertTrue(ws.addAllCommit("ahead commit"))
        val aheadOid = localOid(work)
        assertFalse(ws.isSyncedWithRemote(), "사전조건: 로컬이 원격보다 앞서 있음")

        // 워킹트리를 더럽힌 뒤 정상화.
        writeFile(work, "keep.md", "dirty\n")
        writeFile(work, "trash.tmp", "x\n")
        ws.normalize()

        // reset --hard 는 HEAD 만 복원 — 커밋 자체(HEAD OID)는 그대로여야 한다.
        assertEquals(aheadOid, localOid(work), "ahead 커밋은 normalize 후에도 보존(HEAD 이동 없음)")
        assertTrue(Files.exists(work.resolve("ahead.md")), "ahead 커밋의 파일은 워킹트리에 남아있어야 함")
        assertFalse(Files.exists(work.resolve("trash.tmp")), "쓰레기는 제거")
        assertEquals("ahead\n", Files.readString(work.resolve("ahead.md")))
        // 정상화 후 그대로 push 가능해야 하고, 그때 원격이 이 커밋과 일치.
        ws.pushIfAhead()
        assertEquals(aheadOid, remoteOid(bare), "보존된 ahead 커밋이 이후 push 로 원격에 반영")
    }
}
