package com.readlog.sync

import com.readlog.support.PostgresTestBase
import tools.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * sync blind 테스트 공용 베이스 (phase-03).
 *
 * ★ @Transactional 을 **의도적으로 붙이지 않는다** — 이 경로는 실제 커밋 경계가 계약의 일부다:
 *   · DEFERRABLE position 제약은 **커밋 시점**에만 검사된다(그룹 reorder 통과/GROUP_FAILED 판정).
 *   · `pg_advisory_xact_lock`(D3-1 동시 재전송 방어)은 **트랜잭션 종료 시** 해제된다.
 *   테스트를 롤백 트랜잭션으로 감싸면 서비스의 TransactionTemplate(REQUIRED)이 거기에 합류해
 *   커밋이 발생하지 않아 위 두 계약을 검증할 수 없다. 따라서 **실 커밋 + 데이터 격리**로 간다.
 *
 * 격리 전략: 각 테스트는 자기 데이터만 만든다(client_uuid = UUID.randomUUID()). 커밋된 다른
 *   테스트 데이터와 섞이지 않도록 — 상태 assert 는 client_uuid/book_id 로 필터하고, 전역 조회인
 *   pull 은 각 테스트가 자기 쓰기 직전의 maxSeq(baseline 커서)를 잡아 그보다 큰 seq 만 본다.
 *
 * @AutoConfigureMockMvc 는 reading 베이스와 동일하므로 컨텍스트 캐시를 공유한다.
 */
@AutoConfigureMockMvc
abstract class SyncTestBase : PostgresTestBase() {

    @Autowired
    protected lateinit var mockMvc: MockMvc

    @Autowired
    protected lateinit var objectMapper: ObjectMapper

    protected val BATCH = "/api/v1/sync/batch"
    protected val PULL = "/api/v1/sync"

    // ── 클라 시계(LWW 기준) 생성 — jdbc 시드(now())보다 항상 미래라 stale 오판 방지 ──
    private val cuaBase: OffsetDateTime = OffsetDateTime.of(2030, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHours(9))

    /** 단조 증가 clientUpdatedAt ISO 문자열. seq 가 클수록 나중(LWW 신규). */
    protected fun cua(seq: Long): String = cuaBase.plusSeconds(seq).toString()

    protected fun cuaAt(seq: Long): OffsetDateTime = cuaBase.plusSeconds(seq)

    // ── 요청 조립 ──

    /** 한 batch 항목. payload 에서 키를 **생략하면 필드 부재**(예: completedAt 누락 케이스). */
    protected fun item(
        entity: String,
        clientUuid: UUID,
        clientUpdatedAt: String,
        payload: Map<String, Any?>,
    ): Map<String, Any?> = mapOf(
        "entity" to entity,
        "clientUuid" to clientUuid.toString(),
        "clientUpdatedAt" to clientUpdatedAt,
        "payload" to payload,
    )

    protected fun postBatch(vararg items: Map<String, Any?>): MvcResult {
        val json = objectMapper.writeValueAsString(mapOf("items" to items.toList()))
        return postBatchRaw(json)
    }

    protected fun postBatchRaw(json: String): MvcResult =
        mockMvc.perform(post(BATCH).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn()

    // ── 응답 파싱 (계약: 200 + {results:[{clientUuid, result, code?, current?}]} 요청 순서) ──

    @Suppress("UNCHECKED_CAST")
    protected fun resultsOf(res: MvcResult): List<Map<String, Any?>> {
        val body = objectMapper.readValue(res.response.contentAsString, Map::class.java)
        return body["results"] as List<Map<String, Any?>>
    }

    protected fun resultOf(res: MvcResult, uuid: UUID): Map<String, Any?> =
        resultsOf(res).first { it["clientUuid"] == uuid.toString() }

    protected fun resultCode(res: MvcResult, uuid: UUID): String? =
        resultOf(res, uuid)["result"] as String?

    protected fun errorCode(res: MvcResult): String? {
        val body = objectMapper.readValue(res.response.contentAsString, Map::class.java)
        return body["code"] as String?
    }

    // ── pull ──

    @Suppress("UNCHECKED_CAST")
    protected fun pull(afterSeq: Long): Map<String, Any?> {
        val res = mockMvc.perform(get(PULL).param("afterSeq", afterSeq.toString())).andReturn()
        return objectMapper.readValue(res.response.contentAsString, Map::class.java) as Map<String, Any?>
    }

    protected fun maxSeq(pullBody: Map<String, Any?>): Long = (pullBody["maxSeq"] as Number).toLong()

    /** 현재 전역 max sync_seq — pull 격리용 baseline 커서(이후 내 쓰기만 seq > baseline). */
    protected fun currentCursor(): Long = maxSeq(pull(0))

    @Suppress("UNCHECKED_CAST")
    protected fun entities(pullBody: Map<String, Any?>, key: String): List<Map<String, Any?>> =
        (pullBody[key] as List<Map<String, Any?>>?) ?: emptyList()

    protected fun pullHas(pullBody: Map<String, Any?>, key: String, uuid: UUID): Boolean =
        entities(pullBody, key).any { it["clientUuid"] == uuid.toString() }

    protected fun pullEntity(pullBody: Map<String, Any?>, key: String, uuid: UUID): Map<String, Any?>? =
        entities(pullBody, key).firstOrNull { it["clientUuid"] == uuid.toString() }

    // ── DB 상태 직접 조회 (client_uuid / book_id 격리) ──

    protected fun bookId(uuid: UUID): Long =
        jdbc.queryForObject("SELECT id FROM book WHERE client_uuid = ?", Long::class.java, uuid)!!

    /** export_job commit_message 목록(생성 순) — 특정 책 한정. */
    protected fun exportJobs(bookUuid: UUID): List<String> =
        jdbc.queryForList(
            "SELECT commit_message FROM export_job WHERE book_id = ? ORDER BY id",
            String::class.java, bookId(bookUuid),
        ).filterNotNull()

    protected fun rowExists(table: String, uuid: UUID): Boolean =
        count(table, "client_uuid = ?", uuid) > 0

    /** 단일 nullable 컬럼 값(행 존재 전제). null 이면 컬럼이 NULL. */
    protected fun colOf(table: String, column: String, uuid: UUID): Any? =
        jdbc.queryForList("SELECT $column AS v FROM $table WHERE client_uuid = ?", uuid)
            .firstOrNull()?.get("v")

    protected fun chapterPosition(uuid: UUID): Int =
        jdbc.queryForObject("SELECT position FROM chapter WHERE client_uuid = ?", Int::class.java, uuid)!!

    protected fun entryCompletedAt(uuid: UUID): OffsetDateTime? =
        jdbc.query(
            "SELECT completed_at FROM entry WHERE client_uuid = ?",
            { rs, _ -> rs.getObject(1, OffsetDateTime::class.java) }, uuid,
        ).firstOrNull()

    // ── 시드 헬퍼 (sync 경로 우회 — export_job 을 만들지 않는 직접 INSERT) ──

    /** 완성 상태 entry 직접 INSERT (base insertEntry 는 completed_at 미설정 → V2 CHECK 회피용). */
    protected fun seedCompletedEntry(
        chapterId: Long,
        oneLine: String,
        completedAt: OffsetDateTime,
        uuid: UUID = UUID.randomUUID(),
    ): Long = jdbc.queryForObject(
        "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
            "VALUES (?, ?, ?, ?, now()) RETURNING id",
        Long::class.java, uuid, chapterId, oneLine, completedAt,
    )!!
}
