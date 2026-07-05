package xyz.junproject.readlog.data.repo

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.Dispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.junproject.readlog.data.support.RepoTestSupport
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * SyncRepository flush 왕복 blind 테스트 (definition §2 flush 불변식, §6 C-1·C-9·C-13·C-8·C-14).
 *
 * 검증: OK 제거 / SKIPPED_STALE current 로컬 반영 / FAILED 유지 / 순차 전송·앞 배치 실패 중단 /
 *       mutex 동시 flush 차단 / flush 중 재편집(revision 게이트) / 클록 시드(DB max) /
 *       FlushOutcome 4분기 / SyncDomainException = DomainFailure 비재시도.
 *
 * ── 구현자 전제(repo/ 시그니처) ──
 *  P1) class SyncRepository(dao, api, wallClock:()->Instant = {Instant.now()}, json = ReadlogJson.json)
 *  P2) suspend fun SyncRepository.Companion.create(dao, api, wallClock, json): SyncRepository
 *        — 생성 시 dao.maxClientUpdatedAt() 로 MonotonicClock 을 시드(재시작 단조성).
 *  P3) suspend fun flush(maxItemsPerBatch: Int = SyncBatch.MAX_ITEMS): FlushOutcome
 *        — outbox claim → SyncBatch.build → **배치 순차 전송, 앞 배치 실패 시 즉시 중단** →
 *          applyResults(revision 게이트) → Room 원자 반영. 프로세스 내 Mutex 로 동시 flush 직렬화.
 *  P4) sealed interface FlushOutcome {
 *        data class Success(val applied: Int, val retained: Int) : FlushOutcome
 *        data object ServerUnreachable : FlushOutcome         // IOException(소켓/타임아웃) — 재시도 가능
 *        data class HttpError(val status: Int) : FlushOutcome  // 4xx/5xx
 *        data class DomainFailure(val cause: SyncDomainException) : FlushOutcome  // 비재시도
 *      }
 *  P5) suspend fun stageBookWrite(clientUuid: String, title: String, author: String?)
 *        — clock.now() 로 clientUpdatedAt 스탬프 + 미러/outbox 원자 적재(applyBookWrite).
 *      suspend fun stageChapterWrite(clientUuid, bookClientUuid, parentClientUuid, position, title)
 *  P6) dao.maxClientUpdatedAt(): Instant?  (전 미러/ outbox 최대 clientUpdatedAt — 클록 시드원).
 */
class SyncRepositoryFlushTest {

    private lateinit var h: RepoTestSupport
    private val dao get() = h.db.syncDao()

    @Before fun setUp() { h = RepoTestSupport() }
    @After fun tearDown() { h.shutdown() }

    private suspend fun repo(wallClock: () -> Instant = { Instant.parse("2030-06-01T00:00:00Z") }) =
        SyncRepository.create(dao, h.api, wallClock)

    private fun okResults(vararg uuids: String): String =
        """{"results":[${uuids.joinToString(",") { """{"clientUuid":"$it","result":"OK"}""" }}]}"""

    // ── FlushOutcome 4분기 ──

    @Test fun `Success — 200 OK 는 outbox 항목을 제거한다`() = runBlocking {
        val r = repo()
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "책", null)
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(okResults(uuid)))

        val outcome = r.flush()
        assertTrue(outcome is FlushOutcome.Success)
        assertNull("OK 항목은 outbox 에서 제거", dao.outboxByUuid(uuid))
    }

    @Test fun `HttpError — 5xx 는 HttpError 이고 outbox 는 불변`() = runBlocking {
        val r = repo()
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "책", null)
        h.server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))

        val outcome = r.flush()
        assertTrue(outcome is FlushOutcome.HttpError)
        assertEquals(500, (outcome as FlushOutcome.HttpError).status)
        assertNotNull("실패 시 전량 유지", dao.outboxByUuid(uuid))
    }

    @Test fun `ServerUnreachable — 소켓 단절은 ServerUnreachable 이고 outbox 는 불변`() = runBlocking {
        val r = repo()
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "책", null)
        h.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val outcome = r.flush()
        assertTrue("IOException 은 ServerUnreachable(재시도 가능)", outcome is FlushOutcome.ServerUnreachable)
        assertNotNull(dao.outboxByUuid(uuid))
    }

    @Test fun `DomainFailure — build 예외는 비재시도이고 네트워크 호출이 없다`() = runBlocking {
        val r = repo()
        val book = "b0000000-0000-0000-0000-000000000000"
        r.stageBookWrite(book, "책", null) // FK 부모(스테이지 성공 조건) — 이후 OK 응답을 심지 않으므로 flush 는 전송 전 build 에서 실패
        // 같은 책 챕터 2개 = 그룹 크기 2. maxItemsPerBatch=1 → OversizedChapterGroupException(원자 그룹 분할 불가).
        r.stageChapterWrite("c1111111-1111-1111-1111-111111111111", book, null, 0, "1장")
        r.stageChapterWrite("c2222222-2222-2222-2222-222222222222", book, null, 1, "2장")

        val outcome = r.flush(maxItemsPerBatch = 1)
        assertTrue(outcome is FlushOutcome.DomainFailure)
        assertFalse("비재시도(계약)", (outcome as FlushOutcome.DomainFailure).cause.retryable)
        assertEquals("도메인 실패는 서버로 나가지 않는다", 0, h.server.requestCount)
        assertNotNull("outbox 불변", dao.outboxByUuid("c1111111-1111-1111-1111-111111111111"))
    }

    // ── 항목별 처리: OK 제거 / STALE current 반영 / FAILED 유지 ──

    @Test fun `한 배치 응답에서 OK 제거·STALE current 로컬반영·FAILED 유지가 각각 적용된다`() = runBlocking {
        val r = repo()
        val ok = "11111111-1111-1111-1111-111111111111"
        val stale = "22222222-2222-2222-2222-222222222222"
        val failed = "33333333-3333-3333-3333-333333333333"
        r.stageBookWrite(ok, "OK책", null)
        r.stageBookWrite(stale, "로컬제목", null)   // 서버가 STALE 로 되돌릴 대상
        r.stageBookWrite(failed, "실패책", null)

        // current = BookPull shape(서버 현재 스냅샷). STALE 항목은 제거 + 미러가 서버값으로 갱신돼야 한다.
        val body = """
          {"results":[
            {"clientUuid":"$ok","result":"OK"},
            {"clientUuid":"$stale","result":"SKIPPED_STALE","current":{
               "id":9,"clientUuid":"$stale","title":"서버최신","author":null,
               "syncSeq":50,"clientUpdatedAt":"2030-01-02T00:00:00Z"}},
            {"clientUuid":"$failed","result":"FAILED","code":"SYNC_REF_NOT_FOUND"}
          ]}
        """.trimIndent()
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        r.flush()

        assertNull("OK → 제거", dao.outboxByUuid(ok))
        assertNull("STALE(current 유효) → 제거", dao.outboxByUuid(stale))
        assertEquals("STALE current 로 미러 갱신", "서버최신", dao.bookByUuid(stale)!!.title)
        assertNotNull("FAILED → 유지(재시도)", dao.outboxByUuid(failed))
    }

    // ── 순차 전송 · 앞 배치 실패 중단 ──

    @Test fun `앞 배치가 실패하면 다음 배치를 보내지 않고 중단한다`() = runBlocking {
        val r = repo()
        val a = "11111111-1111-1111-1111-111111111111"
        val b = "22222222-2222-2222-2222-222222222222"
        r.stageBookWrite(a, "책A", null)
        r.stageBookWrite(b, "책B", null)
        // maxItemsPerBatch=1 → 책 2개 = 2 배치. 첫 배치 500 → 중단.
        h.server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        h.server.enqueue(MockResponse().setResponseCode(200).setBody(okResults(b))) // 보내지면 안 됨

        val outcome = r.flush(maxItemsPerBatch = 1)
        assertTrue(outcome is FlushOutcome.HttpError)
        assertEquals("두 번째 배치는 전송되지 않는다", 1, h.server.requestCount)
        assertNotNull(dao.outboxByUuid(a))
        assertNotNull(dao.outboxByUuid(b))
    }

    // ── mutex 동시 flush 차단 ──

    // [런타임 정합 수정 — 의미(동시 flush 직렬화 검증) 불변, 워커 보고]
    //   단일 스레드 runBlocking 이벤트루프에서는 `async { r.flush() }`(A)가 바로 뒤의 blocking
    //   `firstInFlight.await()` 때문에 시작조차 못 해(스레드 점유) 첫 전송이 굶는다(requestCount 0).
    //   테스트가 검증하려는 "진짜 동시성"을 성립시키려 이 메서드만 IO 풀에서 돌린다(assert·구조 불변).
    @Test fun `동시 flush 는 mutex 로 직렬화되어 겹쳐 전송되지 않는다`() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val r = repo()
        r.stageBookWrite("11111111-1111-1111-1111-111111111111", "책", null)

        val firstInFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                firstInFlight.countDown()
                release.await(5, TimeUnit.SECONDS) // 첫 요청을 붙잡아 mutex 보유 구간 연장
                return MockResponse().setResponseCode(200)
                    .setBody(okResults("11111111-1111-1111-1111-111111111111"))
            }
        }

        coroutineScope {
            val a = async { r.flush() }
            firstInFlight.await(5, TimeUnit.SECONDS)     // A 가 요청을 보내 mutex 보유 중
            val b = async { r.flush() }                  // B 는 mutex 대기 — 전송 금지
            Thread.sleep(200)
            assertEquals("A 가 mutex 를 쥔 동안 B 는 전송하지 못한다", 1, h.server.requestCount)
            release.countDown()
            a.await(); b.await()
        }
        // 겹치지 않았음 — B 는 A 커밋(outbox 비움) 후 재클레임하여 빈 outbox 를 본다(추가 전송 없음).
        assertEquals(1, h.server.requestCount)
    }

    // ── flush 중 재편집 (revision 게이트) ──

    @Test fun `flush 중 재편집된 항목은 OK 응답에도 제거되지 않는다(revision 불일치)`() = runBlocking {
        val r = repo()
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "v1", null) // revision 1 로 클레임됨

        h.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // 서버 응답 전 재편집 발생 → revision 2. 클레임(1)과 불일치 → 응답 적용에서 유지돼야 한다.
                runBlocking { r.stageBookWrite(uuid, "v2", null) }
                return MockResponse().setResponseCode(200).setBody(okResults(uuid))
            }
        }

        r.flush()
        val retained = dao.outboxByUuid(uuid)
        assertNotNull("재편집 발생 → OK 여도 유지(revision 게이트)", retained)
        assertEquals("최신 편집 revision 보존", 2L, retained!!.revision)
    }

    // ── 클록 시드 (DB max) ──

    @Test fun `클록은 DB max clientUpdatedAt 로 시드되어 재시작 후에도 과거로 되감기지 않는다`() = runBlocking {
        // DB 에 미래(2031) 스냅샷을 심고, 벽시계는 과거(2030)로 준다 → 새 쓰기는 시드+1ms 로 단조 전진.
        val future = Instant.parse("2031-01-01T00:00:00Z")
        dao.applyBookWrite(
            xyz.junproject.readlog.data.db.BookEntity(
                clientUuid = "seed0000-0000-0000-0000-000000000000",
                title = "시드", author = null, syncSeq = 0, clientUpdatedAt = future,
            ),
            xyz.junproject.readlog.data.db.OutboxEntity(
                clientUuid = "seed0000-0000-0000-0000-000000000000",
                revision = 1, payloadJson = "{}", clientUpdatedAt = future,
            ),
        )

        val r = repo(wallClock = { Instant.parse("2030-06-01T00:00:00Z") }) // 시드보다 과거
        val uuid = "11111111-1111-1111-1111-111111111111"
        r.stageBookWrite(uuid, "새글", null)

        val stamped = dao.outboxByUuid(uuid)!!.clientUpdatedAt
        assertTrue("클록 시드 단조성 — 새 스탬프는 DB max 보다 뒤", stamped.isAfter(future))
    }
}
