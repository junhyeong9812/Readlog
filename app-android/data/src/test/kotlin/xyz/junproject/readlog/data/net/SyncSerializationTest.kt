package xyz.junproject.readlog.data.net

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.junproject.readlog.data.support.Fixtures
import xyz.junproject.readlog.domain.BookPayload
import xyz.junproject.readlog.domain.ChapterPayload
import xyz.junproject.readlog.domain.EntryPayload
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.domain.FragmentPayload
import xyz.junproject.readlog.domain.ItemResultCode
import xyz.junproject.readlog.domain.OutboxItem
import xyz.junproject.readlog.domain.SyncEntityType
import kotlinx.serialization.json.Json
import java.time.Instant

/**
 * 직렬화 계약(net/) blind 테스트 — 공유 fixture 를 정본으로 요청 직렬화·응답 역직렬화·미지 enum 내성을 검증.
 *
 * 계약 결정(spec §6 "unknown enum 내성 — FAILED 처리 또는 명시 실패"):
 *   → **FAILED(유지·재시도) 로 처리**한다. 근거: (a) 미지 result 는 도메인 불변식 위반이 아니라
 *   서버 전방호환 신호이며 (b) 유지는 멱등 재전송으로 안전(서버 no-op), (c) 조용한 삭제/적용이 아니라
 *   "안전측 유지"라 도메인의 anti-silent-fallback 취지와도 상충하지 않는다. (구현자 전제 N6 — 사용자 확인)
 *
 * ── 구현자 전제(net/ 시그니처) ──
 *  N1) object ReadlogJson { val json: Json }  // ignoreUnknownKeys=true, coerceInputValues=true,
 *                                              // encodeDefaults=false, explicitNulls=true
 *  N2) @Serializable data class SyncBatchRequestDto(val items: List<SyncItemDto>)
 *      @Serializable data class SyncItemDto(val entity: String, val clientUuid: String,
 *                                           val clientUpdatedAt: String, val payload: JsonObject)
 *  N3) @Serializable data class SyncBatchResponseDto(val results: List<SyncItemResultDto>)
 *      @Serializable data class SyncItemResultDto(val clientUuid: String, val result: SyncResultDto,
 *                                                 val code: String? = null, val current: JsonObject? = null)
 *      enum class SyncResultDto { OK, SKIPPED_STALE, GROUP_FAILED, FAILED, UNKNOWN }  // UNKNOWN=coerce 기본
 *  N4) object SyncDtoMapper {
 *        fun toRequest(items: List<OutboxItem>): SyncBatchRequestDto
 *        fun toItemResults(dto: SyncBatchResponseDto): List<ItemResult>   // UNKNOWN→ItemResultCode.FAILED
 *      }
 *  N5) Instant 직렬화 = UTC ISO-8601('Z', Instant.toString()). 요청 payload 의 nullable 필드는 명시 null.
 */
class SyncSerializationTest {

    private val json: Json = ReadlogJson.json

    /** [시그니처 정합 — R3] toItemResults 는 이제 claim 의 uuid→EntityType 매핑을 받는다.
     *  fixture 항목 종류(요청 fixture 와 동일): 1111=BOOK, 2222=CHAPTER, 3333=FRAGMENT, 4444=ENTRY. */
    private val fixtureTypes: Map<String, SyncEntityType> = mapOf(
        "11111111-1111-1111-1111-111111111111" to SyncEntityType.BOOK,
        "22222222-2222-2222-2222-222222222222" to SyncEntityType.CHAPTER,
        "33333333-3333-3333-3333-333333333333" to SyncEntityType.FRAGMENT,
        "44444444-4444-4444-4444-444444444444" to SyncEntityType.ENTRY,
    )

    /** fixture 요청과 동일한 도메인 outbox 항목(요청 직렬화 입력). */
    private fun requestOutbox(): List<OutboxItem> = listOf(
        OutboxItem(
            clientUuid = "11111111-1111-1111-1111-111111111111",
            revision = 1L,
            clientUpdatedAt = Instant.parse("2030-01-01T00:00:01Z"),
            payload = BookPayload(title = "픽스처책", author = "저자"),
        ),
        OutboxItem(
            clientUuid = "22222222-2222-2222-2222-222222222222",
            revision = 1L,
            clientUpdatedAt = Instant.parse("2030-01-01T00:00:02Z"),
            payload = ChapterPayload(
                bookClientUuid = "11111111-1111-1111-1111-111111111111",
                parentClientUuid = null,
                position = 0,
                title = "1장",
            ),
        ),
        OutboxItem(
            clientUuid = "33333333-3333-3333-3333-333333333333",
            revision = 1L,
            clientUpdatedAt = Instant.parse("2030-01-01T00:00:03Z"),
            payload = FragmentPayload(
                chapterClientUuid = "22222222-2222-2222-2222-222222222222",
                location = "p.12",
                kind = FragmentKind.THOUGHT,
                memo = "메모",
                deletedAt = null,
            ),
        ),
        OutboxItem(
            clientUuid = "44444444-4444-4444-4444-444444444444",
            revision = 1L,
            clientUpdatedAt = Instant.parse("2030-01-01T00:00:04Z"),
            payload = EntryPayload(
                chapterClientUuid = "22222222-2222-2222-2222-222222222222",
                summary = "요약",
                refined = "정제",
                oneLine = "한줄",
                completedAt = Instant.parse("2030-01-01T00:00:04Z"),
            ),
        ),
    )

    @Test
    fun `요청 직렬화가 공유 fixture 요청과 JSON 동등하다`() {
        val dto = SyncDtoMapper.toRequest(requestOutbox())
        val serialized = json.encodeToString(dto)
        // 순서·공백 무관 의미 비교(JsonObject 는 맵 동등, JsonArray 는 순서 유지).
        assertEquals(
            Fixtures.element(Fixtures.BATCH_REQUEST),
            Json.parseToJsonElement(serialized),
        )
    }

    @Test
    fun `batch 응답 fixture 역직렬화가 도메인 ItemResult 와 일치한다`() {
        val dto = json.decodeFromString<SyncBatchResponseDto>(Fixtures.text(Fixtures.BATCH_RESPONSE))
        val results = SyncDtoMapper.toItemResults(dto, fixtureTypes)

        val byUuid = results.associateBy { it.clientUuid }
        assertEquals(4, results.size)

        // OK
        assertEquals(ItemResultCode.OK, byUuid["11111111-1111-1111-1111-111111111111"]!!.result)

        // SKIPPED_STALE + current(서버 현재 스냅샷) — current 가 도메인 ServerSnapshot 으로 매핑되어야 한다.
        val stale = byUuid["22222222-2222-2222-2222-222222222222"]!!
        assertEquals(ItemResultCode.SKIPPED_STALE, stale.result)
        val current = stale.current
        assertTrue("SKIPPED_STALE 은 current 를 실어야 한다", current != null)
        assertEquals("22222222-2222-2222-2222-222222222222", current!!.clientUuid)
        assertEquals(Instant.parse("2030-01-01T15:00:00Z"), current.clientUpdatedAt) // 2030-01-02T00:00:00+09:00

        // GROUP_FAILED + code
        val group = byUuid["33333333-3333-3333-3333-333333333333"]!!
        assertEquals(ItemResultCode.GROUP_FAILED, group.result)
        assertEquals("GROUP_FAILED", group.code)

        // FAILED + code
        val failed = byUuid["44444444-4444-4444-4444-444444444444"]!!
        assertEquals(ItemResultCode.FAILED, failed.result)
        assertEquals("SYNC_REF_NOT_FOUND", failed.code)
    }

    @Test
    fun `OK·SKIPPED_STALE 항목은 code 가 없어도 역직렬화된다(필드 가감 내성)`() {
        val dto = json.decodeFromString<SyncBatchResponseDto>(Fixtures.text(Fixtures.BATCH_RESPONSE))
        val ok = dto.results.first { it.clientUuid == "11111111-1111-1111-1111-111111111111" }
        assertNull(ok.code)
        assertNull(ok.current)
    }

    @Test
    fun `미지 result enum 과 미지 필드는 FAILED(유지) 로 흡수한다`() {
        // 미지 result "TEAPOT_BREWING" + 미지 필드 "serverNote" 를 포함한 응답.
        val dto = json.decodeFromString<SyncBatchResponseDto>(Fixtures.text(Fixtures.BATCH_RESPONSE_UNKNOWN))
        val results = SyncDtoMapper.toItemResults(dto, fixtureTypes)

        val unknown = results.first { it.clientUuid == "44444444-4444-4444-4444-444444444444" }
        // 계약 결정 N6: 미지 result → FAILED 의미(유지·재시도). 조용한 제거/적용 금지.
        assertEquals(ItemResultCode.FAILED, unknown.result)
    }
}
