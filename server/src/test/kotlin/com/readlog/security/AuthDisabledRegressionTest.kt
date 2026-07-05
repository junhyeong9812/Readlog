package com.readlog.security

import com.readlog.support.PostgresTestBase
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * ★blind★ 토큰 프로퍼티(`readlog.auth.token`) **부재** — 인증 필터 비활성 회귀 보호
 * (definition §2 인증 필터 · @ConditionalOnProperty 게이트 가정).
 *
 * 왜 이 테스트가 회귀를 잡나:
 *  - 이 클래스는 PostgresTestBase(토큰 프로퍼티 없음)를 상속 + @AutoConfigureMockMvc 라, reading/sync 가 쓰는
 *    **기존 공유 컨텍스트를 그대로 재사용**한다(새 컨테이너 없음). 즉 기존 210 테스트가 도는 바로 그 세계다.
 *  - 토큰이 없으면 필터가 껴들지 않아야(@ConditionalOnProperty off) 대표 endpoint 가 **예전처럼 401 없이** 응답한다.
 *  - 함정 방어: spring-security starter 를 얹으면 Boot 기본 보안이 전 endpoint 를 전면 잠가 401 을 던진다.
 *    토큰 부재 시엔 반드시 permitAll(필터 실질 비활성)이어야 하며, 이 테스트가 그 회귀를 못 박는다(구현자 전제 2).
 */
@AutoConfigureMockMvc
class AuthDisabledRegressionTest : PostgresTestBase() {

    @Autowired
    protected lateinit var mockMvc: MockMvc

    @Test
    fun `토큰 미설정이면 reading GET 은 인증 없이 200`() {
        mockMvc.perform(get("/api/v1/books"))
            .andExpect(status().isOk())
    }

    @Test
    fun `토큰 미설정이면 sync batch POST 는 인증 없이 200`() {
        mockMvc.perform(
            post("/api/v1/sync/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"items":[]}"""),
        ).andExpect(status().isOk())
    }

    @Test
    fun `토큰 미설정이면 admin GET 은 인증 없이 200`() {
        mockMvc.perform(get("/api/v1/admin/export-jobs"))
            .andExpect(status().isOk())
    }
}
