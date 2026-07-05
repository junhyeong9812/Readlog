package com.readlog.export.git

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer

/**
 * GitWorkspace commit/push 성공 경로 + 성공 판정(C-4).
 *
 * 구현자 전제:
 *  - `class GitWorkspace(root: Path, cli: GitCli)`
 *  - `fun addAllCommit(message: String): Boolean`  — 커밋 생성 시 true, diff 0 이면 false.
 *  - `fun pushIfAhead()`                            — unpushed 있으면 origin refs/heads/main 으로 push,
 *                                                     ahead 0 이면 no-op(예외 없음).
 *  - `fun isSyncedWithRemote(): Boolean`            — ls-remote origin refs/heads/main OID == rev-parse main.
 *  - 대상 ref = refs/heads/main 고정, 원격 = origin(테스트에서 file://bare 등록).
 */
class GitWorkspacePushTest : GitTestSupport() {

    private fun freshPair(name: String): Pair<Path, Path> {
        val bare = initBare("$name-bare")
        val work = initWork("$name-work", bare)
        return work to bare
    }

    // ── 커밋 → push → 검증 clone 에서 파일·메시지 확인(한글 NFC 왕복 포함) ────────────
    @Test
    fun `커밋 후 push 하면 검증 clone 에서 파일·메시지가 보인다(한글 NFC 왕복)`() {
        val (work, bare) = freshPair("push")
        val korName = Normalizer.normalize("한글제목-b7.md", Normalizer.Form.NFC)
        writeFile(work, korName, "# 한글 본문\n체크\n")
        writeFile(work, "00-목차.md", "- [x] 항목\n")
        val msg = "오늘의 완성: 한 줄 요약"

        val ws = GitWorkspace(work, cli)
        assertTrue(ws.addAllCommit(msg), "변경이 있으니 커밋 생성 true")
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote(), "push 후 로컬 HEAD == 원격 refs/heads/main")

        // 원격을 독립적으로 clone 해 실제 반영 확인.
        val verify = cloneOf(bare, "push-verify")
        assertEquals(localOid(work), localOid(verify), "clone HEAD OID == 작업 repo OID")
        // 파일: NFC 이름 그대로 존재 + 내용 왕복.
        val roundTripped = verify.resolve(korName)
        assertTrue(Files.exists(roundTripped), "한글(NFC) 파일명이 clone 에 그대로 존재해야 함")
        assertEquals("# 한글 본문\n체크\n", Files.readString(roundTripped), "한글 본문 내용 왕복")
        // git 인덱스 상의 경로도 NFC 원문(quotepath=false·정규화 손상 없음).
        val tracked = git(verify, "ls-files").trim().lines()
        assertTrue(tracked.contains(korName), "ls-files 에 NFC 원문 경로가 있어야 함: $tracked")
        assertTrue(tracked.contains("00-목차.md"))
        // 커밋 메시지 왕복.
        assertEquals(msg, subject(verify), "커밋 메시지 subject 왕복")
    }

    // ── 성공 판정 = remote HEAD 일치 (push exit 아님, C-4) ──────────────────────────
    @Test
    fun `push 후 crash 로 같은 잡을 재실행하면 no-op 이어도 성공 판정은 true 다 (C-4)`() {
        val (work, bare) = freshPair("crash")
        writeFile(work, "note.md", "done\n")

        val ws = GitWorkspace(work, cli)
        assertTrue(ws.addAllCommit("first"))
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote())
        val oidAfterPush = remoteOid(bare)

        // "push 완료 후 DONE 기록 직전 crash" 재현: 동일 잡을 처음부터 재실행.
        // 파일 트리는 이미 동일(멱등 재생성) → 커밋 없음, push 없음.
        val createdAgain = ws.addAllCommit("first")
        assertFalse(createdAgain, "diff 0 이면 커밋을 만들지 않는다(no-op)")
        ws.pushIfAhead() // ahead 0 → 조용한 no-op

        // 아무것도 push 하지 않았지만 성공 판정(원격 일치)은 여전히 true → 폴러는 DONE.
        assertTrue(ws.isSyncedWithRemote(), "no-op 재시도도 원격 일치 판정으로 DONE")
        assertEquals(oidAfterPush, remoteOid(bare), "원격 OID 불변(강제 push·중복 커밋 없음)")
    }

    // ── push 실패 주입 → 재시도 가능 예외 → 복원 후 재시도에서 unpushed push ──────────
    @Test
    fun `push 실패는 재시도 가능 예외이고 원격 복원 후 재시도에서 unpushed 커밋이 push 된다`() {
        val (work, bare) = freshPair("retry")
        val ws = GitWorkspace(work, cli)

        // 1) 첫 커밋 + 정상 push.
        writeFile(work, "a.md", "a\n")
        assertTrue(ws.addAllCommit("c1"))
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote())

        // 2) 두 번째 커밋 준비 후 원격을 물리적으로 치워 push 실패 주입(디렉토리 rename).
        writeFile(work, "b.md", "b\n")
        assertTrue(ws.addAllCommit("c2"))
        val moved = bare.resolveSibling(bare.fileName.toString() + ".moved")
        Files.move(bare, moved)

        val ex = org.junit.jupiter.api.Assertions.assertThrows(GitCommandException::class.java) {
            ws.pushIfAhead()
        }
        // 재시도 가능 실패는 divergence 로 오분류되면 안 된다(폴러가 FAILED 로 태움).
        assertFalse(
            GitDivergedException::class.java.isInstance(ex),
            "원격 소실은 divergence 가 아니라 재시도 가능 실패여야 한다",
        )
        // 커밋은 보존(다음 시도가 unpushed 를 push).
        assertEquals("c2", subject(work), "실패해도 로컬 c2 커밋은 보존")
        // (원격이 물리적으로 사라진 동안의 isSyncedWithRemote 동작은 계약 밖 — 단정하지 않음)

        // 3) 원격 복원 후 재시도 → unpushed(c2) push, 성공 판정=OID 일치.
        Files.move(moved, bare)
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote(), "복원 후 재시도에서 원격 일치")
        assertEquals(localOid(work), remoteOid(bare), "원격 refs/heads/main OID == 로컬 main OID")

        // c2 파일이 실제로 원격에 반영됐는지 독립 clone 으로 확인.
        val verify = cloneOf(bare, "retry-verify")
        assertTrue(Files.exists(verify.resolve("b.md")), "재시도 push 로 b.md 가 원격에 반영")
    }
}
