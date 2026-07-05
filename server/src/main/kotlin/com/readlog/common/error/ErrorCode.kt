package com.readlog.common.error

import org.springframework.http.HttpStatus

/**
 * 통일 에러 계약의 코드 열거 — design §4 `{code, message}`.
 * phase-03(쓰기)에서 코드가 추가되는 확장 구조라 status 를 각 코드가 소유한다.
 */
enum class ErrorCode(val status: HttpStatus) {
    BOOK_NOT_FOUND(HttpStatus.NOT_FOUND),
    CHAPTER_NOT_FOUND(HttpStatus.NOT_FOUND),
    NOT_FOUND(HttpStatus.NOT_FOUND),                       // 미매핑 URI(정적/핸들러 없음) 등 일반 404
    UNAUTHORIZED(HttpStatus.UNAUTHORIZED),                 // T4 p01: 정적 Bearer 인증 실패(부재·불일치·형식위반)
    INVALID_REQUEST(HttpStatus.BAD_REQUEST),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),

    // ── phase-03 sync 항목 결과 code (batch 200 응답의 항목별 code — status 는 미사용) ──
    SYNC_REF_NOT_FOUND(HttpStatus.NOT_FOUND),           // payload 참조(client_uuid) 해석 실패
    COMPLETED_AT_REQUIRED(HttpStatus.BAD_REQUEST),      // 최초 완성인데 completedAt 누락
    CHAPTER_CYCLE(HttpStatus.BAD_REQUEST),              // 자기참조·조상 순환 parent
    CHAPTER_DEPTH_EXCEEDED(HttpStatus.BAD_REQUEST),     // 챕터 트리 깊이 > 5
    GROUP_FAILED(HttpStatus.CONFLICT),                  // 같은-책 CHAPTER 그룹 원자 실패(그룹 전체 롤백 — 항목별 code)
}
