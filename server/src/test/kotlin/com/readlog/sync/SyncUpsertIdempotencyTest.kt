package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * upsert 멱등 + LWW (definition §2 upsert 불변식 · spec 계약상세 LWW·D3-2).
 *
 * - client_uuid 멱등: 같은 batch 재전송 → 최종 상태 동일.
 * - **동일 clientUpdatedAt 재전송 = no-op(OK, sync_seq 불변·export_job 미추가)** — D3-2.
 * - LWW: strictly older → SKIPPED_STALE + DB 불변 + current 반환 / newer → 적용.
 */
class SyncUpsertIdempotencyTest : SyncTestBase() {

    @Test
    fun `같은 batch 2회 전송은 멱등이다 — 행 필드 동일하고 2회째는 sync_seq 불변 export_job 미추가`() {
        val uuid = UUID.randomUUID()
        val bookItem = item("BOOK", uuid, cua(1), mapOf("title" to "멱등책", "author" to "저자"))

        val r1 = postBatch(bookItem)
        assertEquals(200, r1.response.status)
        assertEquals("OK", resultCode(r1, uuid))
        assertEquals(1, count("book", "client_uuid = ?", uuid))
        val seq1 = syncSeq("book", bookId(uuid))
        val jobs1 = exportJobs(uuid)          // BOOK 신규 → "시작" job 1개
        assertEquals(1, jobs1.size, "신규 책 생성은 export_job 1개")

        // 완전히 같은 항목(같은 clientUpdatedAt) 재전송
        val r2 = postBatch(bookItem)
        assertEquals("OK", resultCode(r2, uuid), "동일 ts 재전송도 OK(SKIPPED 아님) — 멱등")
        assertEquals("멱등책", colOf("book", "title", uuid))
        assertEquals("저자", colOf("book", "author", uuid))
        assertEquals(1, count("book", "client_uuid = ?", uuid), "행이 늘지 않는다")
        assertEquals(seq1, syncSeq("book", bookId(uuid)), "동일 ts no-op: sync_seq 불변(재발급 낭비 금지)")
        assertEquals(jobs1.size, exportJobs(uuid).size, "동일 ts no-op: export_job 미추가")
    }

    @Test
    fun `더 오래된 clientUpdatedAt 쓰기는 SKIPPED_STALE 이고 DB 는 불변 current 는 서버값을 돌려준다`() {
        val uuid = UUID.randomUUID()
        postBatch(item("BOOK", uuid, cua(10), mapOf("title" to "서버최신", "author" to null)))
        val seqBefore = syncSeq("book", bookId(uuid))

        // strictly older(cua 5 < 10) 로 다른 제목 후송
        val stale = postBatch(item("BOOK", uuid, cua(5), mapOf("title" to "지각쓰기", "author" to null)))
        val res = resultOf(stale, uuid)

        assertEquals("SKIPPED_STALE", res["result"])
        assertEquals("서버최신", colOf("book", "title", uuid), "stale 쓰기는 DB 를 바꾸지 않는다")
        assertEquals(seqBefore, syncSeq("book", bookId(uuid)), "stale 은 sync_seq 재발급 없음")
        val current = res["current"]
        assertNotNull(current, "SKIPPED_STALE 은 현재 서버 상태(current)를 반환해야 한다")
        @Suppress("UNCHECKED_CAST")
        assertEquals("서버최신", (current as Map<String, Any?>)["title"], "current 는 서버 현재값(title) 반영")
    }

    @Test
    fun `동일 clientUpdatedAt 재전송은 stale 이 아니라 적용(멱등) 이다`() {
        val uuid = UUID.randomUUID()
        postBatch(item("BOOK", uuid, cua(3), mapOf("title" to "처음", "author" to null)))
        // 같은 ts, 같은 값 → no-op OK (strictly older 만 SKIPPED)
        val again = postBatch(item("BOOK", uuid, cua(3), mapOf("title" to "처음", "author" to null)))
        assertEquals("OK", resultCode(again, uuid))
    }

    @Test
    fun `더 새로운 clientUpdatedAt 쓰기는 적용되고 sync_seq 가 재발급된다`() {
        val uuid = UUID.randomUUID()
        postBatch(item("BOOK", uuid, cua(1), mapOf("title" to "v1", "author" to null)))
        val seq1 = syncSeq("book", bookId(uuid))

        val newer = postBatch(item("BOOK", uuid, cua(2), mapOf("title" to "v2", "author" to null)))
        assertEquals("OK", resultCode(newer, uuid))
        assertEquals("v2", colOf("book", "title", uuid))
        assertTrue(syncSeq("book", bookId(uuid)) > seq1, "동기화 대상 필드 변경 → sync_seq 재발급")
    }
}
