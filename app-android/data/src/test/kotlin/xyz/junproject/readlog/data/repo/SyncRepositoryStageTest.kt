package xyz.junproject.readlog.data.repo

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.junproject.readlog.data.support.RepoTestSupport
import xyz.junproject.readlog.domain.EntryPayload
import xyz.junproject.readlog.domain.FragmentKind
import xyz.junproject.readlog.domain.FragmentPayload
import java.time.Instant

/**
 * :data stage 확장 blind 테스트 — stageFragmentWrite·stageEntryWrite (spec §2 "stage 3종 추가").
 *
 * 기존 SyncRepositoryFlushTest 하네스(RepoTestSupport: Room JVM + Retrofit/MockWebServer)를 재사용한다.
 * 검증: 원자 미러+outbox 적재 / revision coalesce(+1) / EntryCompletion completedAt 미러링 저장 /
 *       FK 안전(부모 챕터 로컬 부재 시 실패 + 미러·outbox 무적재 롤백).
 *
 * ── 구현자 전제(repo/·db/ 신규 시그니처 — §구현자 전제 P-stage) ──
 *  SyncRepository:
 *    suspend fun stageFragmentWrite(clientUuid: String, chapterClientUuid: String, location: String?,
 *        kind: FragmentKind, memo: String, deletedAt: Instant?)
 *      — clock.now() 스탬프 + FragmentEntity(kind=kind.name) 미러 upsert + outbox revision 원자 증분(coalesce).
 *    suspend fun stageEntryWrite(clientUuid: String, chapterClientUuid: String, summary: String?,
 *        refined: String?, oneLine: String?, completedAt: Instant?)
 *      — completedAt 은 VM(EntryCompletion.resolveCompletedAt) 이 결정해 넘긴 값을 그대로 미러/payload 에 저장.
 *  SyncDao(@Transaction, 기존 stageBookWrite/stageChapterWrite 패턴):
 *    open suspend fun stageFragmentWrite(fragment: FragmentEntity, payloadJson: String, clientUpdatedAt: Instant): Long
 *    open suspend fun stageEntryWrite(entry: EntryEntity, payloadJson: String, clientUpdatedAt: Instant): Long
 *      — 미러(FK 있음) upsert 먼저 → outbox revision 증분. FK 위반 시 SQLite 전체 롤백(고아 outbox 금지).
 *  PayloadCodec.encode 는 이미 Fragment/Entry payload 를 지원(구현 확인됨) — stage 는 그 인코딩을 outbox 에 싣는다.
 */
class SyncRepositoryStageTest {

    private lateinit var h: RepoTestSupport
    private val dao get() = h.db.syncDao()

    @Before fun setUp() { h = RepoTestSupport() }
    @After fun tearDown() { h.shutdown() }

    private val book = "b0000000-0000-0000-0000-000000000000"
    private val chapter = "c0000000-0000-0000-0000-000000000000"

    private suspend fun repo() =
        SyncRepository.create(dao, h.api, { Instant.parse("2030-06-01T00:00:00Z") })

    /** FK 부모(book→chapter)를 로컬에 세워 조각/정리 stage 의 전제를 만든다. */
    private suspend fun SyncRepository.seedParents() {
        stageBookWrite(book, "책", null)
        stageChapterWrite(chapter, book, null, 0, "1장")
    }

    // ── 조각 stage ──

    @Test fun `조각 stage 는 미러와 outbox 를 원자 적재하고 payload 가 왕복한다`() = runBlocking {
        val r = repo()
        r.seedParents()
        val fUuid = "f1111111-1111-1111-1111-111111111111"

        r.stageFragmentWrite(fUuid, chapter, location = "p10", kind = FragmentKind.THOUGHT, memo = "생각", deletedAt = null)

        val mirror = dao.fragmentByUuid(fUuid)
        assertNotNull("미러 적재", mirror)
        assertEquals(FragmentKind.THOUGHT.name, mirror!!.kind)
        assertEquals("생각", mirror.memo)

        val ob = dao.outboxByUuid(fUuid)
        assertNotNull("outbox 적재", ob)
        assertEquals("신규 revision=1", 1L, ob!!.revision)
        val decoded = PayloadCodec.decode(ob.payloadJson)
        assertTrue(decoded is FragmentPayload)
        assertEquals(FragmentKind.THOUGHT, (decoded as FragmentPayload).kind)
    }

    @Test fun `조각 재편집은 outbox 를 coalesce 하며 revision 을 올린다`() = runBlocking {
        val r = repo()
        r.seedParents()
        val fUuid = "f1111111-1111-1111-1111-111111111111"

        r.stageFragmentWrite(fUuid, chapter, "p10", FragmentKind.THOUGHT, "v1", null)
        r.stageFragmentWrite(fUuid, chapter, "p10", FragmentKind.THOUGHT, "v2", null)

        assertEquals("coalesce — outbox 는 1건", 1, dao.outboxAll().count { it.clientUuid == fUuid })
        assertEquals("revision +1", 2L, dao.outboxByUuid(fUuid)!!.revision)
        assertEquals("미러도 최신 memo", "v2", dao.fragmentByUuid(fUuid)!!.memo)
    }

    @Test fun `soft delete stage 는 deletedAt 을 미러·payload 에 실어 원자 적재한다`() = runBlocking {
        val r = repo()
        r.seedParents()
        val fUuid = "f1111111-1111-1111-1111-111111111111"
        val deletedAt = Instant.parse("2030-06-05T00:00:00Z")

        r.stageFragmentWrite(fUuid, chapter, "p10", FragmentKind.SENSE, "감각", deletedAt = deletedAt)

        assertEquals(deletedAt, dao.fragmentByUuid(fUuid)!!.deletedAt)
        val decoded = PayloadCodec.decode(dao.outboxByUuid(fUuid)!!.payloadJson) as FragmentPayload
        assertEquals(deletedAt, decoded.deletedAt)
    }

    @Test fun `부모 챕터가 로컬에 없으면 조각 stage 는 실패하고 미러·outbox 를 남기지 않는다(FK 안전)`() = runBlocking {
        val r = repo() // seedParents 하지 않음 — 챕터 부재
        val fUuid = "f1111111-1111-1111-1111-111111111111"

        var threw = false
        try {
            r.stageFragmentWrite(fUuid, chapter, "p10", FragmentKind.THOUGHT, "고아", null)
        } catch (e: Exception) {
            threw = true // SQLiteConstraintException 계열
        }
        assertTrue("FK 위반은 예외로 표면화", threw)
        assertNull("미러 고아 없음", dao.fragmentByUuid(fUuid))
        assertNull("outbox 고아 없음(핵심 불변식)", dao.outboxByUuid(fUuid))
    }

    // ── 정리 stage ──

    @Test fun `정리 stage 는 completedAt·oneLine 을 미러·payload 에 원자 적재한다`() = runBlocking {
        val r = repo()
        r.seedParents()
        val eUuid = "e1111111-1111-1111-1111-111111111111"
        val completedAt = Instant.parse("2030-06-03T00:00:00Z")

        r.stageEntryWrite(eUuid, chapter, summary = "요약", refined = "정리", oneLine = "한줄", completedAt = completedAt)

        val mirror = dao.entryByUuid(eUuid)
        assertNotNull(mirror)
        assertEquals("한줄", mirror!!.oneLine)
        assertEquals(completedAt, mirror.completedAt)

        val ob = dao.outboxByUuid(eUuid)
        assertNotNull(ob)
        assertEquals(1L, ob!!.revision)
        val decoded = PayloadCodec.decode(ob.payloadJson)
        assertTrue(decoded is EntryPayload)
        assertEquals(completedAt, (decoded as EntryPayload).completedAt)
    }

    @Test fun `정리 재편집은 revision 을 올리고 미러를 최신으로 유지한다`() = runBlocking {
        val r = repo()
        r.seedParents()
        val eUuid = "e1111111-1111-1111-1111-111111111111"

        r.stageEntryWrite(eUuid, chapter, "s1", "r1", null, completedAt = null)
        r.stageEntryWrite(eUuid, chapter, "s2", "r2", "한줄", completedAt = Instant.parse("2030-06-03T00:00:00Z"))

        assertEquals(2L, dao.outboxByUuid(eUuid)!!.revision)
        assertEquals("한줄", dao.entryByUuid(eUuid)!!.oneLine)
    }

    @Test fun `부모 챕터가 없으면 정리 stage 는 실패하고 outbox 를 남기지 않는다(FK 안전)`() = runBlocking {
        val r = repo()
        val eUuid = "e1111111-1111-1111-1111-111111111111"

        var threw = false
        try {
            r.stageEntryWrite(eUuid, chapter, "요약", "정리", "한줄", completedAt = null)
        } catch (e: Exception) {
            threw = true
        }
        assertTrue(threw)
        assertNull(dao.entryByUuid(eUuid))
        assertNull("outbox 고아 없음", dao.outboxByUuid(eUuid))
    }
}
