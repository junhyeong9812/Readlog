package xyz.junproject.readlog.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.junproject.readlog.data.db.BookEntity
import xyz.junproject.readlog.data.db.ChapterEntity
import xyz.junproject.readlog.data.db.Converters
import xyz.junproject.readlog.data.db.OutboxEntity
import xyz.junproject.readlog.data.db.ReadlogDb
import xyz.junproject.readlog.data.db.RemovedOutbox
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.data.repo.SyncRepository
import xyz.junproject.readlog.data.support.RepoTestSupport
import xyz.junproject.readlog.data.support.RoomTestSupport
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * T5 p03 리뷰 반영 수정의 회귀 방어(fix-verification, R11). 각 테스트는 특정 수정(R-id)이 되돌아가면
 * 실패하도록 좁게 겨눈다 — blind 스펙 테스트가 아니라 "이 결함이 다시 생기면 잡는" 가드다.
 */
class SyncFixVerificationTest {

    private val t0: Instant = Instant.parse("2030-01-01T00:00:00Z")

    // ── R1: @Upsert(REPLACE 아님) — book 재upsert 가 CASCADE 로 자식 챕터를 지우지 않는다 ──

    @Test fun `R1 - book 재upsert 후에도 자식 챕터가 보존된다`() = runBlocking {
        val db = RoomTestSupport.inMemory()
        try {
            val dao = db.syncDao()
            val bookUuid = "b0000000-0000-0000-0000-000000000000"
            val chapterUuid = "c0000000-0000-0000-0000-000000000000"
            dao.upsertBook(BookEntity(bookUuid, "책v1", null, 0, t0))
            dao.upsertChapter(ChapterEntity(chapterUuid, bookUuid, null, 0, "1장", 0, t0))

            // book 을 다시 upsert(제목 변경) — REPLACE 였다면 DELETE→INSERT 로 FK CASCADE 가 챕터를 전멸시킨다.
            dao.upsertBook(BookEntity(bookUuid, "책v2", "저자", 0, t0))

            assertEquals("책v2", dao.bookByUuid(bookUuid)!!.title)
            assertNotNull("@Upsert 는 UPDATE 라 자식 챕터가 살아남는다(R1)", dao.chapterByUuid(chapterUuid))
        } finally {
            db.close()
        }
    }

    // ── A-1: 동시 stage 동일 uuid → revision 유일(원자 증분, 누락 없음) ──

    @Test fun `A1 - 동시 stage 동일 uuid 는 revision 을 누락 없이 증분한다`() {
        val path = RoomTestSupport.tempDbPath()
        val db: ReadlogDb = RoomTestSupport.fileBacked(path)
        try {
            val dao = db.syncDao()
            val uuid = "a1000000-0000-0000-0000-000000000000"
            val n = 16
            val finalRevision = runBlocking(Dispatchers.IO) {
                coroutineScope {
                    (1..n).map {
                        async {
                            dao.stageBookWrite(BookEntity(uuid, "책", null, 0, t0), "{\"v\":1,\"type\":\"BOOK\"}", t0)
                        }
                    }.awaitAll()
                }
                dao.outboxByUuid(uuid)!!.revision
            }
            // read-increment-write 경합이 있었다면 revision < n(누락). 원자 증분이면 정확히 n.
            assertEquals("동시 stage $n 회 → revision 유일·누락 없음(A-1)", n.toLong(), finalRevision)
        } finally {
            db.close()
        }
    }

    // ── R2: revision 조건부 삭제 — claim 이후 재편집(revision 불일치)이면 삭제되지 않는다 ──

    @Test fun `R2 - revision 불일치 항목은 조건부 삭제로 남는다`() = runBlocking {
        val db = RoomTestSupport.inMemory()
        try {
            val dao = db.syncDao()
            val uuid = "22000000-0000-0000-0000-000000000000"
            dao.applyBookWrite(BookEntity(uuid, "책", null, 0, t0), OutboxEntity(uuid, 1, "{}", t0))
            // claim(revision=1) 이후 재편집 → revision 2.
            dao.upsertOutbox(OutboxEntity(uuid, 2, "{}", t0))

            // claim 당시 revision(1)로 삭제 시도 → 불일치라 남아야 한다.
            dao.applyFlushResults(listOf(RemovedOutbox(uuid, 1L)), emptyList(), emptyList(), emptyList(), emptyList())
            assertNotNull("revision 불일치 → 삭제 금지(R2)", dao.outboxByUuid(uuid))
            assertEquals(2L, dao.outboxByUuid(uuid)!!.revision)

            // 실제 현재 revision(2)로 삭제하면 제거된다.
            dao.applyFlushResults(listOf(RemovedOutbox(uuid, 2L)), emptyList(), emptyList(), emptyList(), emptyList())
            assertNull("revision 일치 → 삭제(R2)", dao.outboxByUuid(uuid))
        } finally {
            db.close()
        }
    }

    // ── R3: STALE 적용 시 미러 syncSeq 가 서버 current 값으로 갱신된다 ──

    @Test fun `R3 - STALE current 적용은 미러 syncSeq 를 서버 값으로 갱신한다`() = runBlocking {
        val h = RepoTestSupport()
        try {
            val dao = h.db.syncDao()
            val r = SyncRepository.create(dao, h.api, { Instant.parse("2030-06-01T00:00:00Z") })
            val uuid = "33000000-0000-0000-0000-000000000000"
            r.stageBookWrite(uuid, "로컬제목", null)

            val body = """
              {"results":[
                {"clientUuid":"$uuid","result":"SKIPPED_STALE","current":{
                   "id":9,"clientUuid":"$uuid","title":"서버최신","author":null,
                   "syncSeq":50,"clientUpdatedAt":"2030-01-02T00:00:00Z"}}
              ]}
            """.trimIndent()
            h.server.enqueue(MockResponse().setResponseCode(200).setBody(body))

            r.flush()
            val book = dao.bookByUuid(uuid)!!
            assertEquals("STALE current 로 미러 갱신", "서버최신", book.title)
            assertEquals("미러 syncSeq = 서버 current.syncSeq(R3)", 50L, book.syncSeq)
        } finally {
            h.shutdown()
        }
    }

    // ── R8/A-2: epochMicro 저장 — 마이크로초 보존 + 나노초 절단(MICROS 계약) ──

    @Test fun `R8 - Instant 왕복은 마이크로초를 보존하고 나노초를 절단한다`() = runBlocking {
        // 순수 변환 계약: truncatedTo(MICROS) 와 동등.
        val nanos = Instant.parse("2030-01-01T00:00:00.123456789Z")
        val roundTripped = Converters.longToInstant(Converters.instantToLong(nanos))!!
        assertEquals("마이크로 보존 + 나노 절단 = truncatedTo(MICROS)", nanos.truncatedTo(ChronoUnit.MICROS), roundTripped)
        assertEquals(123_456_000, roundTripped.nano) // 나노 자리(…789)는 버려진다
        assertNotEquals("나노초는 보존되지 않는다", nanos, roundTripped)

        // DB 왕복도 동일(sub-ms = 마이크로 자릿수 보존).
        val db = RoomTestSupport.inMemory()
        try {
            val dao = db.syncDao()
            val subMs = Instant.parse("2030-01-01T00:00:00.001234Z") // 1234 마이크로초
            val uuid = "88000000-0000-0000-0000-000000000000"
            dao.upsertBook(BookEntity(uuid, "책", null, 0, subMs))
            assertEquals("DB 왕복이 sub-ms(마이크로) 를 보존한다", subMs, dao.bookByUuid(uuid)!!.clientUpdatedAt)
        } finally {
            db.close()
        }
    }

    // ── R5/A-3: pull 의 미지 FragmentKind → 전체 실패(MalformedResponse), 커서 불변(유실 0) ──

    @Test fun `R5 - pull 의 미지 kind 는 MalformedResponse 이고 커서 불변`() = runBlocking {
        val h = RepoTestSupport()
        try {
            val dao = h.db.syncDao()
            val r = SyncRepository.create(dao, h.api, { Instant.parse("2030-06-01T00:00:00Z") })
            val body = """
              {"books":[],"chapters":[],"fragments":[
                 {"id":20,"clientUuid":"33333333-3333-3333-3333-333333333333",
                  "chapterClientUuid":"22222222-2222-2222-2222-222222222222",
                  "location":null,"kind":"MADNESS","memo":"m","deletedAt":null,
                  "syncSeq":104,"clientUpdatedAt":"2030-01-01T00:00:13+09:00"}],
               "entries":[],"maxSeq":104}
            """.trimIndent()
            h.server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val before = dao.cursor()

            val outcome = r.pull()
            assertTrue("미지 kind → MalformedResponse(R5·A-3)", outcome is PullOutcome.MalformedResponse)
            assertTrue(
                "메시지에 앱 업데이트 안내",
                (outcome as PullOutcome.MalformedResponse).reason.contains("앱 업데이트"),
            )
            assertEquals("커서 불변(변경 유실 0)", before, dao.cursor())
        } finally {
            h.shutdown()
        }
    }

    // ── R4: 역직렬화 불가 응답 → MalformedResponse, outbox 불변 ──

    @Test fun `R4 - 역직렬화 실패 응답은 MalformedResponse 이고 outbox 불변`() = runBlocking {
        val h = RepoTestSupport()
        try {
            val dao = h.db.syncDao()
            val r = SyncRepository.create(dao, h.api, { Instant.parse("2030-06-01T00:00:00Z") })
            val uuid = "44000000-0000-0000-0000-000000000000"
            r.stageBookWrite(uuid, "책", null)
            // results 가 배열이 아님 → SyncBatchResponseDto 역직렬화 실패.
            h.server.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":"not-an-array"}"""))

            val outcome = r.flush()
            assertTrue("역직렬화 실패 → MalformedResponse(R4)", outcome is FlushOutcome.MalformedResponse)
            assertNotNull("실패 시 outbox 불변", dao.outboxByUuid(uuid))
        } finally {
            h.shutdown()
        }
    }

    // ── 루프2 파싱 가드 ──

    @org.junit.Test
    fun `루프2 - 잘못된 타임스탬프 pull 은 MalformedResponse 커서 불변`() = kotlinx.coroutines.runBlocking {
        val h = xyz.junproject.readlog.data.support.RepoTestSupport()
        val dao = h.db.syncDao()
        val repo = xyz.junproject.readlog.data.repo.SyncRepository.create(dao, h.api, { java.time.Instant.parse("2030-06-01T00:00:00Z") })
        h.server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody(
            """{"books":[{"clientUuid":"b1","syncSeq":5,"clientUpdatedAt":"NOT-A-TIME","title":"t","author":null}],"chapters":[],"fragments":[],"entries":[],"maxSeq":5}"""
        ))
        val out = repo.pull()
        org.junit.Assert.assertTrue(out is xyz.junproject.readlog.data.repo.PullOutcome.MalformedResponse)
        org.junit.Assert.assertEquals(0L, dao.cursor())
        h.shutdown()
    }

    @org.junit.Test
    fun `루프2 - STALE current 의 비수치 syncSeq 는 기존 값을 보존한다`() {
        val dto = xyz.junproject.readlog.data.net.SyncBatchResponseDto(
            results = listOf(
                xyz.junproject.readlog.data.net.SyncItemResultDto(
                    clientUuid = "u1", result = xyz.junproject.readlog.data.net.SyncResultDto.SKIPPED_STALE,
                    current = kotlinx.serialization.json.buildJsonObject {
                        put("syncSeq", kotlinx.serialization.json.JsonPrimitive("oops"))
                    },
                ),
            ),
        )
        val seqs = xyz.junproject.readlog.data.net.SyncDtoMapper.currentSyncSeqByUuid(dto)
        org.junit.Assert.assertTrue(seqs.isEmpty())   // skip → resolveSyncSeq 가 기존 보존 경로
    }
}
