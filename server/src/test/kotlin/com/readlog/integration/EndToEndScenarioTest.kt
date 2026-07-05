package com.readlog.integration

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * T2 통합 acceptance E2E (master-plan §3) — **소비자(HTTP) 관점** 한 시나리오를 끝까지 관통한다.
 *
 * 흐름: 책 생성 → 목차 3단 트리 + 2장 일괄 등록 → 1.1.1 에 조각 3개(생각/감정/감각) →
 *   1.1.1 entry 3단 완성(summary→refined→oneLine 순차 batch) → 전체 pull(afterSeq=0) 재구성 →
 *   1.1 챕터 롤업 조회 → /stats(완성 1·streak 1) → export_job 기록 확인.
 *
 * 계약 경계(의도적 제약): **쓰기는 전부 POST /api/v1/sync/batch, 읽기는 GET pull·/books/{id}·
 *   /chapters/{id}·/stats 만** 쓴다(내부 서비스 직접 호출 금지). export_job 만 관측용으로 jdbc 확인.
 *
 * ★ @Transactional 인 이유: /stats 는 **전역 집계**라 다른(비-@Transactional) sync 테스트가 커밋한
 *   완성 entry 와 섞인다 → 결정성 확보를 위해 StatsApiTest 처럼 같은 tx 안에서 `DELETE FROM entry`(롤백)로
 *   baseline 을 비우고 내 데이터만으로 assert 한다. 이 시나리오는 전부 성공 경로(그룹 실패·deferred 위반·
 *   동시성 없음)라 SyncService 의 TransactionTemplate(REQUIRED, 참여형)이 테스트 tx 에 합류해도 안전하다
 *   — 읽기(pull·조회 컨트롤러도 참여형)는 uncommitted 쓰기를 그대로 본다.
 *
 * ENTRY 는 **전체 치환** upsert(summary/refined/oneLine 를 payload 그대로 덮어씀 — merge 아님)라
 *   3단 완성은 매 batch 가 앞 단계 필드를 함께 실어 누적한다(§ entry 단계).
 */
@AutoConfigureMockMvc
@Transactional
class EndToEndScenarioTest : PostgresTestBase() {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    private val BATCH = "/api/v1/sync/batch"
    private val PULL = "/api/v1/sync"
    private val kst: ZoneId = ZoneId.of("Asia/Seoul")

    // 클라 시계(LWW 기준) — 단조 증가. seq 가 클수록 나중.
    private val cuaBase: OffsetDateTime = OffsetDateTime.of(2030, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHours(9))
    private fun cua(seq: Long): String = cuaBase.plusSeconds(seq).toString()

    private fun item(entity: String, clientUuid: UUID, clientUpdatedAt: String, payload: Map<String, Any?>) =
        mapOf("entity" to entity, "clientUuid" to clientUuid.toString(), "clientUpdatedAt" to clientUpdatedAt, "payload" to payload)

    private fun postBatch(vararg items: Map<String, Any?>): MvcResult {
        val json = objectMapper.writeValueAsString(mapOf("items" to items.toList()))
        return mockMvc.perform(post(BATCH).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn()
    }

    @Suppress("UNCHECKED_CAST")
    private fun resultCode(res: MvcResult, uuid: UUID): String? {
        val body = objectMapper.readValue(res.response.contentAsString, Map::class.java)
        val results = body["results"] as List<Map<String, Any?>>
        return results.first { it["clientUuid"] == uuid.toString() }["result"] as String?
    }

    @Suppress("UNCHECKED_CAST")
    private fun pull(afterSeq: Long): Map<String, Any?> {
        val res = mockMvc.perform(get(PULL).param("afterSeq", afterSeq.toString())).andReturn()
        return objectMapper.readValue(res.response.contentAsString, Map::class.java) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun entities(pull: Map<String, Any?>, key: String): List<Map<String, Any?>> =
        (pull[key] as List<Map<String, Any?>>?) ?: emptyList()

    private fun pullEntity(pull: Map<String, Any?>, key: String, uuid: UUID): Map<String, Any?>? =
        entities(pull, key).firstOrNull { it["clientUuid"] == uuid.toString() }

    private fun dbId(table: String, uuid: UUID): Long =
        jdbc.queryForObject("SELECT id FROM $table WHERE client_uuid = ?", Long::class.java, uuid)!!

    /** export_job commit_message 목록(생성 순) — 특정 책 한정. */
    private fun exportJobs(bookUuid: UUID): List<String> =
        jdbc.queryForList(
            "SELECT commit_message FROM export_job WHERE book_id = ? ORDER BY id",
            String::class.java, dbId("book", bookUuid),
        ).filterNotNull()

    @Test
    fun `책 생성부터 완성·조회·통계·export 기록까지 소비자 관점으로 관통한다`() {
        // /stats 결정성: 전역 집계라 다른 커밋 테스트의 완성 entry 를 지운 baseline 에서 내 것만 센다(같은 tx, 롤백).
        jdbc.update("DELETE FROM entry")

        val book = UUID.randomUUID()
        val ch1 = UUID.randomUUID(); val ch1_1 = UUID.randomUUID(); val ch1_1_1 = UUID.randomUUID(); val ch2 = UUID.randomUUID()
        val fThought = UUID.randomUUID(); val fFeeling = UUID.randomUUID(); val fSense = UUID.randomUUID()
        val entry = UUID.randomUUID()
        val oneLineText = "한 문장으로 압축된 삶"
        val title = "통합시나리오책"
        val completedAt = LocalDate.now(kst).atTime(12, 0).atZone(kst).toOffsetDateTime()  // 오늘 정오 KST → streak 1

        // ── 1) 책 생성 (POST batch) ──
        val bRes = postBatch(item("BOOK", book, cua(1), mapOf("title" to title, "author" to "저자")))
        assertEquals("OK", resultCode(bRes, book))

        // ── 2) 목차 일괄 등록: 3단 트리(1장>1.1>1.1.1) + 2장 — 부모 우선·연속 같은-책 CHAPTER = 그룹 단일 tx ──
        val tocRes = postBatch(
            item("CHAPTER", ch1, cua(2), mapOf("bookClientUuid" to book.toString(), "position" to 1, "title" to "1장")),
            item("CHAPTER", ch1_1, cua(2), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to ch1.toString(), "position" to 1, "title" to "1.1")),
            item("CHAPTER", ch1_1_1, cua(2), mapOf("bookClientUuid" to book.toString(), "parentClientUuid" to ch1_1.toString(), "position" to 1, "title" to "1.1.1")),
            item("CHAPTER", ch2, cua(2), mapOf("bookClientUuid" to book.toString(), "position" to 2, "title" to "2장")),
        )
        listOf(ch1, ch1_1, ch1_1_1, ch2).forEach { assertEquals("OK", resultCode(tocRes, it), "목차 $it 등록 OK") }

        // ── 3) 1.1.1 에 조각 3개(생각/감정/감각) ──
        val fRes = postBatch(
            item("FRAGMENT", fThought, cua(3), mapOf("chapterClientUuid" to ch1_1_1.toString(), "kind" to "THOUGHT", "memo" to "생각 조각")),
            item("FRAGMENT", fFeeling, cua(3), mapOf("chapterClientUuid" to ch1_1_1.toString(), "kind" to "FEELING", "memo" to "감정 조각")),
            item("FRAGMENT", fSense, cua(3), mapOf("chapterClientUuid" to ch1_1_1.toString(), "kind" to "SENSE", "memo" to "감각 조각")),
        )
        listOf(fThought, fFeeling, fSense).forEach { assertEquals("OK", resultCode(fRes, it), "조각 $it OK") }

        // ── 4) 1.1.1 entry 3단 완성: summary → +refined → +oneLine(완성 전이). 전체 치환이라 앞 단계 필드 누적. ──
        val s1 = postBatch(item("ENTRY", entry, cua(10), mapOf("chapterClientUuid" to ch1_1_1.toString(), "summary" to "1단 요약")))
        assertEquals("OK", resultCode(s1, entry))
        val s2 = postBatch(item("ENTRY", entry, cua(11), mapOf("chapterClientUuid" to ch1_1_1.toString(), "summary" to "1단 요약", "refined" to "2단 다듬기")))
        assertEquals("OK", resultCode(s2, entry))
        val s3 = postBatch(item("ENTRY", entry, cua(12), mapOf(
            "chapterClientUuid" to ch1_1_1.toString(),
            "summary" to "1단 요약", "refined" to "2단 다듬기", "oneLine" to oneLineText,
            "completedAt" to completedAt.toString(),
        )))
        assertEquals("OK", resultCode(s3, entry), "완성 전이 OK(completedAt 동봉)")

        // ── 5) 전체 pull(afterSeq=0)로 재구성 검증 — 내 uuid 로 필터 ──
        val snap = pull(0)
        val bookRow = pullEntity(snap, "books", book)
        assertNotNull(bookRow, "pull 에 책 재구성")
        assertEquals(title, bookRow!!["title"])
        // 4 챕터 + 부모 관계 재구성
        assertEquals(book.toString(), pullEntity(snap, "chapters", ch1)!!["bookClientUuid"])
        assertEquals(ch1.toString(), pullEntity(snap, "chapters", ch1_1)!!["parentClientUuid"], "1.1 부모=1장")
        assertEquals(ch1_1.toString(), pullEntity(snap, "chapters", ch1_1_1)!!["parentClientUuid"], "1.1.1 부모=1.1")
        assertEquals(2, pullEntity(snap, "chapters", ch2)!!["position"], "2장 position")
        // 조각 3개 재구성(1.1.1 소속)
        listOf(fThought, fFeeling, fSense).forEach {
            assertEquals(ch1_1_1.toString(), pullEntity(snap, "fragments", it)!!["chapterClientUuid"], "조각 $it 소속=1.1.1")
        }
        // entry 3단 필드 + 완성 시각 재구성
        val entryRow = pullEntity(snap, "entries", entry)
        assertNotNull(entryRow, "pull 에 entry 재구성")
        assertEquals("1단 요약", entryRow!!["summary"])
        assertEquals("2단 다듬기", entryRow["refined"])
        assertEquals(oneLineText, entryRow["oneLine"], "누적된 oneLine")
        assertNotNull(entryRow["completedAt"], "완성 entry 는 completedAt 를 담는다")

        // ── 6) GET /books/{id} — position 순 중첩 트리, 1.1.1 done=true·fragmentCount=3 ──
        val bookId = dbId("book", book)
        mockMvc.perform(get("/api/v1/books/{id}", bookId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.book.title").value(title))
            .andExpect(jsonPath("$.chapters.length()").value(2))               // 최상위 1장,2장
            .andExpect(jsonPath("$.chapters[0].title").value("1장"))
            .andExpect(jsonPath("$.chapters[1].title").value("2장"))
            .andExpect(jsonPath("$.chapters[0].children[0].title").value("1.1"))
            .andExpect(jsonPath("$.chapters[0].children[0].children[0].title").value("1.1.1"))
            .andExpect(jsonPath("$.chapters[0].children[0].children[0].done").value(true))          // 완성
            .andExpect(jsonPath("$.chapters[0].children[0].children[0].fragmentCount").value(3))    // 조각 3
            .andExpect(jsonPath("$.chapters[1].done").value(false))            // 2장 미완성

        // ── 7) GET /chapters/{1.1 id} 롤업 — 직계 하위(1.1.1)의 완성 one_line 재료 ──
        val ch11Id = dbId("chapter", ch1_1)
        mockMvc.perform(get("/api/v1/chapters/{id}", ch11Id))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chapter.title").value("1.1"))
            .andExpect(jsonPath("$.rollup.total").value(1))                    // 직계 하위 1개(1.1.1)
            .andExpect(jsonPath("$.rollup.done").value(1))                     // 완성 1
            .andExpect(jsonPath("$.rollup.oneLines.length()").value(1))
            .andExpect(jsonPath("$.rollup.oneLines[0]").value(oneLineText))

        // ── 8) GET /stats — baseline 비운 뒤 내 완성 1개(오늘) → 완성 1·streak 1 ──
        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalDone").value(1))
            .andExpect(jsonPath("$.currentStreak").value(1))
            .andExpect(jsonPath("$.lastCompletedDate").value(LocalDate.now(kst).toString()))

        // ── 9) export_job 기록 확인 — 시작·(목차 갱신)·완성 one_line 전문 ──
        //   ★ 계약 관찰: 목차 갱신 job 은 같은 책 PENDING(=아직 안 렌더된 "시작" job)이 있으면 디바운스로 skip 된다
        //     (ExportJobRecorder.chapter). T2 에는 렌더러가 없어 "시작" job 이 계속 PENDING → 신설 책 흐름에선
        //     "목차 갱신" 이 흡수된다. 아래 assert 는 **실제 관측**을 기준으로 한다(발견은 최종 보고에 기술).
        val jobs = exportJobs(book)
        // 관측된 실제 기록: [책 시작, one_line 전문]. "목차 갱신" 은 시작 job PENDING 디바운스로 흡수됨(위 주석).
        assertEquals(listOf("[$title] 시작", oneLineText), jobs, "export_job = 시작 + 완성 one_line(목차는 디바운스)")
    }
}
