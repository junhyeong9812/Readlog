package xyz.junproject.readlog.data.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 서버 sync 계약의 클라 전송 DTO (net/ 계약 N2·N3). 서버 camelCase 그대로.
 *
 * 시각(clientUpdatedAt)은 String 으로 실어 서버 계약 문자열을 그대로 왕복한다 —
 * 요청은 UTC ISO-8601('Z', Instant.toString()), 응답 파싱은 OffsetDateTime(오프셋 허용)로 SyncDtoMapper 가 처리.
 * payload 는 엔티티별 자유 맵(JsonObject) — shape 는 공유 fixture 가 정본.
 */
@Serializable
data class SyncBatchRequestDto(val items: List<SyncItemDto>)

@Serializable
data class SyncItemDto(
    val entity: String,
    val clientUuid: String,
    val clientUpdatedAt: String,
    val payload: JsonObject,
)

@Serializable
data class SyncBatchResponseDto(val results: List<SyncItemResultDto>)

@Serializable
data class SyncItemResultDto(
    val clientUuid: String,
    // 기본값 UNKNOWN 으로 coerceInputValues 가 미지 enum 문자열을 흡수한다(N6).
    val result: SyncResultDto = SyncResultDto.UNKNOWN,
    val code: String? = null,
    val current: JsonObject? = null,
)

/** UNKNOWN = 미지 enum 흡수용 기본값 — 도메인 ItemResultCode.FAILED(유지·재시도)로 매핑된다. */
enum class SyncResultDto { OK, SKIPPED_STALE, GROUP_FAILED, FAILED, UNKNOWN }

// ── pull 응답 (GET api/v1/sync?afterSeq=) ──

@Serializable
data class SyncPullResponseDto(
    val books: List<BookPullDto> = emptyList(),
    val chapters: List<ChapterPullDto> = emptyList(),
    val fragments: List<FragmentPullDto> = emptyList(),
    val entries: List<EntryPullDto> = emptyList(),
    val maxSeq: Long,
)

@Serializable
data class BookPullDto(
    val id: Long = 0,
    val clientUuid: String,
    val title: String,
    val author: String? = null,
    val syncSeq: Long,
    val clientUpdatedAt: String,
)

@Serializable
data class ChapterPullDto(
    val id: Long = 0,
    val clientUuid: String,
    val bookClientUuid: String,
    val parentClientUuid: String? = null,
    val position: Int,
    val title: String,
    val syncSeq: Long,
    val clientUpdatedAt: String,
)

@Serializable
data class FragmentPullDto(
    val id: Long = 0,
    val clientUuid: String,
    val chapterClientUuid: String,
    val location: String? = null,
    val kind: String,
    val memo: String,
    val deletedAt: String? = null,
    val syncSeq: Long,
    val clientUpdatedAt: String,
)

@Serializable
data class EntryPullDto(
    val id: Long = 0,
    val clientUuid: String,
    val chapterClientUuid: String,
    val summary: String? = null,
    val refined: String? = null,
    val oneLine: String? = null,
    val completedAt: String? = null,
    val syncSeq: Long,
    val clientUpdatedAt: String,
)
