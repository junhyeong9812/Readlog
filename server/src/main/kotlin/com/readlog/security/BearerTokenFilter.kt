package com.readlog.security

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 정적 Bearer 토큰 검증 필터 (T4 p01 / definition §2).
 *
 * **엄격 파싱(구현자 전제 4)**: 스킴은 정확히 `"Bearer "`(대소문자 구분 + 단일 공백) 여야 하며, 그 뒤 전체가 자격증명이다.
 *  - 스킴 없음·다른 스킴·선행 공백 → prefix 불일치 → 인증 미설정(익명) → AuthorizationFilter 가 401 EntryPoint 로.
 *  - 소문자/대문자 스킴·이중 공백 → prefix 불일치 or 자격증명 불일치 → 401 (RFC6750 의 관용 파싱을 채택하지 않음).
 *
 * 상수 시간 비교([MessageDigest.isEqual])로 타이밍 사이드채널을 차단하고, **토큰 문자열은 로그하지 않는다**.
 * 유효할 때만 SecurityContext 에 authenticated 토큰을 심고, 그 외엔 아무것도 하지 않아 인가 계층이 거부하게 둔다.
 */
class BearerTokenFilter(token: String) : OncePerRequestFilter() {

    private val expected: ByteArray = token.toByteArray(StandardCharsets.UTF_8)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val header = request.getHeader(HttpHeaders.AUTHORIZATION)
        if (header != null && header.startsWith(SCHEME_PREFIX)) {
            val presented = header.substring(SCHEME_PREFIX.length).toByteArray(StandardCharsets.UTF_8)
            if (MessageDigest.isEqual(expected, presented)) {
                SecurityContextHolder.getContext().authentication =
                    UsernamePasswordAuthenticationToken(PRINCIPAL, null, AuthorityUtils.NO_AUTHORITIES)
            }
        }
        filterChain.doFilter(request, response)
    }

    private companion object {
        const val SCHEME_PREFIX = "Bearer "
        const val PRINCIPAL = "api-client"
    }
}
