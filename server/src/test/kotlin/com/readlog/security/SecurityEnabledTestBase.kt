package com.readlog.security

import com.readlog.support.PostgresContainerConfig
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

/** blind 테스트가 심는 서버 인증 토큰(프로퍼티 `readlog.auth.token` 로 주입 — 구현자 전제 1). */
const val AUTH_TOKEN: String = "blind-secret-7f3a9c2e-do-not-log-me"

/**
 * ★blind★ 정적 Bearer 인증 필터 — **토큰 설정됨** 컨텍스트 공용 베이스 (p01 auth / definition §2 인증 필터 행).
 *
 * 구현 코드(server main 의 security 패키지)는 미열람 — 이 파일이 가정하는 프로덕션 계약은 최종 리포트 "구현자 전제"에 명시.
 *
 * 왜 별도 컨텍스트인가:
 *  - `readlog.auth.token` 을 @SpringBootTest(properties) 로 주입해 **필터 활성** 컨텍스트를 만든다.
 *    이 프로퍼티가 컨텍스트 캐시 키를 바꿔 기존 reading/sync 공유 컨텍스트(토큰 부재)와 격리된다 →
 *    필터 on/off 두 세계를 같은 스위트에서 검증할 수 있다(부재 세계는 AuthDisabledRegressionTest).
 *  - @Import(PostgresContainerConfig): 앱 컨텍스트 기동에 필요한 PG16(Flyway V1 + ddl-auto validate)만 붙인다.
 *    이 컨텍스트 전용 컨테이너 1개가 추가로 뜬다(토큰 프로퍼티가 캐시 키를 가르므로).
 *  - 인증 케이스는 DB write 가 없다(401 은 시드 불요, 200 해피패스는 빈 endpoint 로 확인) → @Transactional·시드 불요.
 *
 * MockMvc 전제: @AutoConfigureMockMvc(addFilters=true 기본)가 Spring Security FilterChainProxy 를 MockMvc
 *   디스패치 앞단에 끼워, 필터가 실제로 401 을 던지는 경로를 그대로 태운다(구현자 전제 6).
 */
@SpringBootTest(properties = ["readlog.auth.token=" + AUTH_TOKEN])
@AutoConfigureMockMvc
@Import(PostgresContainerConfig::class)
abstract class SecurityEnabledTestBase {

    @Autowired
    protected lateinit var mockMvc: MockMvc

    /** 대표 endpoint 3종 — 인증은 전 API 전면 계약이라 세 축(조회 GET·쓰기 POST·admin GET)을 모두 태운다. */
    protected data class Rep(val label: String, val builder: () -> MockHttpServletRequestBuilder)

    protected val representatives: List<Rep> = listOf(
        Rep("reading GET /api/v1/books") { get("/api/v1/books") },
        Rep("sync batch POST /api/v1/sync/batch") {
            // 빈 batch(items=[]) — 인증 통과 시 컨트롤러가 200 {results:[]} 을 준다는 전제(구현자 전제 5).
            post("/api/v1/sync/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"items":[]}""")
        },
        Rep("admin GET /api/v1/admin/export-jobs") { get("/api/v1/admin/export-jobs") },
    )
}
