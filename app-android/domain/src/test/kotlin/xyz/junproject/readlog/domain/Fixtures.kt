package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * blind 테스트 공용 픽스처(p02). 도메인 공개 타입만 참조 — 구현 미열람.
 *
 * 시각은 서버 SyncTestBase 의 cua 규약과 정합: 단조 증가 clientUpdatedAt(초 단위 오프셋).
 */
internal object Fx {
    val T0: Instant = Instant.parse("2030-01-01T00:00:00Z")

    /** 단조 clientUpdatedAt — seq 클수록 나중(LWW 신규). */
    fun t(seq: Long): Instant = T0.plusSeconds(seq)

    fun book(title: String = "책", author: String? = null) = BookPayload(title, author)

    fun chapter(book: String, parent: String? = null, position: Int = 1, title: String = "장") =
        ChapterPayload(bookClientUuid = book, parentClientUuid = parent, position = position, title = title)

    fun fragment(
        chapter: String,
        kind: FragmentKind = FragmentKind.THOUGHT,
        memo: String = "메모",
        location: String? = null,
        deletedAt: Instant? = null,
    ) = FragmentPayload(chapterClientUuid = chapter, location = location, kind = kind, memo = memo, deletedAt = deletedAt)

    fun entry(
        chapter: String,
        summary: String? = null,
        refined: String? = null,
        oneLine: String? = null,
        completedAt: Instant? = null,
    ) = EntryPayload(
        chapterClientUuid = chapter, summary = summary, refined = refined,
        oneLine = oneLine, completedAt = completedAt,
    )

    fun item(uuid: String, rev: Long, at: Instant, payload: SyncPayload) =
        OutboxItem(clientUuid = uuid, revision = rev, clientUpdatedAt = at, payload = payload)
}
