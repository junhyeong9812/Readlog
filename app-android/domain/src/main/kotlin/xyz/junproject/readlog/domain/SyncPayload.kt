package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * 동기화 페이로드 계층(p02) — 서버 sync 계약(SyncDtos)의 클라 미러.
 *
 * 4 엔티티(책/목차/조각/정리)의 최신 스냅샷을 실는 sealed 계층. outbox coalesce·batch 구성·
 * 응답 적용이 모두 이 타입 위에서 동작한다. 순수 Kotlin(android 비의존, java.time 만).
 */
sealed interface SyncPayload {
    /** 인과 순서·batch 그룹핑에 쓰는 엔티티 종류. */
    val entityType: SyncEntityType
}

/** 조각(fragment) 종류 — 서버 스키마(V1 CHECK kind IN ('THOUGHT','FEELING','SENSE'))와 정합. */
enum class FragmentKind { THOUGHT, FEELING, SENSE }

/**
 * flush 정렬 우선순위 — ordinal 순. BOOK→CHAPTER 는 FK 인과(참조 먼저), CHAPTER→FRAGMENT/ENTRY 도 인과.
 * FRAGMENT↔ENTRY 는 서로 참조하지 않으므로 인과가 아니라 안정 순서(FK 무관)일 뿐이다(R11).
 */
enum class SyncEntityType { BOOK, CHAPTER, FRAGMENT, ENTRY }

data class BookPayload(
    val title: String,
    val author: String?,
) : SyncPayload {
    override val entityType: SyncEntityType get() = SyncEntityType.BOOK
}

data class ChapterPayload(
    val bookClientUuid: String,
    val parentClientUuid: String?,
    val position: Int,
    val title: String,
) : SyncPayload {
    override val entityType: SyncEntityType get() = SyncEntityType.CHAPTER
}

data class FragmentPayload(
    val chapterClientUuid: String,
    val location: String?,
    val kind: FragmentKind,
    val memo: String,
    val deletedAt: Instant?,
) : SyncPayload {
    override val entityType: SyncEntityType get() = SyncEntityType.FRAGMENT
}

data class EntryPayload(
    val chapterClientUuid: String,
    val summary: String?,
    val refined: String?,
    val oneLine: String?,
    val completedAt: Instant?,
) : SyncPayload {
    override val entityType: SyncEntityType get() = SyncEntityType.ENTRY
}
