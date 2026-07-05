package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * one_line 정규화 · completed_at 최초-완성 1회성 (definition §2·§4 · spec D3-4·D3-5).
 *
 * - one_line = NULLIF(trim(...)) — 공백만이면 NULL 저장(미완성).
 * - 최초 완성(DB completed_at NULL & one_line NULL→값)만 payload.completedAt 필수·저장.
 *   누락 시 COMPLETED_AT_REQUIRED 실패.
 * - 미완성 write 는 completed_at 컬럼을 절대 쓰지 않는다(NULL 고정).
 * - 재완성(취소 후)은 payload.completedAt 을 무시하고 원 시각을 유지(set-once).
 */
class SyncEntryNormalizationTest : SyncTestBase() {

    /** book→chapter 시드(sync 경로 우회). 반환 = chapter client_uuid(entry 참조용). */
    private fun seedChapter(): UUID {
        val bookUuid = UUID.randomUUID()
        val bookId = insertBook(uuid = bookUuid, title = "정규화책")
        val chUuid = UUID.randomUUID()
        insertChapter(bookId = bookId, uuid = chUuid)
        return chUuid
    }

    @Test
    fun `공백만인 one_line 은 NULL 로 정규화되어 미완성으로 저장된다`() {
        val ch = seedChapter()
        val entry = UUID.randomUUID()
        val res = postBatch(
            item("ENTRY", entry, cua(1), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "   ")),
        )
        assertEquals("OK", resultCode(res, entry))
        assertNull(colOf("entry", "one_line", entry), "공백 one_line → NULLIF 로 NULL 저장")
        assertNull(entryCompletedAt(entry), "미완성이므로 completed_at 도 NULL")
    }

    @Test
    fun `최초 완성 시 payload completedAt 이 그대로 저장된다`() {
        val ch = seedChapter()
        val entry = UUID.randomUUID()
        val completed = cuaAt(100)
        val res = postBatch(
            item(
                "ENTRY", entry, cua(1),
                mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "한 문장 압축", "completedAt" to completed.toString()),
            ),
        )
        assertEquals("OK", resultCode(res, entry))
        assertEquals("한 문장 압축", colOf("entry", "one_line", entry))
        assertEquals(completed.toInstant(), entryCompletedAt(entry)!!.toInstant(), "최초 완성: payload.completedAt 저장")
    }

    @Test
    fun `최초 완성인데 completedAt 이 없으면 COMPLETED_AT_REQUIRED 로 실패하고 DB 는 불변이다`() {
        val ch = seedChapter()
        val entry = UUID.randomUUID()
        // completedAt 키 자체를 생략
        val res = postBatch(
            item("ENTRY", entry, cua(1), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "완성인데누락")),
        )
        assertEquals(200, res.response.status, "항목 실패는 배치 200(항목 결과로 표현)")
        val r = resultOf(res, entry)
        assertEquals("FAILED", r["result"])
        assertEquals("COMPLETED_AT_REQUIRED", r["code"])
        // 행이 만들어졌더라도 완성으로 확정되면 안 됨: one_line/completed_at 미확정
        assertNull(colOf("entry", "one_line", entry), "실패한 최초 완성은 one_line 을 확정하지 않는다")
    }

    @Test
    fun `미완성 신규 write 는 payload 에 completedAt 이 있어도 저장하지 않는다`() {
        val ch = seedChapter()
        val entry = UUID.randomUUID()
        // oneLine 없음(미완성) + completedAt 임의 과거값 → 고착 차단
        val res = postBatch(
            item(
                "ENTRY", entry, cua(1),
                mapOf("chapterClientUuid" to ch.toString(), "summary" to "정리만", "completedAt" to cuaAt(50).toString()),
            ),
        )
        assertEquals("OK", resultCode(res, entry))
        assertNull(entryCompletedAt(entry), "미완성 write 는 completed_at 을 쓰지 않는다(NULL 고정)")
    }

    @Test
    fun `취소 후 재완성 시 다른 completedAt 을 보내도 원 완성 시각이 유지된다`() {
        val ch = seedChapter()
        val entry = UUID.randomUUID()
        val first = cuaAt(200)

        // 1) 최초 완성
        postBatch(
            item("ENTRY", entry, cua(1), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "1차완성", "completedAt" to first.toString())),
        )
        assertEquals(first.toInstant(), entryCompletedAt(entry)!!.toInstant())

        // 2) 완성 취소(one_line 제거) — completed_at 은 set-once 라 유지
        postBatch(
            item("ENTRY", entry, cua(2), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to null)),
        )
        assertNull(colOf("entry", "one_line", entry), "취소로 one_line 은 NULL")
        assertEquals(first.toInstant(), entryCompletedAt(entry)!!.toInstant(), "취소해도 completed_at 은 유지")

        // 3) 재완성 — 다른 completedAt 을 보내지만 무시되어야 함
        postBatch(
            item("ENTRY", entry, cua(3), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to "2차완성", "completedAt" to cuaAt(999).toString())),
        )
        assertEquals("2차완성", colOf("entry", "one_line", entry))
        assertEquals(first.toInstant(), entryCompletedAt(entry)!!.toInstant(), "재완성은 payload.completedAt 무시 — 원 시각 유지")
    }
}
