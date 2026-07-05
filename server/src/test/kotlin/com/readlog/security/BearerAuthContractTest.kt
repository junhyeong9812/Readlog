package com.readlog.security

import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * R2 보강 — 토큰 설정됨 컨텍스트의 **인증 채널·응답 형태 계약**을 고정한다(SecurityEnabledTestBase 재사용).
 *
 * BearerAuthEnabledTest(blind) 의 401/200 계약 위에, 리뷰가 요구한 두 축을 추가로 못 박는다:
 *  ④ 비표준 자격증명 채널(`?access_token=` 쿼리 · `X-Auth-Token` 헤더)은 인증되지 않는다(negative 고정).
 *     — 오직 표준 `Authorization: Bearer` 만 인정. 이 채널들이 우회로가 되면 안 된다.
 *  ⑤ 401 응답은 Content-Type=application/json 이며, WWW-Authenticate 헤더가 **완전히 부재**한다
 *     (챌린지에 서버 시크릿을 실을 여지 자체를 없앤 토큰 비노출 계약 — JsonAuthenticationEntryPoint).
 */
class BearerAuthContractTest : SecurityEnabledTestBase() {

    // ── ④ 비표준 자격증명 채널은 인증되지 않는다 ─────────────────────────────────────
    @Test
    fun `access_token 쿼리 파라미터로는 인증되지 않는다 (401)`() {
        mockMvc.perform(get("/api/v1/books").param("access_token", AUTH_TOKEN))
            .andExpect(status().isUnauthorized())
    }

    @Test
    fun `X-Auth-Token 헤더로는 인증되지 않는다 (401)`() {
        mockMvc.perform(get("/api/v1/books").header("X-Auth-Token", AUTH_TOKEN))
            .andExpect(status().isUnauthorized())
    }

    // ── ⑤ 401 응답 형태: JSON + WWW-Authenticate 완전 부재 ──────────────────────────
    @Test
    fun `401 응답은 application_json 이고 WWW-Authenticate 헤더가 완전히 부재한다`() {
        mockMvc.perform(get("/api/v1/books"))
            .andExpect(status().isUnauthorized())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE))
    }
}
