package xyz.junproject.readlog.vm

import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.BookProgress
import xyz.junproject.readlog.data.db.ChapterNode
import xyz.junproject.readlog.data.db.EntryEntity
import xyz.junproject.readlog.data.db.FragmentEntity
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.FragmentKind
import java.time.Instant

/**
 * ViewModel 이 소비하는 로컬-우선 저장소 포트 (p04 — 포트-어댑터).
 *
 * VM 은 이 인터페이스만 알고, 실 구현([ReadlogRepositoryImpl])이 :data 의 SyncDao(조회)·SyncRepository
 * (staging·동기화)를 배선한다. blind JVM 테스트는 FakeReadlogRepository 로 대체한다.
 */
interface ReadlogRepository {

    // ── 조회(로컬 Room) ──
    suspend fun booksWithProgress(): List<BookProgress>
    suspend fun completedEntryCompletedAts(): List<Instant>
    suspend fun bookByUuid(clientUuid: String): BookEntity?
    suspend fun chapterTree(bookClientUuid: String): List<ChapterNode>
    suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity>
    suspend fun entryByChapter(chapterClientUuid: String): EntryEntity?
    suspend fun rollupOneLines(parentChapterClientUuid: String): List<String>
    suspend fun pendingCount(): Int

    // ── staging(로컬 미러 + outbox) ──
    suspend fun stageChapterWrite(
        clientUuid: String,
        bookClientUuid: String,
        parentClientUuid: String?,
        position: Int,
        title: String,
    )

    suspend fun stageFragmentWrite(
        clientUuid: String,
        chapterClientUuid: String,
        location: String?,
        kind: FragmentKind,
        memo: String,
        deletedAt: Instant?,
    )

    suspend fun stageEntryWrite(
        clientUuid: String,
        chapterClientUuid: String,
        summary: String?,
        refined: String?,
        oneLine: String?,
        completedAt: Instant?,
    )

    // ── 동기화 ──
    suspend fun flush(): FlushOutcome
    suspend fun pull(): PullOutcome
    suspend fun fullResync(): PullOutcome
}
