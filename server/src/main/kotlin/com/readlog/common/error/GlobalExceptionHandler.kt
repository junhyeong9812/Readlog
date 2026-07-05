package com.readlog.common.error

import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/** 통일 에러 응답 body — design §4 `{code, message}`. */
data class ErrorResponse(val code: String, val message: String)

/**
 * 전 예외를 통일 계약 {code, message} 로 매핑한다.
 *
 * `ResponseEntityExceptionHandler` 를 상속해 **프레임워크 예외의 HTTP status 는 보존**하고(405·415·400 malformed·
 * 404 no-resource 등) body 만 통일 계약으로 교체한다(P2-R1) — Spring 기본 ProblemDetail/whitelabel 이 계약을 깨지 않도록.
 *  - ApiException → 코드별 status + {code, message}
 *  - MethodArgumentTypeMismatch(비숫자 path variable) → 400 INVALID_REQUEST (기존 유지)
 *  - 프레임워크 예외(handleExceptionInternal 경유) → status 보존 + status→code 매핑
 *  - 그 외 미처리 예외 → 500 INTERNAL_ERROR (내부 메시지 비노출 고정 문구, 서버 로그에 원인 기록 — P2-R2)
 */
@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {

    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(ApiException::class)
    fun handleApi(ex: ApiException): ResponseEntity<ErrorResponse> =
        ResponseEntity
            .status(ex.code.status)
            .body(ErrorResponse(ex.code.name, ex.message))

    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun handleTypeMismatch(ex: MethodArgumentTypeMismatchException): ResponseEntity<ErrorResponse> {
        val code = ErrorCode.INVALID_REQUEST
        return ResponseEntity
            .status(code.status)
            .body(ErrorResponse(code.name, "잘못된 요청입니다."))
    }

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(ex: Exception): ResponseEntity<ErrorResponse> {
        log.error("Unhandled exception", ex)   // P2-R2: 원인은 서버 로그에만, 응답은 고정 문구
        val code = ErrorCode.INTERNAL_ERROR
        return ResponseEntity
            .status(code.status)
            .body(ErrorResponse(code.name, INTERNAL_MESSAGE))
    }

    /**
     * P2-R1: ResponseEntityExceptionHandler 가 처리하는 모든 프레임워크 예외의 공통 종착점.
     * base 가 정한 HTTP status 를 그대로 두고(status 보존) body 만 {code, message} 로 교체한다.
     */
    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val code = when (statusCode.value()) {
            HttpStatus.BAD_REQUEST.value() -> ErrorCode.INVALID_REQUEST
            HttpStatus.NOT_FOUND.value() -> ErrorCode.NOT_FOUND
            HttpStatus.METHOD_NOT_ALLOWED.value() -> ErrorCode.METHOD_NOT_ALLOWED
            HttpStatus.UNSUPPORTED_MEDIA_TYPE.value() -> ErrorCode.UNSUPPORTED_MEDIA_TYPE
            else -> if (statusCode.is5xxServerError) ErrorCode.INTERNAL_ERROR else ErrorCode.INVALID_REQUEST
        }
        if (statusCode.is5xxServerError) {
            log.error("Framework 5xx exception", ex)
        }
        return super.handleExceptionInternal(
            ex, ErrorResponse(code.name, messageFor(code)), headers, statusCode, request,
        )
    }

    private fun messageFor(code: ErrorCode): String = when (code) {
        ErrorCode.NOT_FOUND -> "요청한 리소스를 찾을 수 없습니다."
        ErrorCode.METHOD_NOT_ALLOWED -> "허용되지 않은 메서드입니다."
        ErrorCode.UNSUPPORTED_MEDIA_TYPE -> "지원하지 않는 미디어 타입입니다."
        ErrorCode.INTERNAL_ERROR -> INTERNAL_MESSAGE
        else -> "잘못된 요청입니다."
    }

    private companion object {
        const val INTERNAL_MESSAGE = "서버 내부 오류가 발생했습니다."
    }
}
