package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * phase-03 리뷰 반영(fix) 검증 테스트 — 각 테스트는 특정 리뷰 finding 의 회귀를 못 박는다.
 * (blind 7클래스와 별도. 여기서만 fix 의 "새 동작"을 명시적으로 검증한다.)
 *
 *  ① R2  — stale 재전송에 dangling 참조(유효 UUID·미존재)가 섞여도 참조 해석 전에 STALE 로 귀결.
 *          단 malformed(파싱 불가) 참조는 클라이언트-결정론적 오류라 stale 무관 INVALID_REQUEST(①-b).
 *  ② R8  — 완성 취소 이후 미완성 상태의 수정은 export_job 을 만들지 않는다(완성 판정 = one_line 존재).
 *  ③ R7  — fragment 를 완성 챕터→미완성 챕터로 이동해도 old(완성) 챕터 영향으로 갱신 job 생성.
 *  ④ R5  — 서브트리(후손 포함) 깊이가 상한을 넘는 재부모는 CHAPTER_DEPTH_EXCEEDED.
 *  ⑤ F-2 — 최초 완성 completedAt 누락 실패 후 행 자체가 없다(트랜잭션 롤백).
 *  ⑥      — RUNNING export_job 존재 시 목차 변경은 새 PENDING 생성(디바운스는 PENDING 만 대상).
 *  ⑦ R9  — SKIPPED_STALE 의 current 는 pull DTO 전체 상태(clientUpdatedAt 포함)를 반환한다.
 *  ⑧ R10 — 그룹 원자 실패 항목은 code=GROUP_FAILED 로 표기된다.
 */
class FixVerificationSyncTest : SyncTestBase() {

    // ① R2: STALE 선판정이 참조 해석보다 앞선다.
    @Test
    fun `stale 재전송이 깨진 참조를 담고 있어도 SKIPPED_STALE 로 귀결된다`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "R2책")
        val ch = UUID.randomUUID()
        postBatch(item("CHAPTER", ch, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "장")))

        // 더 오래된 ts + 존재하지 않는 book 참조 → 참조 해석 전에 STALE 이어야 한다(SYNC_REF_NOT_FOUND 가 아님)
        val res = postBatch(
            item("CHAPTER", ch, cua(5), mapOf("bookClientUuid" to UUID.randomUUID().toString(), "position" to 2, "title" to "옛장")),
        )
        assertEquals("SKIPPED_STALE", resultCode(res, ch), "R2: 깨진 참조가 있어도 STALE 선판정")
    }

    // ①-b 경계 고정: dangling(서버 상태 의존) → SKIPPED_STALE / malformed(클라이언트-결정론적 파싱 불가)
    //   → stale 여부와 무관하게 INVALID_REQUEST. (R13 락 순서가 bookClientUuid 파싱을 stale 판정보다
    //   앞서게 강제하는 구조의 의미론적 경계 — 루프3 판정)
    @Test
    fun `stale CHAPTER 라도 malformed bookClientUuid 는 INVALID_REQUEST 다`() {
        val bookUuid = UUID.randomUUID()
        insertBook(uuid = bookUuid, title = "R2b책")
        val ch = UUID.randomUUID()
        postBatch(item("CHAPTER", ch, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 1, "title" to "장")))

        val res = postBatch(
            item("CHAPTER", ch, cua(5), mapOf("bookClientUuid" to "not-a-uuid", "position" to 2, "title" to "옛장")),
        )
        assertEquals("FAILED", resultCode(res, ch), "malformed 참조는 stale 무관 실패")
        assertEquals(
            com.readlog.common.error.ErrorCode.INVALID_REQUEST.name,
            resultOf(res, ch)["code"],
            "클라이언트-결정론적 오류 코드",
        )
    }

    // ② R8: 취소 후 미완성 수정 → job 없음.
    @Test
    fun `완성 취소 후 미완성 상태의 수정은 export_job 을 추가하지 않는다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "R8책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        val entry = UUID.randomUUID()
        seedCompletedEntry(chapterId = chId, oneLine = "완성", completedAt = cuaAt(1), uuid = entry)  // job 0

        // 완성 취소 → 갱신 job 1개
        postBatch(item("ENTRY", entry, cua(5), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to null)))
        val afterCancel = exportJobs(book).size
        assertEquals(1, afterCancel, "완성 취소는 갱신 job 유지")

        // 취소 이후 미완성 상태에서 summary 만 수정 → job 추가 없음
        val res = postBatch(item("ENTRY", entry, cua(6), mapOf("chapterClientUuid" to ch.toString(), "summary" to "정리 추가")))
        // R15: 두 번째 write 가 실제로 성공(OK)했고 summary 가 저장됐는지 확인 —
        //   "수정 자체가 롤백/실패해서 job 이 안 늘었을" 거짓통과를 차단한다.
        assertEquals("OK", resultCode(res, entry), "R15: 미완성 수정은 OK 로 성공")
        assertEquals("정리 추가", colOf("entry", "summary", entry), "R15: summary 가 실제 저장됨")
        assertEquals(afterCancel, exportJobs(book).size, "R8: 취소 후 미완성 수정은 job 없음")
    }

    // ③ R7: 완성 챕터→미완성 챕터 이동도 갱신 job.
    @Test
    fun `fragment 를 완성 챕터에서 미완성 챕터로 이동하면 갱신 job 이 생긴다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "R7책")
        val chA = UUID.randomUUID()
        val chB = UUID.randomUUID()
        val chAId = insertChapter(bookId = bId, uuid = chA, position = 1)
        insertChapter(bookId = bId, uuid = chB, position = 2)   // B 는 미완성(완성 entry 없음)
        seedCompletedEntry(chapterId = chAId, oneLine = "A완성", completedAt = cuaAt(1))  // A 는 완성 챕터
        val frag = UUID.randomUUID()
        insertFragment(chapterId = chAId, uuid = frag)   // A 에 조각 시드 (job 0)

        // A(완성) → B(미완성) 이동: new 챕터는 완성 없음이지만 old(A) 완성 → R7 로 갱신
        postBatch(item("FRAGMENT", frag, cua(9), mapOf("chapterClientUuid" to chB.toString(), "kind" to "THOUGHT", "memo" to "이동")))
        assertEquals(listOf("[R7책] 갱신"), exportJobs(book), "R7: old(완성) 챕터 영향으로 갱신 job")
    }

    // ④ R5: 후손 포함 깊이 초과 재부모 거부.
    @Test
    fun `서브트리 후손까지 포함해 깊이 상한을 넘는 재부모는 CHAPTER_DEPTH_EXCEEDED 이다`() {
        val book = UUID.randomUUID()
        insertBook(uuid = book, title = "R5책")
        // 깊이 체인 a(1)→b(2)→c(3)→d(4) — 부모 우선 한 요청 그룹
        val a = UUID.randomUUID(); val b = UUID.randomUUID(); val c = UUID.randomUUID(); val d = UUID.randomUUID()
        postBatch(
            item("CHAPTER", a, cua(1), mapOf("bookClientUuid" to book.toString(), "position" to 1, "title" to "a")),
            item("CHAPTER", b, cua(1), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to a.toString(), "position" to 1, "title" to "b")),
            item("CHAPTER", c, cua(1), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to b.toString(), "position" to 1, "title" to "c")),
            item("CHAPTER", d, cua(1), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to c.toString(), "position" to 1, "title" to "d")),
        )
        // 이동 대상 서브트리: M(root) → MC(child) — subtreeHeight(M)=2
        val m = UUID.randomUUID(); val mc = UUID.randomUUID()
        postBatch(
            item("CHAPTER", m, cua(1), mapOf("bookClientUuid" to book.toString(), "position" to 2, "title" to "M")),
            item("CHAPTER", mc, cua(1), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to m.toString(), "position" to 1, "title" to "MC")),
        )

        // M 을 d(depth4) 밑으로 → parentDepth(4) + subtreeHeight(2) = 6 > 5 → 거부
        val res = postBatch(
            item("CHAPTER", m, cua(2), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to d.toString(), "position" to 1, "title" to "M")),
        )
        assertEquals("FAILED", resultCode(res, m))
        assertEquals("CHAPTER_DEPTH_EXCEEDED", resultOf(res, m)["code"], "R5: 후손 포함 깊이 초과 거부")
    }

    // ⑤ F-2: 최초 완성 completedAt 누락 실패 후 행 부재.
    @Test
    fun `최초 완성 completedAt 누락 실패 후 entry 행 자체가 없다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "F2책")
        val ch = UUID.randomUUID()
        insertChapter(bookId = bId, uuid = ch)
        val entry = UUID.randomUUID()

        val res = postBatch(item("ENTRY", entry, cua(1), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "완성시도")))
        assertEquals("FAILED", resultCode(res, entry))
        assertEquals("COMPLETED_AT_REQUIRED", resultOf(res, entry)["code"])
        assertFalse(rowExists("entry", entry), "F-2: 실패한 최초 완성은 행이 롤백돼 존재하지 않는다")
    }

    // ⑥ 디바운스는 PENDING 만 — RUNNING 존재 시 목차 변경은 새 PENDING 생성.
    @Test
    fun `RUNNING export_job 이 있어도 목차 변경은 새 PENDING 을 만든다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "디바운스책")
        // RUNNING(렌더 중) job 직접 시드 — 디바운스 대상이 아니어야 함
        jdbc.update("INSERT INTO export_job(book_id, commit_message, status) VALUES (?, ?, 'RUNNING')", bId, "[디바운스책] 렌더중")

        postBatch(item("CHAPTER", UUID.randomUUID(), cua(1), mapOf("bookClientUuid" to book.toString(), "position" to 1, "title" to "새장")))

        val pending = jdbc.queryForObject(
            "SELECT count(*) FROM export_job WHERE book_id = ? AND status = 'PENDING'", Int::class.java, bId,
        )!!
        assertEquals(1, pending, "RUNNING 은 디바운스 대상 아님 → 새 PENDING 목차 갱신 생성")
    }

    // ⑦ R9: current 는 pull DTO 전체 상태(clientUpdatedAt 포함).
    @Test
    fun `SKIPPED_STALE 의 current 는 clientUpdatedAt 을 포함한 전체 상태를 담는다`() {
        val uuid = UUID.randomUUID()
        postBatch(item("BOOK", uuid, cua(10), mapOf("title" to "R9책", "author" to null)))

        val res = postBatch(item("BOOK", uuid, cua(5), mapOf("title" to "지각", "author" to null)))
        val r = resultOf(res, uuid)
        assertEquals("SKIPPED_STALE", r["result"])

        @Suppress("UNCHECKED_CAST")
        val current = r["current"] as Map<String, Any?>
        assertNotNull(current["clientUpdatedAt"], "R9: current 에 clientUpdatedAt 포함")
        assertEquals("R9책", current["title"], "current 는 서버 현재값(title)")
        // R16: 부분 DTO 거짓통과 차단 — current 는 pull row DTO 전체다. BOOK 은 관계 uuid 가 없는 루트라
        //   식별(clientUuid)·시각/커서(syncSeq) 필드 존재로 "부분 상태가 아닌 전체 DTO"임을 못 박는다.
        assertNotNull(current["syncSeq"], "R16: current 에 syncSeq(시각/커서 필드) 포함")
        assertEquals(uuid.toString(), current["clientUuid"], "R16: current 에 clientUuid(식별 uuid) 포함")
    }

    // ⑧ R10: 그룹 실패 항목 code=GROUP_FAILED.
    @Test
    fun `그룹 원자 실패 항목은 code 가 GROUP_FAILED 이다`() {
        val bookUuid = UUID.randomUUID()
        val bId = insertBook(uuid = bookUuid, title = "R10책")
        val c1 = UUID.randomUUID(); val c2 = UUID.randomUUID()
        insertChapter(bookId = bId, position = 1, uuid = c1)
        insertChapter(bookId = bId, position = 2, uuid = c2)

        // 둘 다 position=2 → 커밋 시 deferred unique 중복 → 그룹 abort
        val res = postBatch(
            item("CHAPTER", c1, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "c1")),
            item("CHAPTER", c2, cua(10), mapOf("bookClientUuid" to bookUuid.toString(), "position" to 2, "title" to "c2")),
        )
        assertEquals("GROUP_FAILED", resultCode(res, c1))
        assertEquals("GROUP_FAILED", resultOf(res, c1)["code"], "R10: 그룹 실패 code=GROUP_FAILED")
        assertEquals("GROUP_FAILED", resultOf(res, c2)["code"])
    }
}
