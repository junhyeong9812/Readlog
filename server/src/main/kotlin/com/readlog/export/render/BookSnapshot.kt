package com.readlog.export.render

import java.time.OffsetDateTime

/**
 * 렌더에 필요한 책 스냅샷 DTO 묶음 (C-7: 단일 read-only REPEATABLE_READ 조회의 산출물).
 * 렌더러는 이 불변 트리만 입력으로 받아 순수 함수로 파일 트리를 만든다.
 */
data class BookSnapshot(
    val id: Long,
    val title: String,
    val author: String? = null,
    val chapters: List<ChapterNode> = emptyList(), // 최상위(parent=null) 챕터들, position asc
)

data class ChapterNode(
    val id: Long,
    val position: Int,
    val title: String,
    val entry: EntrySnapshot? = null, // 없으면 null = 미완성
    val fragments: List<FragmentSnapshot> = emptyList(),
    val children: List<ChapterNode> = emptyList(),
)

data class EntrySnapshot(
    val summary: String? = null, // 1단계: 내용 정리
    val refined: String? = null, // 2단계: 다듬은 글
    val oneLine: String? = null, // 3단계: 한 문장 압축. 존재 = 완성(I3)
    val completedAt: OffsetDateTime? = null, // 완성 시점 (완성이면 non-null) — KST 완성일 원천
)

data class FragmentSnapshot(
    val kind: String, // "THOUGHT" | "FEELING" | "SENSE"
    val memo: String,
    val location: String? = null,
)
