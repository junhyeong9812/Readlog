package com.readlog.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/**
 * R1(fail-fast) 회귀 — `readlog.auth.token` 이 **존재하되 무효**(blank·공백·리터럴 "false")면 기동이 실패해야 한다.
 *
 * "설정했다고 믿는데 실제로는 무방비"인 침묵 실패(빈 토큰 → `Bearer ` 우회, "false" → @ConditionalOnProperty 가
 *  인증을 조용히 끔)를 [SecurityConfig] 생성자의 명시 예외로 전환했음을 못 박는다.
 *
 * 컨테이너 불필요: 실패는 @Configuration 생성자에서 나므로(SecurityFilterChain @Bean 실행 전) 경량
 *  [ApplicationContextRunner] 로 SecurityConfig 만 올려 검증한다.
 */
class AuthTokenMisconfigurationTest {

    private val runner = ApplicationContextRunner()
        .withUserConfiguration(SecurityConfig::class.java)

    @Test
    fun `빈 토큰 프로퍼티면 컨텍스트 기동이 실패한다`() {
        runner.withPropertyValues("readlog.auth.token=").run { context ->
            assertThat(context).hasFailed()
            assertThat(context).getFailure()
                .hasStackTraceContaining("readlog.auth.token")
        }
    }

    @Test
    fun `공백만 있는 토큰이면 컨텍스트 기동이 실패한다`() {
        runner.withPropertyValues("readlog.auth.token=   ").run { context ->
            assertThat(context).hasFailed()
            assertThat(context).getFailure()
                .hasStackTraceContaining("readlog.auth.token")
        }
    }

    @Test
    fun `토큰이 리터럴 false 면 컨텍스트 기동이 실패한다`() {
        runner.withPropertyValues("readlog.auth.token=false").run { context ->
            assertThat(context).hasFailed()
            assertThat(context).getFailure()
                .hasStackTraceContaining("readlog.auth.token")
        }
    }

    @Test
    fun `대소문자 변형 False 도 기동이 실패한다 (조용한 비활성 우회 차단)`() {
        runner.withPropertyValues("readlog.auth.token=False").run { context ->
            assertThat(context).hasFailed()
            assertThat(context).getFailure()
                .hasStackTraceContaining("readlog.auth.token")
        }
    }
}
