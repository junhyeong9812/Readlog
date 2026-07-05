package com.readlog.reading

import com.readlog.support.PostgresTestBase
import org.hamcrest.Matchers.hasItem
import org.junit.jupiter.api.Test
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

/**
 * fix-verification (phase-02 리뷰 반영 검증)
 *
 * 리뷰 finding P2-R1~R4 의 수정이 실제로 관측 가능한지 실호출/실데이터로 확인한다.
 * blind 테스트(reading/ 기존 5클래스)는 손대지 않고, 계약을 좁히지 않는 신규 검증만 추가한다.
 *
 * 이 클래스: 실 DB 로 재현 가능한 케이스(에러 라우팅·계약 필드·순환 데이터·@Transactional 속성).
 * 강제 서비스 예외(→500)는 DAO mock 이 필요해 아래 FixVerificationForcedErrorTest 로 분리한다
 * (mock 은 컨텍스트를 분기시키므로 실 DB 케이스와 섞지 않는다).
 */
class FixVerificationReadingTest : ReadingApiTestBase() {

    // ── P2-R6+A-1: 에러 계약(라우팅) ──

    @Test
    fun `미매핑 URI GET 은 404 NOT_FOUND 계약을 반환한다`() {
        // 핸들러/정적 리소스 없는 경로 → NoResourceFoundException → GlobalExceptionHandler 가 404 {code,message}.
        mockMvc.perform(get("/api/v1/definitely-not-mapped"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("NOT_FOUND"))
            .andExpect(jsonPath("$.message").exists())
    }

    @Test
    fun `존재 URI 에 잘못된 메서드는 405 METHOD_NOT_ALLOWED 계약을 반환한다`() {
        // /api/v1/stats 는 GET 전용 → POST → HttpRequestMethodNotSupported → status 보존(405) + {code,message}.
        // (phase-02 에 POST 엔드포인트가 없어 malformed JSON body 는 405 뒤에 숨는다 — malformed 검증은 phase-03 이관.)
        mockMvc.perform(post("/api/v1/stats"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
            .andExpect(jsonPath("$.message").exists())
    }

    // ── P2-R6+A-2: 계약 필드 최소 검증 ──

    @Test
    fun `books 항목은 clientUuid title author(nullable) 를 담는다`() {
        val withAuthor = insertBook(title = "저자있음", author = "홍길동")
        val nullAuthor = insertBook(title = "저자없음", author = null)

        // /books 목록: clientUuid 존재 + title/author 값 (filter 투영 — 값이 있는 케이스만 안전하게 확인)
        mockMvc.perform(get("/api/v1/books"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.id == %d)].clientUuid", withAuthor).exists())
            .andExpect(jsonPath("$[?(@.id == %d)].title", withAuthor).value(hasItem("저자있음")))
            .andExpect(jsonPath("$[?(@.id == %d)].author", withAuthor).value(hasItem("홍길동")))

        // author null 허용: 스칼라 경로(book.author)로 확인 — filter 투영의 null-drop 함정 회피.
        mockMvc.perform(get("/api/v1/books/{id}", nullAuthor))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.book.clientUuid").exists())
            .andExpect(jsonPath("$.book.title").value("저자없음"))
            .andExpect(jsonPath("$.book.author").value(org.hamcrest.CoreMatchers.nullValue()))   // null 허용 (빈 문자열 불통과)
    }

    @Test
    fun `chapters 상세는 fragment(kind,location) 와 entry(summary,refined) 필드를 담는다`() {
        val book = insertBook()
        val ch = insertChapter(book, position = 1)
        insertFragment(ch, kind = "FEELING")             // location 미설정 → null 허용
        // summary·refined 를 채운 entry (base 헬퍼는 one_line 만 세팅)
        jdbc.update(
            // V2 정합화: 완성(one_line='한줄')이므로 chk_entry_completed 를 위해 completed_at 을 함께 채운다(assert 불변).
            "INSERT INTO entry(client_uuid, chapter_id, summary, refined, one_line, completed_at, client_updated_at) " +
                "VALUES (?, ?, ?, ?, ?, now(), now())",
            java.util.UUID.randomUUID(), ch, "요약본", "다듬은글", "한줄",
        )

        mockMvc.perform(get("/api/v1/chapters/{id}", ch))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.fragments[0].kind").value("FEELING"))
            .andExpect(jsonPath("$.fragments[0].location").value(org.hamcrest.CoreMatchers.nullValue()))     // nullable → null (빈 문자열 불통과)
            .andExpect(jsonPath("$.entry.summary").value("요약본"))
            .andExpect(jsonPath("$.entry.refined").value("다듬은글"))
    }

    @Test
    fun `완성이 없으면 stats lastCompletedDate 는 null 이다`() {
        jdbc.update("DELETE FROM entry")   // 전역 집계라 baseline 을 비운다(같은 @Transactional tx, 롤백)

        mockMvc.perform(get("/api/v1/stats"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.lastCompletedDate").value(org.hamcrest.CoreMatchers.nullValue()))   // null (빈 문자열 불통과)
            .andExpect(jsonPath("$.totalDone").value(0))
    }

    // ── P2-R3 검증: 순환 데이터 → silent 200 아닌 500 INTERNAL_ERROR ──

    @Test
    fun `순환 부모 데이터가 있으면 트리 조회는 500 INTERNAL_ERROR 다`() {
        val book = insertBook()
        val c1 = insertChapter(book, position = 1)
        val c2 = insertChapter(book, position = 2)
        // 같은 책 내부 순환 c1<->c2 을 JDBC 로 주입 — 복합 FK(book_id,parent_id)는 같은 책이라 통과.
        jdbc.update("UPDATE chapter SET parent_id = ? WHERE id = ?", c2, c1)
        jdbc.update("UPDATE chapter SET parent_id = ? WHERE id = ?", c1, c2)

        mockMvc.perform(get("/api/v1/books/{id}", book))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
    }

    // ── P2-R4+A-3: @Transactional 속성 적용 증명(최소선 — 리플렉션) ──

    @Test
    fun `ReadingQueryService 는 readOnly + REPEATABLE_READ 트랜잭션이다`() {
        // 한계: 애노테이션 존재만 증명하며, DB 세션이 실제 REPEATABLE_READ 로 동작하는지는 별도 통합 검증 영역이다.
        val tx = ReadingQueryService::class.java.getAnnotation(Transactional::class.java)
        assert(tx != null) { "@Transactional 이 클래스에 없다" }
        assert(tx.readOnly) { "readOnly=true 여야 한다" }
        assert(tx.isolation == Isolation.REPEATABLE_READ) { "isolation=REPEATABLE_READ 여야 한다" }
    }
}

/**
 * fix-verification (phase-02 리뷰 반영 검증) — 강제 서비스 예외 → 500 INTERNAL_ERROR (P2-R6+A-1).
 *
 * 존재하지 않는 큰 id 는 404(NOT_FOUND)가 나므로, catch-all 이 임의의 비도메인 예외를 500 고정 문구로
 * 매핑하는지 보려면 DAO 를 mock 해 예외를 던지게 한다(@MockitoBean — 별도 컨텍스트).
 */
@AutoConfigureMockMvc
@Transactional
class FixVerificationForcedErrorTest : PostgresTestBase() {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var dao: ReadingQueryDao

    @Test
    fun `서비스 조회 중 예외는 500 INTERNAL_ERROR 고정 문구로 매핑된다`() {
        given(dao.listBooks()).willThrow(RuntimeException("boom — 강제 예외"))

        mockMvc.perform(get("/api/v1/books"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
            .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."))
    }
}
