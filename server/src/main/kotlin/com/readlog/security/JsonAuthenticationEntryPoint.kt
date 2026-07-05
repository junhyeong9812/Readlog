package com.readlog.security

import tools.jackson.databind.ObjectMapper
import com.readlog.common.error.ErrorCode
import com.readlog.common.error.ErrorResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.stereotype.Component

/**
 * 인증 실패 진입점 — 통일 에러 계약 {code:"UNAUTHORIZED", message} 를 401 로 직접 작성한다
 * (GlobalExceptionHandler 를 타지 않고 여기서 body 를 쓴다 — 필터 단계 예외라 @ControllerAdvice 범위 밖).
 *
 * WWW-Authenticate 헤더를 설정하지 않는다 — 챌린지에 서버 시크릿을 실을 여지를 아예 없앤다(토큰 비노출 계약 ④).
 */
@Component
class JsonAuthenticationEntryPoint(
    private val objectMapper: ObjectMapper,
) : AuthenticationEntryPoint {

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        response.status = HttpServletResponse.SC_UNAUTHORIZED
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = "UTF-8"
        objectMapper.writeValue(response.writer, ErrorResponse(ErrorCode.UNAUTHORIZED.name, MESSAGE))
    }

    private companion object {
        const val MESSAGE = "인증이 필요합니다."
    }
}
