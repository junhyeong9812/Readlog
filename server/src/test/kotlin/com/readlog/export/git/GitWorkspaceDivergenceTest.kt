package com.readlog.export.git

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * non-fast-forward(divergence) 감지 — 일반 실패(GitCommandException)와 구분되는 GitDivergedException.
 * 단일 라이터 불변식(C-6): non-FF = 누군가 원격을 건드린 이상 신호 → 자동 rebase 금지, 폴러가 FAILED 매핑.
 *
 * 구현자 전제:
 *  - `class GitDivergedException` 는 GitCommandException 의 하위 타입이 **아니다**(구분 가능해야 함).
 *  - pushIfAhead() 가 non-FF 를 remote OID ancestry(merge-base --is-ancestor) 로 판별해 던진다(문자열 파싱 금지).
 */
class GitWorkspaceDivergenceTest : GitTestSupport() {

    @Test
    fun `원격이 선행 커밋으로 앞서가면 push 는 GitDivergedException 이다`() {
        val bare = initBare("div-bare")
        val work = initWork("div-work", bare)
        val ws = GitWorkspace(work, cli)

        // 공통 base 커밋 → push(원격 main 확립).
        writeFile(work, "base.md", "base\n")
        assertTrue(ws.addAllCommit("base"))
        ws.pushIfAhead()
        assertTrue(ws.isSyncedWithRemote())

        // 별도 clone 이 원격에 선행 커밋을 push(원격 main 을 전진).
        val other: Path = cloneOf(bare, "div-other")
        writeFile(other, "other.md", "other\n")
        git(other, "add", "-A")
        git(other, "commit", "-m", "remote advance")
        git(other, "push", "origin", "HEAD:refs/heads/main")
        val advancedRemoteOid = remoteOid(bare)

        // 워커는 base 위에서 자신의 커밋을 만든다 → 원격과 갈라짐(non-FF).
        writeFile(work, "worker.md", "worker\n")
        assertTrue(ws.addAllCommit("worker commit"))

        val ex = assertThrows(GitDivergedException::class.java) {
            ws.pushIfAhead()
        }
        // 구분성 명시: divergence 는 재시도 가능 일반 실패가 아니다.
        assertFalse(
            GitCommandException::class.java.isInstance(ex),
            "divergence 는 GitCommandException(재시도 가능)과 구분돼야 한다",
        )

        // 강제 push 금지 — 원격은 선행 커밋 그대로(워커가 덮어쓰지 않음).
        assertEquals(advancedRemoteOid, remoteOid(bare), "원격 OID 는 선행 커밋 그대로여야 한다(강제 push 없음)")
    }
}
