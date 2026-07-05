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
 * DAO 원자성 blind 테스트 — "엔티티 저장 + outbox 적재 = 한 트랜잭션"·"pull 적용 + 커서 = 한 트랜잭션"
 * (definition §2 Room 불변식, §6 C-3·C-8·C-14). 실 Room(@Transaction) 메서드를 JVM(BundledSQLiteDriver)로 구동.
 *
 * 실패 주입 = **FK 위반**(부모 부재). SQLite 는 트랜잭션 내 임의 문장 실패 시 전체를 롤백하므로,
 * (a) 짝-쓰기에서 엔티티 insert 실패 → outbox 미영속(고아 outbox 금지) 과
 * (b) 다-문장 pull 에서 뒤 문장 실패 → 앞서 성공한 upsert·커서까지 롤백 을 각각 검증한다.
 *
 * ── 구현자 전제(db/ 시그니처) ──
 *  E1) 미러 엔티티(@Entity): BookEntity(clientUuid PK, title, author:String?, syncSeq:Long, clientUpdatedAt:Instant),
 *      ChapterEntity(clientUuid PK, bookClientUuid, parentClientUuid:String?, position:Int, title, syncSeq, clientUpdatedAt)
 *        ‑ @ForeignKey(BookEntity.clientUuid ← bookClientUuid) 선언(고아 챕터 차단),
 *      FragmentEntity·EntryEntity(생략 — pull 테스트에서만 필요 시 사용).
 *  E2) OutboxEntity(clientUuid PK, revision:Long, payloadJson:String, clientUpdatedAt:Instant).
 *  E3) SyncCursorEntity(id:Int=0 PK, maxSeq:Long) — 1행 커서 테이블.
 *  E4) @Database(version=1) ReadlogDb.syncDao(): SyncDao. **FK 강제 활성**(Room 기본 PRAGMA foreign_keys=ON,
 *      BundledSQLiteDriver 도 존중). Instant TypeConverter(예: epochMilli Long 또는 ISO String) 등록.
 *  E5) SyncDao(@Dao):
 *        @Transaction suspend fun applyBookWrite(book: BookEntity, outbox: OutboxEntity)
 *        @Transaction suspend fun applyChapterWrite(chapter: ChapterEntity, outbox: OutboxEntity)
 *        @Transaction suspend fun applyPull(
 *            books: List<BookEntity>, chapters: List<ChapterEntity>,
 *            fragments: List<FragmentEntity>, entries: List<EntryEntity>,
 *            deletedFragmentUuids: List<String>, newCursor: Long)
 *        suspend fun outboxAll(): List<OutboxEntity>
 *        suspend fun outboxByUuid(clientUuid: String): OutboxEntity?
 *        suspend fun bookByUuid(clientUuid: String): BookEntity?
 *        suspend fun chapterByUuid(clientUuid: String): ChapterEntity?
 *        suspend fun cursor(): Long   // SyncCursor 없으면 0
 */
class SyncDaoAtomicityTest {

    private lateinit var db: ReadlogDb
    private val dao get() = db.syncDao()

    @Before fun setUp() { db = RoomTestSupport.inMemory() }
    @After fun tearDown() { db.close() }

    private val t0: Instant = Instant.parse("2030-01-01T00:00:00Z")

    private fun book(uuid: String, title: String = "책") =
        BookEntity(clientUuid = uuid, title = title, author = null, syncSeq = 0, clientUpdatedAt = t0)

    private fun chapter(uuid: String, bookUuid: String) =
        ChapterEntity(
            clientUuid = uuid, bookClientUuid = bookUuid, parentClientUuid = null,
            position = 0, title = "장", syncSeq = 0, clientUpdatedAt = t0,
        )

    private fun outbox(uuid: String, revision: Long = 1) =
        OutboxEntity(clientUuid = uuid, revision = revision, payloadJson = "{}", clientUpdatedAt = t0)

    @Test
    fun `정상 경로 — applyBookWrite 는 미러와 outbox 를 함께 영속한다`() = runBlocking {
        dao.applyBookWrite(book("11111111-1111-1111-1111-111111111111"), outbox("11111111-1111-1111-1111-111111111111"))

        assertNotNull(dao.bookByUuid("11111111-1111-1111-1111-111111111111"))
        assertNotNull(dao.outboxByUuid("11111111-1111-1111-1111-111111111111"))
    }

    @Test
    fun `짝-쓰기 실패는 outbox 를 남기지 않는다 — 엔티티 insert 실패시 둘 다 롤백`() = runBlocking {
        // book 부재 → chapter 의 FK 위반 → applyChapterWrite 전체 롤백. outbox 고아가 남으면 안 된다.
        val cUuid = "22222222-2222-2222-2222-222222222222"
        var threw = false
        try {
            dao.applyChapterWrite(chapter(cUuid, bookUuid = "deadbeef-0000-0000-0000-000000000000"), outbox(cUuid))
        } catch (e: Exception) {
            threw = true // SQLiteConstraintException 계열
        }
        assertTrue("FK 위반은 예외로 표면화돼야 한다", threw)
        assertNull("롤백 — 챕터 미러 없음", dao.chapterByUuid(cUuid))
        assertNull("롤백 — outbox 고아 없음(핵심 불변식)", dao.outboxByUuid(cUuid))
    }

    @Test
    fun `pull 적용 + 커서는 한 트랜잭션 — 뒤 문장 실패시 앞 upsert 와 커서 모두 롤백`() = runBlocking {
        // 앞 책은 유효(성공), 뒤 챕터는 부모 책 부재(FK 실패) → 전체 롤백. 커서도 전진하면 안 된다.
        val goodBook = book("11111111-1111-1111-1111-111111111111")
        val orphanChapter = chapter("33333333-3333-3333-3333-333333333333", bookUuid = "deadbeef-0000-0000-0000-000000000000")
        val before = dao.cursor()

        var threw = false
        try {
            dao.applyPull(
                books = listOf(goodBook),
                chapters = listOf(orphanChapter),
                fragments = emptyList(),
                entries = emptyList(),
                deletedFragmentUuids = emptyList(),
                newCursor = 999L,
            )
        } catch (e: Exception) {
            threw = true
        }
        assertTrue(threw)
        assertNull("앞서 성공한 book upsert 도 롤백돼야 한다", dao.bookByUuid("11111111-1111-1111-1111-111111111111"))
        assertEquals("커서는 전진하지 않는다(원자 실패)", before, dao.cursor())
    }

    @Test
    fun `pull 정상 적용은 미러와 커서를 함께 전진시킨다`() = runBlocking {
        val b = book("11111111-1111-1111-1111-111111111111")
        val ch = chapter("22222222-2222-2222-2222-222222222222", bookUuid = "11111111-1111-1111-1111-111111111111")
        dao.applyPull(
            books = listOf(b), chapters = listOf(ch),
            fragments = emptyList(), entries = emptyList(),
            deletedFragmentUuids = emptyList(), newCursor = 106L,
        )
        assertNotNull(dao.bookByUuid("11111111-1111-1111-1111-111111111111"))
        assertNotNull(dao.chapterByUuid("22222222-2222-2222-2222-222222222222"))
        assertEquals(106L, dao.cursor())
        assertFalse(dao.outboxAll().isNotEmpty()) // pull 은 outbox 를 만들지 않는다
    }
}
