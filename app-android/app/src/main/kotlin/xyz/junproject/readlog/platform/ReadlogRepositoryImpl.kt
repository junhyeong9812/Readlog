package xyz.junproject.readlog.platform

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.BookProgress
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.data.db.SyncDao
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.data.repo.SyncRepository
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.vm.ReadlogRepository
import java.time.Instant

/**
 * [ReadlogRepository] 포트의 android 구현 — 조회는 [SyncDao](로컬 Room), staging·동기화는 [SyncRepository].
 *
 * [SyncRepository.create] 는 suspend(생성 시 클록을 DB 최신 시각으로 시드)라 첫 쓰기/동기화 시점에 지연
 * 초기화한다(VM 생성자는 non-suspend). Mutex 로 최초 1회만 생성한다.
 */
class ReadlogRepositoryImpl(
    private val dao: SyncDao,
    private val syncRepoFactory: suspend () -> SyncRepository,
) : ReadlogRepository {

    private val initMutex = Mutex()
    @Volatile private var syncRepo: SyncRepository? = null

    private suspend fun sync(): SyncRepository {
        syncRepo?.let { return it }
        return initMutex.withLock { syncRepo ?: syncRepoFactory().also { syncRepo = it } }
    }

    // ── 조회(dao 직결) ──
    override suspend fun booksWithProgress(): List<BookProgress> = dao.booksWithProgress()
    override suspend fun completedEntryCompletedAts(): List<Instant> = dao.completedEntryCompletedAts()
    override suspend fun bookByUuid(clientUuid: String): BookEntity? = dao.bookByUuid(clientUuid)
    override suspend fun chapterTree(bookClientUuid: String): List<ChapterNode> = dao.chapterTree(bookClientUuid)
    override suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity> =
        dao.fragmentsByChapter(chapterClientUuid)
    override suspend fun entryByChapter(chapterClientUuid: String): EntryEntity? = dao.entryByChapter(chapterClientUuid)
    override suspend fun rollupOneLines(parentChapterClientUuid: String): List<String> =
        dao.rollupOneLines(parentChapterClientUuid)
    override suspend fun pendingCount(): Int = dao.pendingCount()

    // ── staging·동기화(SyncRepository 경유) ──
    override suspend fun stageChapterWrite(
        clientUuid: String,
        bookClientUuid: String,
        parentClientUuid: String?,
        position: Int,
        title: String,
    ) = sync().stageChapterWrite(clientUuid, bookClientUuid, parentClientUuid, position, title)

    override suspend fun stageFragmentWrite(
        clientUuid: String,
        chapterClientUuid: String,
        location: String?,
        kind: FragmentKind,
        memo: String,
        deletedAt: Instant?,
    ) = sync().stageFragmentWrite(clientUuid, chapterClientUuid, location, kind, memo, deletedAt)

    override suspend fun stageEntryWrite(
        clientUuid: String,
        chapterClientUuid: String,
        summary: String?,
        refined: String?,
        oneLine: String?,
        completedAt: Instant?,
    ) = sync().stageEntryWrite(clientUuid, chapterClientUuid, summary, refined, oneLine, completedAt)

    override suspend fun flush(): FlushOutcome = sync().flush()
    override suspend fun pull(): PullOutcome = sync().pull()
    override suspend fun fullResync(): PullOutcome = sync().fullResync()
}
