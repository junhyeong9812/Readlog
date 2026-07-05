package xyz.junproject.readlog.domain

/**
 * flush batch 구성 — 인과 순서 + 챕터 그룹 원자성 + 상한 분할 (definition §2·§6 C-13, design §4).
 *
 * 1) 순서: BOOK → CHAPTER → FRAGMENT → ENTRY. BOOK→CHAPTER 는 FK 인과(참조가 늘 먼저).
 *    FRAGMENT↔ENTRY 는 서로 참조하지 않으므로 인과가 아니라 **안정 순서(FK 무관)** — 결정론용 고정 순서일 뿐(R11).
 * 2) CHAPTER: 같은 책끼리 연속 배치(서버의 같은-책 CHAPTER 그룹 트랜잭션 전제) + 부모 우선(위상 순).
 * 3) 상한 MAX_ITEMS/요청. 초과 시 그리디로 분할하되 **같은-책 챕터 그룹은 쪼개지 않는다**(원자 단위).
 *    그룹 자체가 상한보다 크면 쪼갤 수 없어 OversizedChapterGroupException 으로 명시 실패(R1).
 * 4) 결정론: 입력 순서와 무관하게 같은 출력 — 계층 내 tie-breaker(R8)로 고정한다.
 */
object SyncBatch {

    const val MAX_ITEMS: Int = 200

    /**
     * @return 요청 단위 리스트(각 요청 ≤ maxItems).
     * @throws OversizedChapterGroupException 같은-책 챕터 그룹이 maxItems 를 초과할 때(원자 그룹 분할 불가, R1).
     * @throws CyclicChapterException 챕터 부모-자식 참조에 사이클이 있을 때(R4).
     */
    fun build(items: List<OutboxItem>, maxItems: Int = MAX_ITEMS): List<List<OutboxItem>> {
        require(maxItems > 0) { "maxItems must be positive, was $maxItems" } // R9
        if (items.isEmpty()) return emptyList()

        val books = items.filter { it.payload.entityType == SyncEntityType.BOOK }
        val chapters = items.filter { it.payload.entityType == SyncEntityType.CHAPTER }
        val fragments = items.filter { it.payload.entityType == SyncEntityType.FRAGMENT }
        val entries = items.filter { it.payload.entityType == SyncEntityType.ENTRY }

        // 원자 패킹 단위: 책/조각/정리는 항목 1개씩(clientUuid 정렬 — 입력 순서 무관, R8),
        // 챕터는 같은-책 그룹 통째(부모 우선 위상 정렬).
        val units = ArrayList<List<OutboxItem>>()
        books.sortedBy { it.clientUuid }.forEach { units.add(listOf(it)) }
        chaptersGroupedByBook(chapters).forEach { (book, group) ->
            if (group.size > maxItems) throw OversizedChapterGroupException(book, group.size, maxItems) // R1
            units.add(topoSortChapters(group))
        }
        fragments.sortedBy { it.clientUuid }.forEach { units.add(listOf(it)) }
        entries.sortedBy { it.clientUuid }.forEach { units.add(listOf(it)) }

        return packGreedy(units, maxItems)
    }

    /** 같은 bookClientUuid 챕터를 모아 그룹으로. 그룹 순서는 book clientUuid 정렬(입력 순서 무관, R8). */
    private fun chaptersGroupedByBook(chapters: List<OutboxItem>): List<Pair<String, List<OutboxItem>>> {
        val groups = LinkedHashMap<String, MutableList<OutboxItem>>()
        for (item in chapters) {
            val book = (item.payload as ChapterPayload).bookClientUuid
            groups.getOrPut(book) { ArrayList() }.add(item)
        }
        return groups.entries.sortedBy { it.key }.map { it.key to it.value.toList() }
    }

    /**
     * 그룹 내 부모 우선 위상 정렬. 부모가 그룹 밖(이미 동기화된 로컬 챕터)이면 제약 없음.
     * 동위상 tie-breaker = (position, clientUuid) — 입력 순서 무관 결정론(R8).
     * ready 고갈(사이클) 시 CyclicChapterException — 조용한 방출 폴백 제거(R4).
     */
    private fun topoSortChapters(group: List<OutboxItem>): List<OutboxItem> {
        val inGroup = group.associateBy { it.clientUuid }
        val emitted = LinkedHashSet<String>()
        val result = ArrayList<OutboxItem>()
        val remaining = ArrayList(group)
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter {
                val parent = (it.payload as ChapterPayload).parentClientUuid
                parent == null || !inGroup.containsKey(parent) || emitted.contains(parent)
            }
            if (ready.isEmpty()) throw CyclicChapterException(remaining.map { it.clientUuid }) // R4
            val ordered = ready.sortedWith(
                compareBy({ (it.payload as ChapterPayload).position }, { it.clientUuid }),
            )
            for (item in ordered) if (emitted.add(item.clientUuid)) result.add(item)
            remaining.removeAll(ready.toSet())
        }
        return result
    }

    /** 원자 단위를 순서대로 채우다 상한 초과 시 새 요청 시작(그룹은 통째 유지). */
    private fun packGreedy(units: List<List<OutboxItem>>, maxItems: Int): List<List<OutboxItem>> {
        val batches = ArrayList<List<OutboxItem>>()
        var current = ArrayList<OutboxItem>()
        for (unit in units) {
            if (current.isNotEmpty() && current.size + unit.size > maxItems) {
                batches.add(current)
                current = ArrayList()
            }
            current.addAll(unit)
        }
        if (current.isNotEmpty()) batches.add(current)
        return batches
    }
}
