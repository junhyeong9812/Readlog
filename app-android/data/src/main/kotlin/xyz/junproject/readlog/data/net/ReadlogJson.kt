package xyz.junproject.readlog.data.net

import kotlinx.serialization.json.Json

/**
 * 동기화 직렬화 단일 Json 설정 (net/ 계약 N1).
 *
 * · ignoreUnknownKeys=true  : 서버가 미래 필드를 추가해도 역직렬화 실패 없음(전방호환).
 * · coerceInputValues=true  : 미지 enum 값 → 프로퍼티 기본값으로 흡수(SyncResultDto.UNKNOWN → FAILED, N6).
 * · encodeDefaults=false / explicitNulls=true : 요청 payload 의 nullable 필드는 명시 null 로 실린다.
 */
object ReadlogJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = false
        explicitNulls = true
    }
}
