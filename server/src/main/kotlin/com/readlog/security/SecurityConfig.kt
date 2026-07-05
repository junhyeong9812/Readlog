package com.readlog.security

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.AuthorizationFilter

/**
 * T4 p01: 정적 Bearer 토큰 인증 (definition §2 인증 필터).
 *
 * 토큰 상태를 **기동 시 [Environment] 로 직접 판정**해 정확히 하나의 SecurityFilterChain 을 만든다.
 * (@ConditionalOnProperty 의 원시 의미론에 보안을 맡기지 않는다 — R1: 그 의미론은 `token=false`·빈 값을
 *  "조건 미충족(=보안 없음)"이나 "빈 토큰(=Bearer  로 우회)"으로 **조용히** 해석해 인증을 무력화한다.)
 *
 *  - `readlog.auth.token` 유효값 → [securedFilterChain 분기]: 전 경로 인증 필수 + [BearerTokenFilter] + JSON 401.
 *  - `readlog.auth.token` 부재 → [permitAll 분기]: 전 경로 permitAll + 기동 시 WARN 1줄
 *    (R1~R3 기존 동작 보호 — starter-security 추가로도 안 깨짐. 단 인증이 꺼졌음을 로그로 관측 가능하게).
 *  - `readlog.auth.token` 이 존재하되 blank(빈/공백) 또는 리터럴 "false" → **기동 실패**([resolveAuthToken])
 *    — "설정했다고 믿는데 실제로는 무방비"인 침묵 실패를 fail-fast 로 전환한다.
 *
 * **Q2(체인 선언 순서)**: 두 @Bean 을 @Conditional 순서로 가르던 구조(순서·backoff 가 load-bearing) 대신,
 *  단일 @Bean 안의 **상호배타 분기**로 재구성했다 — SecurityFilterChain 은 항상 정확히 1개라
 *  Boot 기본 보안 자동구성(@ConditionalOnDefaultWebSecurity)이 확정적으로 backs off 한다(선언 순서 무의존).
 *
 * 세션 stateless(토큰 API, 서버 세션 없음) · CSRF off(브라우저 폼이 아닌 토큰 API).
 */
@Configuration
class SecurityConfig(environment: Environment) {

    /** null = 인증 비활성(permitAll). non-null = 이 토큰으로 전 경로 인증. blank·"false" 는 생성자에서 이미 기동 실패. */
    private val authToken: String? = resolveAuthToken(environment)

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        entryPoint: JsonAuthenticationEntryPoint,
    ): SecurityFilterChain {
        val token = authToken
        http
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
        if (token != null) {
            // 토큰 설정됨 — 전 경로 인증. /error 디스패치도 여기 걸린다:
            // Q1(fail-closed 관측성) — Boot 는 security 필터를 REQUEST 뿐 아니라 ERROR 디스패치에도 적용하므로
            //   (spring.security.filter.dispatcher-types 기본에 error 포함), 처리 중 예외로 /error 로 넘어가도
            //   미인증 요청이 /error 를 통해 새어나가지 못한다(anyRequest().authenticated() 가 /error 도 덮음).
            http
                .authorizeHttpRequests { it.anyRequest().authenticated() }
                .exceptionHandling { it.authenticationEntryPoint(entryPoint) }
                .addFilterBefore(BearerTokenFilter(token), AuthorizationFilter::class.java)
        } else {
            // 토큰 부재 — starter-security 도입 이전 동작 보존(전 경로 permitAll). 활성화 여부는 생성자 WARN 으로 관측.
            http.authorizeHttpRequests { it.anyRequest().permitAll() }
        }
        return http.build()
    }

    private companion object {
        private const val TOKEN_PROPERTY = "readlog.auth.token"
        private val log = LoggerFactory.getLogger(SecurityConfig::class.java)

        /**
         * 기동 시 토큰 상태를 3분기로 판정한다 (R1 fail-fast):
         *  - 부재(null) → WARN 로그 후 null 반환(permitAll).
         *  - blank(빈/공백) 또는 리터럴 "false"(대소문자 무시) → IllegalStateException 으로 기동 실패.
         *  - 그 외 → 그대로 인증 토큰으로 사용(trim 하지 않는다 — 상수시간 비교의 정확한 바이트를 보존).
         */
        fun resolveAuthToken(environment: Environment): String? {
            val raw = environment.getProperty(TOKEN_PROPERTY)
            if (raw == null) {
                log.warn(
                    "authentication DISABLED — $TOKEN_PROPERTY 미설정. 전 API 가 인증 없이 열립니다. " +
                        "인증을 켜려면 $TOKEN_PROPERTY 에 비어있지 않은 시크릿을 설정하세요.",
                )
                return null
            }
            check(raw.isNotBlank()) {
                "$TOKEN_PROPERTY 가 비어있거나 공백입니다 — 이 값으로는 'Bearer ' 만으로 인증이 우회됩니다. " +
                    "인증을 켜려면 비어있지 않은 시크릿을, 끄려면 $TOKEN_PROPERTY 를 완전히 제거하세요."
            }
            check(!raw.equals("false", ignoreCase = true)) {
                "$TOKEN_PROPERTY 가 리터럴 \"false\" 입니다 — 이는 인증 토큰이 아니라 인증을 조용히 끄는 값처럼 오인됩니다. " +
                    "인증을 켜려면 실제 시크릿을, 끄려면 $TOKEN_PROPERTY 를 완전히 제거하세요."
            }
            return raw
        }
    }
}
