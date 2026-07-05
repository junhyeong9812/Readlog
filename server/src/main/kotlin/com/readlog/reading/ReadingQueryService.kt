package com.readlog.reading

import com.readlog.common.error.ApiException
import com.readlog.reading.dto.BookDetail
import com.readlog.reading.dto.BookListItem
import com.readlog.reading.dto.ChapterDetail
import com.readlog.reading.dto.ChapterNode
import com.readlog.reading.dto.Rollup
import com.readlog.reading.dto.StatsResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate

/**
 * 조회 조립 계층 — 트리 2-pass 조립·롤업·progress·streak 계산.
 * @Transactional(readOnly=true) 는 참여형(REQUIRES_NEW 아님) — 테스트 tx 안 uncommitted fixture 를 본다.
 * isolation=REPEATABLE_READ(P2-R4): 한 조회 안 여러 SELECT(트리 + 롤업 재료 등)가 동일 스냅샷을 보게 해
 * 부분 갱신에 따른 불일치(예: 트리와 fragmentCount 가 다른 시점)를 차단한다.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class ReadingQueryService(
    private val dao: ReadingQueryDao,
    private val clock: Clock,
) {

    private val log = LoggerFactory.getLogger(ReadingQueryService::class.java)

    fun listBooks(): List<BookListItem> = dao.listBooks()

    fun bookDetail(bookId: Long): BookDetail {
        val book = dao.findBook(bookId) ?: throw ApiException.bookNotFound(bookId)
        val chapters = assembleTree(dao.findChaptersByBook(bookId))
        return BookDetail(book = book, chapters = chapters)
    }

    /**
     * 2-pass 트리 조립: ① 전 행을 id→node 맵으로 생성 ② parentId 로 연결(조회 순서 가정 없음).
     * 형제 정렬은 position asc — 조립 후 각 레벨을 명시 정렬한다.
     */
    private fun assembleTree(rows: List<ReadingQueryDao.ChapterRow>): List<ChapterNode> {
        val nodeById = rows.associate { row ->
            row.id to ChapterNode(
                id = row.id,
                position = row.position,
                title = row.title,
                done = row.done,
                fragmentCount = row.fragmentCount,
            )
        }
        val roots = mutableListOf<ChapterNode>()
        for (row in rows) {
            val node = nodeById.getValue(row.id)
            val parentId = row.parentId
            if (parentId == null) {
                roots.add(node)
            } else {
                nodeById[parentId]?.children?.add(node)
            }
        }
        // P2-R3: 조립 후 roots 로부터 도달 가능한 노드 수가 전체와 일치해야 한다.
        // 고아(parent 미존재)·순환(A→B→A)이면 일부 노드가 어떤 root 에도 매달리지 않아 미도달 → silent 200 대신 예외.
        // (같은책 parent 는 DB 복합 FK 가 보장하므로 실무상 순환/이상 데이터에서만 발생.)
        val reachable = HashSet<Long>()
        val stack = ArrayDeque<ChapterNode>()
        stack.addAll(roots)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (reachable.add(node.id)) stack.addAll(node.children)   // visited 가드 — 순환에도 무한루프 없음
        }
        if (reachable.size != nodeById.size) {
            log.error(
                "챕터 트리 조립 실패: 미도달 노드 감지(고아/순환) total={} reachable={}",
                nodeById.size, reachable.size,
            )
            throw IllegalStateException("chapter tree assembly produced unreachable nodes")
        }
        sortByPosition(roots)
        return roots
    }

    private fun sortByPosition(nodes: MutableList<ChapterNode>) {
        nodes.sortBy { it.position }
        nodes.forEach { sortByPosition(it.children) }
    }

    fun chapterDetail(chapterId: Long): ChapterDetail {
        val chapter = dao.findChapter(chapterId) ?: throw ApiException.chapterNotFound(chapterId)
        val fragments = dao.findFragments(chapterId)
        val entry = dao.findEntry(chapterId)
        val children = dao.findDirectChildren(chapterId)
        val completed = children.filter { it.oneLine != null }
        val rollup = Rollup(
            total = children.size,
            done = completed.size,
            oneLines = completed.map { it.oneLine!! },   // 이미 position asc (DAO ORDER BY)
        )
        return ChapterDetail(chapter = chapter, fragments = fragments, entry = entry, rollup = rollup)
    }

    fun stats(): StatsResponse {
        val dates = dao.completedDatesKst()          // distinct, asc
        val totalDone = dao.countCompletedEntries()
        val streak = currentStreak(dates)
        val last = dates.maxOrNull()?.toString()
        return StatsResponse(currentStreak = streak, lastCompletedDate = last, totalDone = totalDone)
    }

    /** 오늘 또는 어제를 끝점으로 하는 역방향 연속 일수(스트릭 통례). 끝점이 없으면 0. */
    private fun currentStreak(dates: List<LocalDate>): Int {
        if (dates.isEmpty()) return 0
        val set = dates.toHashSet()
        val today = LocalDate.now(clock)
        val anchor = when {
            set.contains(today) -> today
            set.contains(today.minusDays(1)) -> today.minusDays(1)
            else -> return 0
        }
        var streak = 0
        var day = anchor
        while (set.contains(day)) {
            streak++
            day = day.minusDays(1)
        }
        return streak
    }
}
