package xyz.junproject.readlog.data.repo

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.junproject.readlog.data.support.Fixtures
import xyz.junproject.readlog.data.support.RepoTestSupport
import java.time.Instant

/**
 * SyncRepository pull 왕복 blind 테스트 (definition §2 pull 불변식, §6 C-3·C-12·F1).
 *
 * 검증: 공유 pull fixture 적용 + 커서 전진 / pending row skip(로컬 우선) / 삭제 조각 반영 /
 *       PullOutcome 4분기 / 커서 역행 = DomainFailure(비재시도).
 *
 * ── 구현자 전제(repo/ 시그니처) ──
 *  Q1) suspend fun pull(): PullOutcome
 *        — afterSeq = dao.cursor() → api.pull → PullMerge.merge(pendingClientUuids = outbox uuids,
 *          localChapterUuids = 로컬 챕터 uuids) → dao.applyPull(적용 + 커서 원자).
 *  Q2) sealed interface PullOutcome {
 *        data class Success(val newCursor: Long, val applied: Int, val skipped: Int) : PullOutcome
 *        data object ServerUnreachable : PullOutcome
 *        data class HttpError(val status: Int) : PullOutcome
 *        data class DomainFailure(val cause: SyncDomainException) : PullOutcome
 *      }
 *  Q3) dao.fragmentByUuid / entryByUuid / chapterByUuid / bookByUuid(clientUuid): *Entity?
 *  (SyncRepository.create·stageBookWrite 등은 SyncRepositoryFlushTest P1~P6 와 동일)
 */
class SyncRepositoryPullTest {

    private lateinit var h: RepoTestSupport
    private val dao get() = h.db.syncDao()

    @Before fun setUp() { h = RepoTestSupport() }
    @After fun tearDown() { h.shutdown() }

    private suspend fun repo() =
        SyncRepository.create(dao, h.api, { Instant.parse("2030-06-01T00:00:00Z") })

    @Test fun `pull 은 4엔티티를 적용하고 커서를 maxSeq 로 전진시킨다`() = runBlocking {
        val r = repo()
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(Fixtures.text(Fixtures.PULL_RESPONSE)))

        val outcome = r.pull()
        assertTrue(outcome is PullOutcome.Success)
        assertEquals(106L, (outcome as PullOutcome.Success).newCursor)
        assertEquals(106L, dao.cursor())

        assertNotNull(dao.bookByUuid("11111111-1111-1111-1111-111111111111"))
        assertNotNull("부모장 적용", dao.chapterByUuid("22222222-2222-2222-2222-222222222222"))
        assertNotNull("자식장 적용", dao.chapterByUuid("2a2a2a2a-2a2a-2a2a-2a2a-2a2a2a2a2a2a"))
        assertNotNull("살아있는 조각 적용", dao.fragmentByUuid("33333333-3333-3333-3333-333333333333"))
        assertNotNull("완성 entry 적용", dao.entryByUuid("44444444-4444-4444-4444-444444444444"))
    }

    @Test fun `deletedAt 있는 조각은 삭제로 반영되어 미러에 남지 않는다`() = runBlocking {
        val r = repo()
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(Fixtures.text(Fixtures.PULL_RESPONSE)))

        r.pull()
        assertNull("삭제 조각은 upsert 되지 않는다", dao.fragmentByUuid("3d3d3d3d-3d3d-3d3d-3d3d-3d3d3d3d3d3d"))
    }

    @Test fun `pending row 는 서버 echo 로 덮지 않고 skip 한다(로컬 우선)`() = runBlocking {
        val r = repo()
        // 로컬에서 book 111 을 편집(pending outbox + 미러 "로컬유지"). pull 은 같은 uuid 를 "동기화책" 으로 echo.
        r.stageBookWrite("11111111-1111-1111-1111-111111111111", "로컬유지", null)
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(Fixtures.text(Fixtures.PULL_RESPONSE)))

        val outcome = r.pull()
        assertTrue(outcome is PullOutcome.Success)
        assertTrue("skip 이 1건 이상", (outcome as PullOutcome.Success).skipped >= 1)
        assertEquals("pending 로컬 편집이 보존된다", "로컬유지", dao.bookByUuid("11111111-1111-1111-1111-111111111111")!!.title)
        assertNotNull("pending outbox 도 유지", dao.outboxByUuid("11111111-1111-1111-1111-111111111111"))
    }

    @Test fun `fullResync 는 mutex 내부 재검사에서 pending 발견 시 거부하고 서버를 호출하지 않는다(TOCTOU)`() = runBlocking {
        val r = repo()
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "미전송 편집", null) // pending outbox 1건 생성
        val before = dao.cursor()

        val outcome = r.fullResync()

        assertTrue("pending 있으면 거부", outcome is PullOutcome.PendingBlocked)
        assertEquals(1, (outcome as PullOutcome.PendingBlocked).pendingCount)
        assertEquals("거부 시 서버 미호출", 0, h.server.requestCount)
        assertEquals("커서 불변", before, dao.cursor())
        assertNotNull("pending outbox 보존", dao.outboxByUuid(uuid))
    }

    // ── PullOutcome 실패 분기 ──

    @Test fun `pull ServerUnreachable — 소켓 단절시 커서 불변`() = runBlocking {
        val r = repo()
        h.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val before = dao.cursor()

        val outcome = r.pull()
        assertTrue(outcome is PullOutcome.ServerUnreachable)
        assertEquals("실패 시 커서 불변(재시도 안전)", before, dao.cursor())
    }

    @Test fun `pull HttpError — 5xx 시 커서 불변`() = runBlocking {
        val r = repo()
        h.server.enqueue(MockResponse().setResponseCode(503).setBody("{}"))
        val before = dao.cursor()

        val outcome = r.pull()
        assertTrue(outcome is PullOutcome.HttpError)
        assertEquals(503, (outcome as PullOutcome.HttpError).status)
        assertEquals(before, dao.cursor())
    }

    @Test fun `커서 역행 응답은 DomainFailure(비재시도)이고 커서 불변`() = runBlocking {
        val r = repo()
        // 커서를 200 으로 올려둔다.
        dao.applyPull(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), newCursor = 200L)
        // 비어있지 않은 응답의 maxSeq=106 < afterSeq=200 → CursorRegressionException.
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(Fixtures.text(Fixtures.PULL_RESPONSE)))

        val outcome = r.pull()
        assertTrue(outcome is PullOutcome.DomainFailure)
        assertFalse((outcome as PullOutcome.DomainFailure).cause.retryable)
        assertEquals("역행 감지 시 커서 불변", 200L, dao.cursor())
    }
}
