package xyz.junproject.readlog.data.db

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.junproject.readlog.data.support.RoomTestSupport
import java.time.Instant

/**
 * :data 조회 쿼리 blind 테스트 — booksWithProgress·chapterTree·fragmentsByChapter·entryByChapter·rollupOneLines
 * (spec §1·§2: :app 조회 원천 = 로컬 Room, SyncDao 조회 쿼리 신규). 실 Room(BundledSQLiteDriver)로 구동.
 *
 * ── 구현자 전제(db/ 신규 시그니처·프로젝션 — §구현자 전제 P-query) ──
 *  프로젝션(:data db 패키지 — :app 포트가 재사용):
 *    data class BookProgress(val clientUuid: String, val title: String, val author: String?,
 *        val chapterCount: Int, val completedChapterCount: Int)
 *    data class ChapterNode(val clientUuid: String, val parentClientUuid: String?, val position: Int,
 *        val title: String, val completed: Boolean)
 *  SyncDao 조회:
 *    suspend fun booksWithProgress(): List<BookProgress>
 *      — 책별 챕터 수 + 완성 챕터 수(그 챕터의 entry.oneLine 이 non-blank 인 챕터).
 *    suspend fun chapterTree(bookClientUuid: String): List<ChapterNode>
 *      — 해당 책 챕터 전부. completed = 그 챕터의 entry.oneLine non-blank. (부모 우선/position 정렬은 UI flatten 몫)
 *    suspend fun fragmentsByChapter(chapterClientUuid: String): List<FragmentEntity>
 *      — deletedAt IS NULL 인 살아있는 조각만.
 *    suspend fun entryByChapter(chapterClientUuid: String): EntryEntity?   — 챕터당 정리 0/1.
 *    suspend fun rollupOneLines(parentChapterClientUuid: String): List<String>
 *      — parentClientUuid = :parent 인 하위 챕터들의 완성(one_line non-blank) entry.oneLine 목록(롤업 재료).
 *  완성 판정 = one_line non-blank(EntryCompletion 계약과 정합): oneLine IS NOT NULL AND TRIM(oneLine) <> ''.
 */
class SyncDaoQueryTest {

    private lateinit var db: ReadlogDb
    private val dao get() = db.syncDao()

    @Before fun setUp() = runBlocking {
        db = RoomTestSupport.inMemory()
        seed()
    }
    @After fun tearDown() { db.close() }

    private val t0: Instant = Instant.parse("2030-01-01T00:00:00Z")
    private val book = "b0000000-0000-0000-0000-000000000000"
    private val c1 = "c1000000-0000-0000-0000-000000000000"
    private val c2 = "c2000000-0000-0000-0000-000000000000"
    private val c1a = "c1a00000-0000-0000-0000-000000000000"

    /** 책1 → 루트장 c1(완성)·c2(미완성), c1 자식 c1a(완성). c1 에 살아있는 조각 1 + 삭제된 조각 1. */
    private suspend fun seed() {
        dao.upsertBook(BookEntity(book, "책1", "저자", syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertChapter(ChapterEntity(c1, book, null, position = 0, title = "1장", syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertChapter(ChapterEntity(c2, book, null, position = 1, title = "2장", syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertChapter(ChapterEntity(c1a, book, c1, position = 0, title = "1-1절", syncSeq = 0, clientUpdatedAt = t0))

        dao.upsertEntry(EntryEntity("e-c1", c1, "요약", "정리", oneLine = "완성한줄1", completedAt = t0, syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertEntry(EntryEntity("e-c2", c2, "요약", "정리", oneLine = null, completedAt = null, syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertEntry(EntryEntity("e-c1a", c1a, "요약", "정리", oneLine = "자식완성한줄", completedAt = t0, syncSeq = 0, clientUpdatedAt = t0))

        dao.upsertFragment(FragmentEntity("f-live", c1, "p10", "THOUGHT", "살아있는 조각", deletedAt = null, syncSeq = 0, clientUpdatedAt = t0))
        dao.upsertFragment(FragmentEntity("f-del", c1, "p11", "FEELING", "삭제된 조각", deletedAt = t0, syncSeq = 0, clientUpdatedAt = t0))
    }

    @Test fun `booksWithProgress 는 챕터 수와 완성 챕터 수를 센다`() = runBlocking {
        val row = dao.booksWithProgress().single { it.clientUuid == book }
        assertEquals("책1", row.title)
        assertEquals("챕터 3개(c1·c2·c1a)", 3, row.chapterCount)
        assertEquals("완성 챕터 2개(c1·c1a)", 2, row.completedChapterCount)
    }

    @Test fun `chapterTree 는 책의 모든 챕터와 완성 배지를 돌려준다`() = runBlocking {
        val nodes = dao.chapterTree(book)
        assertEquals(3, nodes.size)
        assertTrue("c1 완성", nodes.single { it.clientUuid == c1 }.completed)
        assertFalse("c2 미완성", nodes.single { it.clientUuid == c2 }.completed)
        assertTrue("c1a 완성", nodes.single { it.clientUuid == c1a }.completed)
        assertEquals("자식 부모 링크", c1, nodes.single { it.clientUuid == c1a }.parentClientUuid)
        assertEquals(1, nodes.single { it.clientUuid == c2 }.position)
    }

    @Test fun `fragmentsByChapter 는 살아있는 조각만 돌려준다`() = runBlocking {
        val frags = dao.fragmentsByChapter(c1)
        assertEquals(1, frags.size)
        assertEquals("f-live", frags.single().clientUuid)
    }

    @Test fun `entryByChapter 는 챕터의 정리를 돌려주고 없으면 null`() = runBlocking {
        assertNotNull(dao.entryByChapter(c1))
        assertEquals("완성한줄1", dao.entryByChapter(c1)!!.oneLine)
        assertNull("정리 없는(존재하지 않는) 챕터는 null", dao.entryByChapter("no-such-chapter-uuid"))
    }

    @Test fun `rollupOneLines 는 하위 챕터의 완성 한줄만 모은다`() = runBlocking {
        val rollup = dao.rollupOneLines(c1) // c1 의 자식 = c1a(완성)
        assertEquals(listOf("자식완성한줄"), rollup)
    }

    @Test fun `완성 하위가 없는 챕터의 rollup 은 비어있다`() = runBlocking {
        // c2 는 자식이 없다 → 롤업 재료 없음.
        assertTrue(dao.rollupOneLines(c2).isEmpty())
    }
}
