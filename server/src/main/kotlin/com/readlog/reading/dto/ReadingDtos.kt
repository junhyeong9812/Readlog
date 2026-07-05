package com.readlog.reading.dto

import java.util.UUID

/** 완성/전체 진행률 — design §4 progress. */
data class Progress(val done: Int, val total: Int)

/** GET /books 항목 — design §4 `[{id, clientUuid, title, author, progress}]`. */
data class BookListItem(
    val id: Long,
    val clientUuid: UUID,
    val title: String,
    val author: String?,
    val progress: Progress,
)

/** 책 요약(트리 응답의 book). */
data class BookSummary(
    val id: Long,
    val clientUuid: UUID,
    val title: String,
    val author: String?,
)

/** 중첩 챕터 트리 노드 — done(one_line 존재)·fragmentCount(미삭제)·children(단방향 DTO 트리). */
data class ChapterNode(
    val id: Long,
    val position: Int,
    val title: String,
    val done: Boolean,
    val fragmentCount: Int,
    val children: MutableList<ChapterNode> = mutableListOf(),
)

/** GET /books/{id} — design §4 `{book, chapters:[…]}`. */
data class BookDetail(
    val book: BookSummary,
    val chapters: List<ChapterNode>,
)

/** 챕터 요약(상세 응답의 chapter). */
data class ChapterSummary(
    val id: Long,
    val bookId: Long,
    val parentId: Long?,
    val position: Int,
    val title: String,
)

/** 미삭제 조각. */
data class FragmentDto(
    val id: Long,
    val clientUuid: UUID,
    val location: String?,
    val kind: String,
    val memo: String,
)

/** 챕터 entry(완성 3단계 자료). oneLine 존재 = 완성(I3). */
data class EntryDto(
    val id: Long,
    val summary: String?,
    val refined: String?,
    val oneLine: String?,
)

/** 롤업 재료 — 직계 하위의 완성 현황 + 완성 one_line 목록(position 순). */
data class Rollup(
    val total: Int,
    val done: Int,
    val oneLines: List<String>,
)

/** GET /chapters/{id} — design §4 `{chapter, fragments, entry, rollup}`. */
data class ChapterDetail(
    val chapter: ChapterSummary,
    val fragments: List<FragmentDto>,
    val entry: EntryDto?,
    val rollup: Rollup,
)

/** GET /stats — design §4 `{currentStreak, lastCompletedDate, totalDone}`. */
data class StatsResponse(
    val currentStreak: Int,
    val lastCompletedDate: String?,
    val totalDone: Int,
)
