package com.readlog.sync.dto

import java.time.OffsetDateTime
import java.util.UUID

/** 동기화 대상 엔티티 종류 — 배치 항목의 처리 분기 판별자. 알 수 없는 값은 역직렬화 실패 → 400. */
enum class SyncEntity { BOOK, CHAPTER, FRAGMENT, ENTRY }

/**
 * batch 요청 한 항목. payload 는 엔티티별 자유 맵(키 부재 = 필드 부재 — 예: completedAt 누락).
 * 참조는 client_uuid 로 표현(bookClientUuid·parentClientUuid·chapterClientUuid).
 */
data class SyncItem(
    val entity: SyncEntity,
    val clientUuid: UUID,
    val clientUpdatedAt: OffsetDateTime,
    val payload: Map<String, Any?> = emptyMap(),
)

/** POST /api/v1/sync/batch 본문. */
data class SyncBatchRequest(
    val items: List<SyncItem> = emptyList(),
)

/** 항목별 결과 값(요청 순서 보존). */
enum class SyncResult { OK, SKIPPED_STALE, GROUP_FAILED, FAILED }

/**
 * 항목별 결과. code = 실패 시 ErrorCode 이름,
 * current = SKIPPED_STALE 시 서버 현재 상태(pull row DTO 전체 — 관계 uuid·clientUpdatedAt·시각·완성/삭제 포함, R9).
 */
data class SyncItemResult(
    val clientUuid: String,
    val result: SyncResult,
    val code: String? = null,
    val current: Any? = null,
)

/** batch 응답 — {results:[…]} 요청 순서. */
data class SyncBatchResponse(
    val results: List<SyncItemResult>,
)

// ── pull 응답 (GET /api/v1/sync?afterSeq=) ──

data class BookPull(
    val id: Long,
    val clientUuid: UUID,
    val title: String,
    val author: String?,
    val syncSeq: Long,
    val clientUpdatedAt: OffsetDateTime,
)

data class ChapterPull(
    val id: Long,
    val clientUuid: UUID,
    val bookClientUuid: UUID,
    val parentClientUuid: UUID?,
    val position: Int,
    val title: String,
    val syncSeq: Long,
    val clientUpdatedAt: OffsetDateTime,
)

data class FragmentPull(
    val id: Long,
    val clientUuid: UUID,
    val chapterClientUuid: UUID,
    val location: String?,
    val kind: String,
    val memo: String,
    val deletedAt: OffsetDateTime?,
    val syncSeq: Long,
    val clientUpdatedAt: OffsetDateTime,
)

data class EntryPull(
    val id: Long,
    val clientUuid: UUID,
    val chapterClientUuid: UUID,
    val summary: String?,
    val refined: String?,
    val oneLine: String?,
    val completedAt: OffsetDateTime?,
    val syncSeq: Long,
    val clientUpdatedAt: OffsetDateTime,
)

/**
 * pull 결과 — 4 엔티티 각 sync_seq asc. maxSeq = 응답 rows 의 max(빈 응답이면 요청 afterSeq).
 */
data class SyncPullResponse(
    val books: List<BookPull>,
    val chapters: List<ChapterPull>,
    val fragments: List<FragmentPull>,
    val entries: List<EntryPull>,
    val maxSeq: Long,
)
