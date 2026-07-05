package xyz.junproject.readlog.vm.support

import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.BookProgress
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.ReadlogRepository
import java.time.Instant

/**
 * ViewModel blind 테스트용 인메모리 fake — Room·네트워크 없이 [ReadlogRepository] 포트를 구현한다.
 * 조회는 프리셋 필드로 답하고, 쓰기/동기화 호출은 기록해 VM 의 상태 로직만 격리 검증한다.
 *
 * ── 구현자 전제 ──
 *  · vm/ReadlogRepository 포트(§구현자 전제 P-포트)를 VM 이 생성자 주입으로 소비한다.
 *  · 조회 프로젝션 타입 BookProgress·ChapterNode 는 :data(db 패키지)에 정의되고 :app 이 재사용한다.
 */
class FakeReadlogRepository : ReadlogRepository {

    // ── 조회 프리셋 ──
    var books: List<BookProgress> = emptyList()
    var completedAts: List<Instant> = emptyList()
    var tree: List<ChapterNode> = emptyList()
    var fragments: List<FragmentEntity> = emptyList()
    var entry: EntryEntity? = null
    var rollup: List<String> = emptyList()
    var pending: Int = 0
    var bookByUuidResult: BookEntity? = null

    // ── 동기화 응답 프리셋 ──
    var flushGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null // 설정 시 flush() 가 여기서 suspend — in-flight 창 관찰용.
    var flushResult: FlushOutcome = FlushOutcome.Success(applied = 0, retained = 0)
    var pullResult: PullOutcome = PullOutcome.Success(newCursor = 0, applied = 0, skipped = 0)
    var fullResyncResult: PullOutcome = PullOutcome.Success(newCursor = 0, applied = 0, skipped = 0)

    // ── 호출 기록 ──
    val calls = mutableListOf<String>()
    val stagedChapters = mutableListOf<StagedChapter>()
    val stagedFragments = mutableListOf<StagedFragment>()
    val stagedEntries = mutableListOf<StagedEntry>()
    var reloadCount = 0

    data class StagedChapter(val uuid: String, val bookUuid: String, val parent: String?, val position: Int, val title: String)
    data class StagedFragment(val uuid: String, val chapterUuid: String, val location: String?, val kind: FragmentKind, val memo: String, val deletedAt: Instant?)
    data class StagedEntry(val uuid: String, val chapterUuid: String, val summary: String?, val refined: String?, val oneLine: String?, val completedAt: Instant?)

    override suspend fun booksWithProgress(): List<BookProgress> { reloadCount++; return books }
    override suspend fun completedEntryCompletedAts(): List<Instant> = completedAts
    override suspend fun bookByUuid(clientUuid: String): BookEntity? = bookByUuidResult
    override suspend fun chapterTree(bookClientUuid: String): List<ChapterNode> { reloadCount++; return tree }
    override suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity> { reloadCount++; return fragments }
    override suspend fun entryByChapter(chapterClientUuid: String): EntryEntity? = entry
    override suspend fun rollupOneLines(parentChapterClientUuid: String): List<String> = rollup
    override suspend fun pendingCount(): Int = pending

    override suspend fun stageChapterWrite(clientUuid: String, bookClientUuid: String, parentClientUuid: String?, position: Int, title: String) {
        calls.add("stageChapter")
        stagedChapters.add(StagedChapter(clientUuid, bookClientUuid, parentClientUuid, position, title))
    }

    override suspend fun stageFragmentWrite(clientUuid: String, chapterClientUuid: String, location: String?, kind: FragmentKind, memo: String, deletedAt: Instant?) {
        calls.add("stageFragment")
        stagedFragments.add(StagedFragment(clientUuid, chapterClientUuid, location, kind, memo, deletedAt))
    }

    override suspend fun stageEntryWrite(clientUuid: String, chapterClientUuid: String, summary: String?, refined: String?, oneLine: String?, completedAt: Instant?) {
        calls.add("stageEntry")
        stagedEntries.add(StagedEntry(clientUuid, chapterClientUuid, summary, refined, oneLine, completedAt))
    }

    override suspend fun flush(): FlushOutcome { calls.add("flush"); flushGate?.await(); return flushResult }
    override suspend fun pull(): PullOutcome { calls.add("pull"); return pullResult }
    override suspend fun fullResync(): PullOutcome { calls.add("fullResync"); return fullResyncResult }
}
