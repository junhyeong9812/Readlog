package xyz.junproject.readlog.domain

import java.time.Instant

/**
 * 증분 pull 병합 (definition §2·§6 C-3·C-12, design §4·§5).
 *
 * 서버 pull row(서버 진실 상태)를 로컬에 적용하기 전 규칙을 정한다. 저장 원자성(적용+커서=한 트랜잭션)은 p03.
 */

data class BookRow(
    val clientUuid: String,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
    val title: String,
    val author: String?,
)

data class ChapterRow(
    val clientUuid: String,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
    val bookClientUuid: String,
    val parentClientUuid: String?,
    val position: Int,
    val title: String,
)

data class FragmentRow(
    val clientUuid: String,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
    val chapterClientUuid: String,
    val location: String?,
    val kind: FragmentKind,
    val memo: String,
    val deletedAt: Instant?,
)

data class EntryRow(
    val clientUuid: String,
    val syncSeq: Long,
    val clientUpdatedAt: Instant,
    val chapterClientUuid: String,
    val summary: String?,
    val refined: String?,
    val oneLine: String?,
    val completedAt: Instant?,
)

/** 서버 pull 응답. maxSeq = 이번 응답의 최대 syncSeq(빈 응답이면 요청 afterSeq 그대로 — 서버 계약). */
data class PullResponse(
    val books: List<BookRow>,
    val chapters: List<ChapterRow>,
    val fragments: List<FragmentRow>,
    val entries: List<EntryRow>,
    val maxSeq: Long,
)

/**
 * 병합 결과 — 적용할 upsert 목록 + 삭제 반영 조각 + skip 된 uuid + 새 커서를 한 값으로(원자).
 * chapters 는 부모 우선 위상 순으로 정렬돼 있다.
 */
data class PullResult(
    val books: List<BookRow>,
    val chapters: List<ChapterRow>,
    val fragments: List<FragmentRow>,
    val entries: List<EntryRow>,
    val deletedFragmentUuids: List<String>,
    val skippedUuids: List<String>,
    val newCursor: Long,
)

object PullMerge {

    /**
     * @param pendingClientUuids outbox 에 아직 push 안 된 로컬 우선 uuid — 서버 echo 로 덮지 않고 skip.
     * @param localChapterUuids  이미 로컬에 있는 챕터 uuid — 이번 pull 에 부모가 없어도 자식 적용을 정당화.
     * @param afterSeq           이번 pull 요청 커서. 빈 응답이면 새 커서 = afterSeq(전진 금지, R3).
     * @throws CursorRegressionException 비어있지 않은 응답의 maxSeq 가 afterSeq 보다 작을 때(커서 역행, R3).
     * @throws OrphanChapterException 챕터 부모가 배치·로컬·null 어디에도 없을 때(R4).
     * @throws CyclicChapterException 챕터 부모-자식 참조에 사이클이 있을 때(R4).
     */
    fun merge(
        response: PullResponse,
        pendingClientUuids: Set<String>,
        localChapterUuids: Set<String> = emptySet(),
        afterSeq: Long,
    ): PullResult {
        val isEmpty = response.books.isEmpty() && response.chapters.isEmpty() &&
            response.fragments.isEmpty() && response.entries.isEmpty()
        val newCursor = when {
            isEmpty -> afterSeq // 빈 응답 → 커서 전진 금지(R3)
            response.maxSeq < afterSeq -> throw CursorRegressionException(afterSeq, response.maxSeq) // R3
            else -> response.maxSeq
        }

        val skipped = ArrayList<String>()

        fun <T> keepNonPending(rows: List<T>, uuid: (T) -> String): List<T> {
            val kept = ArrayList<T>()
            for (row in rows) {
                if (uuid(row) in pendingClientUuids) skipped.add(uuid(row)) else kept.add(row)
            }
            return kept
        }

        val books = keepNonPending(response.books) { it.clientUuid }
        val chapters = keepNonPending(response.chapters) { it.clientUuid }
        val entries = keepNonPending(response.entries) { it.clientUuid }

        // 조각: pending skip 후 deletedAt 유무로 upsert/삭제 분류.
        val liveFragments = ArrayList<FragmentRow>()
        val deletedFragmentUuids = ArrayList<String>()
        for (row in keepNonPending(response.fragments) { it.clientUuid }) {
            if (row.deletedAt != null) deletedFragmentUuids.add(row.clientUuid) else liveFragments.add(row)
        }

        return PullResult(
            books = books,
            chapters = topoSortChapters(chapters, localChapterUuids),
            fragments = liveFragments,
            entries = entries,
            deletedFragmentUuids = deletedFragmentUuids,
            skippedUuids = skipped,
            newCursor = newCursor,
        )
    }

    /**
     * 부모 우선 위상 정렬. 부모가 이번 pull 밖이라도 localChapterUuids 에 있으면 제약 없이 적용.
     * 부모가 (배치 ∪ localChapterUuids ∪ null) 어디에도 없으면 OrphanChapterException,
     * ready 고갈(사이클)이면 CyclicChapterException — 조용한 방출 폴백 제거(R4).
     * 동위상 tie-breaker = (position, clientUuid) 결정론(R8).
     */
    private fun topoSortChapters(chapters: List<ChapterRow>, localChapterUuids: Set<String>): List<ChapterRow> {
        val inBatch = chapters.associateBy { it.clientUuid }
        // 고아 검증: 부모가 배치·로컬·null 어디에도 없으면 예외(R4).
        for (row in chapters) {
            val parent = row.parentClientUuid
            if (parent != null && !inBatch.containsKey(parent) && parent !in localChapterUuids) {
                throw OrphanChapterException(row.clientUuid, parent)
            }
        }
        val emitted = LinkedHashSet<String>()
        val result = ArrayList<ChapterRow>()
        val remaining = ArrayList(chapters)
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { row ->
                val parent = row.parentClientUuid
                parent == null ||
                    !inBatch.containsKey(parent) || // 부모가 이번 batch 밖(로컬 존재) → 순서 제약 없음
                    emitted.contains(parent)
            }
            if (ready.isEmpty()) throw CyclicChapterException(remaining.map { it.clientUuid }) // R4
            val ordered = ready.sortedWith(compareBy({ it.position }, { it.clientUuid }))
            for (row in ordered) if (emitted.add(row.clientUuid)) result.add(row)
            remaining.removeAll(ready.toSet())
        }
        return result
    }
}
