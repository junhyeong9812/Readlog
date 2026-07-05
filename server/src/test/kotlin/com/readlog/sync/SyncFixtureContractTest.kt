package com.readlog.sync

import com.readlog.sync.dto.SyncBatchRequest
import com.readlog.sync.dto.SyncBatchResponse
import com.readlog.sync.dto.SyncEntity
import com.readlog.sync.dto.SyncPullResponse
import com.readlog.sync.dto.SyncResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * 공유 계약 fixture(C-4) ↔ 서버 sync DTO 정합 (definition §6 C-4).
 *
 * `server/src/test/resources/sync-fixtures/` 의 json 은 서버·앱 양쪽이 소비하는 **단일 출처**다.
 * 이 테스트는 서버 쪽 소비로, 각 fixture 를 서버의 실제 요청/응답 DTO 로 역직렬화해 shape 가
 * 서버 계약과 어긋나지 않음을 고정한다(앱 :data 테스트는 같은 파일을 클라 DTO 로 소비).
 *
 * ※ 추가 검증 전용 — 서버 로직·기존 assert 를 건드리지 않는다(승인된 예외 C-4). 서버 configured
 *   ObjectMapper(JavaTime·UUID) 를 재사용하려 SyncTestBase 를 상속한다.
 */
class SyncFixtureContractTest : SyncTestBase() {

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/sync-fixtures/$name")) {
            "fixture not found on classpath: /sync-fixtures/$name"
        }.bufferedReader().use { it.readText() }

    @Test
    fun `batch-request fixture 는 서버 SyncBatchRequest 계약과 정합한다`() {
        val req = objectMapper.readValue(fixture("batch-request.json"), SyncBatchRequest::class.java)

        assertEquals(4, req.items.size)
        assertEquals(
            listOf(SyncEntity.BOOK, SyncEntity.CHAPTER, SyncEntity.FRAGMENT, SyncEntity.ENTRY),
            req.items.map { it.entity },
        )
        val book = req.items[0]
        assertEquals("11111111-1111-1111-1111-111111111111", book.clientUuid.toString())
        assertEquals("픽스처책", book.payload["title"])
        // chapter 참조 필드가 payload 로 실린다(관계는 client_uuid 표현).
        assertEquals(
            "11111111-1111-1111-1111-111111111111",
            req.items[1].payload["bookClientUuid"],
        )
    }

    @Test
    fun `batch-response fixture 는 서버 SyncBatchResponse 계약과 정합한다`() {
        val res = objectMapper.readValue(fixture("batch-response.json"), SyncBatchResponse::class.java)

        assertEquals(4, res.results.size)
        assertEquals(
            listOf(SyncResult.OK, SyncResult.SKIPPED_STALE, SyncResult.GROUP_FAILED, SyncResult.FAILED),
            res.results.map { it.result },
        )
        // OK 항목은 code·current 부재.
        assertNull(res.results[0].code)
        assertNull(res.results[0].current)
        // SKIPPED_STALE 는 서버 현재 스냅샷(current)을 싣는다.
        assertNotNull(res.results[1].current)
        // FAILED 항목은 실패 code 를 싣는다.
        assertEquals("SYNC_REF_NOT_FOUND", res.results[3].code)
    }

    @Test
    fun `pull-response fixture 는 서버 SyncPullResponse 계약과 정합한다`() {
        val pull = objectMapper.readValue(fixture("pull-response.json"), SyncPullResponse::class.java)

        assertEquals(1, pull.books.size)
        assertEquals(2, pull.chapters.size)
        assertEquals(2, pull.fragments.size)
        assertEquals(1, pull.entries.size)
        assertEquals(106L, pull.maxSeq)
        // 삭제 조각은 deletedAt 을 실어 보낸다(soft delete 미러).
        assertNotNull(pull.fragments.first { it.clientUuid.toString() == "3d3d3d3d-3d3d-3d3d-3d3d-3d3d3d3d3d3d" }.deletedAt)
    }

    /**
     * 직렬화 **방향** 대조(R10 — 추가 검증만): 서버 DTO → JSON 이 fixture 와 같은 구조(필드 집합)를 낸다.
     * 위 테스트들이 fixture → DTO(역직렬화 소비)를 고정한다면, 이 테스트는 DTO → JSON(생산)이 fixture
     * shape 에서 벗어나지 않음을 고정한다(양방향 계약 잠금). 값이 아닌 **키 구조**만 대조해 날짜 표기 등
     * 포매팅 차이에 견고하다.
     */
    @Suppress("UNCHECKED_CAST")
    @Test
    fun `서버 DTO 를 직렬화하면 pull-response fixture 구조와 일치한다`() {
        val pull = objectMapper.readValue(fixture("pull-response.json"), SyncPullResponse::class.java)
        val reserialized = objectMapper.writeValueAsString(pull)

        // 왕복 안정: DTO→JSON→DTO 가 핵심 값을 보존.
        val roundTripped = objectMapper.readValue(reserialized, SyncPullResponse::class.java)
        assertEquals(pull.maxSeq, roundTripped.maxSeq)
        assertEquals(pull.books.size, roundTripped.books.size)

        val fixtureMap = objectMapper.readValue(fixture("pull-response.json"), Map::class.java) as Map<String, Any?>
        val reMap = objectMapper.readValue(reserialized, Map::class.java) as Map<String, Any?>
        // top-level 키(books·chapters·fragments·entries·maxSeq) 동일.
        assertEquals(fixtureMap.keys, reMap.keys)
        // book·chapter·fragment·entry 각 첫 항목의 필드 키 집합 동일(DTO 생산이 fixture shape 를 이탈하지 않음).
        for (key in listOf("books", "chapters", "fragments", "entries")) {
            val fFirst = (fixtureMap[key] as List<Map<String, Any?>>).first()
            val rFirst = (reMap[key] as List<Map<String, Any?>>).first()
            assertEquals(fFirst.keys, rFirst.keys, "$key[0] 필드 키 집합")
        }
    }
}
