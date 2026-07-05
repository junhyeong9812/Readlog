package com.readlog.security

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * ★blind★ 토큰 설정됨 — 인증 필터의 401/200 계약 (definition §2 인증 필터 · §4 401/403 계약).
 *
 * 계약:
 *  ① Authorization 부재 → 401 {code:"UNAUTHORIZED", message}  (전 대표 endpoint 전면)
 *  ② 틀린 토큰 → 401 {code:"UNAUTHORIZED"}
 *  ③ 올바른 `Bearer <token>` → 기존 동작(200)  (전 대표 endpoint)
 *  ④ 토큰 문자열이 응답 body·헤더(WWW-Authenticate 포함) 어디에도 노출되지 않는다(로그 마스킹의 응답측 계약).
 *  ⑤ 표준 `Bearer <token>` 형식만 인정 — 형식 위반은 401.
 */
class BearerAuthEnabledTest : SecurityEnabledTestBase() {

    private fun MockHttpServletRequestBuilder.auth(value: String) =
        this.header(HttpHeaders.AUTHORIZATION, value)

    // ── ① Authorization 부재 → 401 전면 ──────────────────────────────────────────
    @Test
    fun `Authorization 헤더가 없으면 모든 대표 endpoint 가 401 UNAUTHORIZED`() {
        representatives.forEach { rep ->
            mockMvc.perform(rep.builder())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").exists())
        }
    }

    // ── ② 틀린 토큰 → 401 전면 ────────────────────────────────────────────────────
    @Test
    fun `틀린 Bearer 토큰이면 모든 대표 endpoint 가 401 UNAUTHORIZED`() {
        representatives.forEach { rep ->
            mockMvc.perform(rep.builder().auth("Bearer wrong-token-value-xyz"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
        }
    }

    // ── ③ 올바른 토큰 → 200 전면(기존 동작) ────────────────────────────────────────
    @Test
    fun `올바른 Bearer 토큰이면 모든 대표 endpoint 가 200 으로 통과한다`() {
        representatives.forEach { rep ->
            mockMvc.perform(rep.builder().auth("Bearer $AUTH_TOKEN"))
                .andExpect(status().isOk())
        }
    }

    // ── ④ 토큰 비노출(응답 body + 헤더) ───────────────────────────────────────────
    @Test
    fun `토큰 문자열은 401 응답과 200 응답의 body·헤더 어디에도 노출되지 않는다`() {
        val rep = representatives.first()   // reading GET 대표로 확인

        val unauth = mockMvc.perform(rep.builder())
            .andExpect(status().isUnauthorized())
            .andReturn().response
        assertFalse(unauth.contentAsString.contains(AUTH_TOKEN), "401 body 에 토큰 노출 금지")
        // 401 챌린지(WWW-Authenticate) 는 스킴만 알릴 뿐 서버 시크릿을 담아선 안 된다.
        assertFalse(
            unauth.getHeader(HttpHeaders.WWW_AUTHENTICATE)?.contains(AUTH_TOKEN) ?: false,
            "WWW-Authenticate 헤더에 토큰 노출 금지",
        )

        val ok = mockMvc.perform(rep.builder().auth("Bearer $AUTH_TOKEN"))
            .andExpect(status().isOk())
            .andReturn().response
        assertFalse(ok.contentAsString.contains(AUTH_TOKEN), "200 body 에 토큰 반향(echo) 금지")
    }

    // ── ⑤-a 형식 위반(어떤 합리적 파서도 거부) → 401 ──────────────────────────────
    @Test
    fun `표준 Bearer 형식이 아니면 401 이다`() {
        val rep = representatives.first()
        val malformed = listOf(
            AUTH_TOKEN,                  // 스킴 없이 토큰만
            "Basic $AUTH_TOKEN",         // 다른 인증 스킴
            "Token $AUTH_TOKEN",         // 비표준 스킴
            "Bearer",                    // 스킴만, 자격증명 없음
            "Bearer ",                   // 공백 뒤 빈 자격증명
            " Bearer $AUTH_TOKEN",       // 선행 공백 — "Bearer " 접두 매칭 깨짐
        )
        malformed.forEach { header ->
            mockMvc.perform(rep.builder().auth(header))
                .andExpect(status().isUnauthorized())
        }
    }

    // ── ⑤-b 대소문자·공백 관용(엄격 파싱 전제 — 구현자 전제 4) → 401 ────────────────
    // "표준 형식만 인정"(definition §2)을 엄격 파싱(스킴 정확히 "Bearer " + 단일 공백)으로 인코딩한다.
    // 구현이 RFC6750 처럼 스킴 대소문자 무시/공백 trim 을 택하면, 해당 케이스를 통과군(200)으로 옮겨 재조정한다.
    @Test
    fun `스킴 대소문자·이중 공백 변형은 표준 위반이라 401 이다 (엄격 파싱 전제)`() {
        val rep = representatives.first()
        val strictViolations = listOf(
            "bearer $AUTH_TOKEN",        // 소문자 스킴
            "BEARER $AUTH_TOKEN",        // 대문자 스킴
            "Bearer  $AUTH_TOKEN",       // 스킴-토큰 사이 이중 공백
        )
        strictViolations.forEach { header ->
            mockMvc.perform(rep.builder().auth(header))
                .andExpect(status().isUnauthorized())
        }
    }
}
