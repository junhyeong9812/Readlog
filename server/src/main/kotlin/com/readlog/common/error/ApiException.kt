package com.readlog.common.error

/**
 * 도메인/조회 계층이 던지는 계약 예외 — GlobalExceptionHandler 가 {code, message} + status 로 매핑한다.
 * message 는 클라이언트 노출용(코드별 기본 문구 허용).
 */
class ApiException(
    val code: ErrorCode,
    override val message: String,
) : RuntimeException(message) {

    companion object {
        fun bookNotFound(id: Long) =
            ApiException(ErrorCode.BOOK_NOT_FOUND, "책을 찾을 수 없습니다: $id")

        fun chapterNotFound(id: Long) =
            ApiException(ErrorCode.CHAPTER_NOT_FOUND, "챕터를 찾을 수 없습니다: $id")
    }
}
