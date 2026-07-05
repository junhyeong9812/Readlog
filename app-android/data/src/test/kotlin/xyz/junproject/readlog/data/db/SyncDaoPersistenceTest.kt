package xyz.junproject.readlog.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import xyz.junproject.readlog.data.support.RoomTestSupport
import java.time.Instant

/**
 * DAO 영속·재시작 blind 테스트 — outbox revision 영속 + 프로세스 재시작(DB close→reopen) 후
 * outbox·커서 보존 (definition §2 "앱 크래시에도 outbox 보존", §6 C-8·C-14 재시작 시나리오).
 *
 * 물리 파일 DB 를 같은 경로로 재오픈해 실제 디스크 영속을 검증한다(in-memory 로는 재시작 의미 없음).
 * 시그니처 전제는 SyncDaoAtomicityTest 의 E1~E5 와 동일.
 */
class SyncDaoPersistenceTest {

    private val t0: Instant = Instant.parse("2030-01-01T00:00:00Z")

    private fun outbox(uuid: String, revision: Long) =
        OutboxEntity(clientUuid = uuid, revision = revision, payloadJson = "{\"k\":1}", clientUpdatedAt = t0)

    private fun book(uuid: String) =
        BookEntity(clientUuid = uuid, title = "책", author = null, syncSeq = 0, clientUpdatedAt = t0)

    @Test
    fun `outbox revision 은 영속되고 재적재시 갱신된다`() = runBlocking {
        val db = RoomTestSupport.inMemory()
        try {
            val uuid = "11111111-1111-1111-1111-111111111111"
            db.syncDao().applyBookWrite(book(uuid), outbox(uuid, revision = 1))
            assertEquals(1L, db.syncDao().outboxByUuid(uuid)!!.revision)

            // 재편집 coalesce → revision 2 로 교체(제자리 upsert).
            db.syncDao().upsertOutbox(outbox(uuid, revision = 2))
            assertEquals(2L, db.syncDao().outboxByUuid(uuid)!!.revision)
            assertEquals("coalesce — 행이 늘지 않는다", 1, db.syncDao().outboxAll().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `재시작(DB close 후 재오픈) 후 outbox 와 커서가 보존된다`() = runBlocking {
        val path = RoomTestSupport.tempDbPath()
        val uuid = "22222222-2222-2222-2222-222222222222"

        // 1) 첫 실행: 미러+outbox 쓰고 pull 로 커서 전진.
        val db1 = RoomTestSupport.fileBacked(path)
        db1.syncDao().applyBookWrite(book(uuid), outbox(uuid, revision = 7))
        db1.syncDao().applyPull(
            books = emptyList(), chapters = emptyList(),
            fragments = emptyList(), entries = emptyList(),
            deletedFragmentUuids = emptyList(), newCursor = 42L,
        )
        db1.close() // 프로세스 종료 모사

        // 2) 재시작: 같은 파일 재오픈.
        val db2 = RoomTestSupport.fileBacked(path)
        try {
            val persisted = db2.syncDao().outboxByUuid(uuid)
            assertNotNull("재시작 후 outbox 보존", persisted)
            assertEquals("revision 보존", 7L, persisted!!.revision)
            assertEquals("커서 보존", 42L, db2.syncDao().cursor())
        } finally {
            db2.close()
        }
    }
}
