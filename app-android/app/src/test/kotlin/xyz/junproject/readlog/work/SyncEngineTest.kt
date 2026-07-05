package xyz.junproject.readlog.work

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.CursorRegressionException
import xyz.junproject.readlog.vm.support.FakeReadlogRepository
import xyz.junproject.readlog.vm.sync.SyncEngine
import xyz.junproject.readlog.vm.sync.SyncResult

/**
 * SyncEngine blind 테스트 (T6 §계획 "Outcome→Result 매핑" + "flush 후 pull 순차" + "예외 미방치").
 *
 * WorkManager/Android 비종속 순수 로직 절단면을 검증한다(TestListenableWorkerBuilder 경로는 SyncWorkerTest
 * 가 Result 번역만 별도 확인). SyncWorker.doWork() 는 이 엔진을 얇게 감싸 SyncResult→ListenableWorker.Result
 * 로만 번역하는 어댑터여야 한다(로직은 전부 여기로 격리 — 구현자 전제 P-Engine).
 *
 * ── 구현자 전제(§구현자 전제 P-Engine) ──
 *  package xyz.junproject.readlog.vm.sync
 *  enum class SyncResult { SUCCESS, RETRY, FAILURE }
 *  object SyncEngine {
 *    fun classify(o: FlushOutcome): SyncResult
 *    fun classify(o: PullOutcome): SyncResult
 *    fun combine(flush: SyncResult, pull: SyncResult): SyncResult   // 우선순위 RETRY > FAILURE > SUCCESS
 *    suspend fun run(repo: ReadlogRepository): SyncResult           // flush() → pull() 순차, 예외 catch → RETRY
 *  }
 *  분류 계약(T6 기준소스 — 비재시도 Outcome=FAILURE, 전송성 오류=RETRY):
 *   Success·PendingBlocked = SUCCESS
 *   ServerUnreachable·HttpError(5xx) = RETRY
 *   HttpError(비 5xx: 4xx 등)·DomainFailure·MalformedResponse = FAILURE
 */
class SyncEngineTest {

    private val domainErr = CursorRegressionException(10, 5) // SyncDomainException 구체 인스턴스

    // ── FlushOutcome 분류 전수 ──

    @Test fun `flush Success 는 SUCCESS`() =
        assertEquals(SyncResult.SUCCESS, SyncEngine.classify(FlushOutcome.Success(applied = 3, retained = 0)))

    @Test fun `flush ServerUnreachable 는 RETRY`() =
        assertEquals(SyncResult.RETRY, SyncEngine.classify(FlushOutcome.ServerUnreachable))

    @Test fun `flush HttpError 500 은 RETRY`() =
        assertEquals(SyncResult.RETRY, SyncEngine.classify(FlushOutcome.HttpError(500)))

    @Test fun `flush HttpError 503 은 RETRY`() =
        assertEquals(SyncResult.RETRY, SyncEngine.classify(FlushOutcome.HttpError(503)))

    @Test fun `flush HttpError 401 은 FAILURE (비재시도)`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(FlushOutcome.HttpError(401)))

    @Test fun `flush HttpError 400 은 FAILURE`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(FlushOutcome.HttpError(400)))

    @Test fun `flush HttpError 404 는 FAILURE`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(FlushOutcome.HttpError(404)))

    @Test fun `flush DomainFailure 는 FAILURE (비재시도)`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(FlushOutcome.DomainFailure(domainErr)))

    @Test fun `flush MalformedResponse 는 FAILURE (비재시도)`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(FlushOutcome.MalformedResponse("미지 필드")))

    // ── PullOutcome 분류 전수 ──

    @Test fun `pull Success 는 SUCCESS`() =
        assertEquals(SyncResult.SUCCESS, SyncEngine.classify(PullOutcome.Success(newCursor = 9, applied = 2, skipped = 0)))

    @Test fun `pull PendingBlocked 는 SUCCESS (재시도 무의미 — 미전송은 다음 즉시요청이 flush)`() =
        assertEquals(SyncResult.SUCCESS, SyncEngine.classify(PullOutcome.PendingBlocked(pendingCount = 4)))

    @Test fun `pull ServerUnreachable 는 RETRY`() =
        assertEquals(SyncResult.RETRY, SyncEngine.classify(PullOutcome.ServerUnreachable))

    @Test fun `pull HttpError 500 은 RETRY`() =
        assertEquals(SyncResult.RETRY, SyncEngine.classify(PullOutcome.HttpError(500)))

    @Test fun `pull HttpError 403 은 FAILURE`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(PullOutcome.HttpError(403)))

    @Test fun `pull DomainFailure 는 FAILURE`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(PullOutcome.DomainFailure(domainErr)))

    @Test fun `pull MalformedResponse 는 FAILURE`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.classify(PullOutcome.MalformedResponse("미지 kind")))

    // ── combine 우선순위: RETRY > FAILURE > SUCCESS ──

    @Test fun `둘 다 SUCCESS 면 SUCCESS`() =
        assertEquals(SyncResult.SUCCESS, SyncEngine.combine(SyncResult.SUCCESS, SyncResult.SUCCESS))

    @Test fun `한쪽 RETRY 면 RETRY (flush)`() =
        assertEquals(SyncResult.RETRY, SyncEngine.combine(SyncResult.RETRY, SyncResult.SUCCESS))

    @Test fun `한쪽 RETRY 면 RETRY (pull)`() =
        assertEquals(SyncResult.RETRY, SyncEngine.combine(SyncResult.SUCCESS, SyncResult.RETRY))

    @Test fun `한쪽 FAILURE 면 FAILURE (flush)`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.combine(SyncResult.FAILURE, SyncResult.SUCCESS))

    @Test fun `한쪽 FAILURE 면 FAILURE (pull)`() =
        assertEquals(SyncResult.FAILURE, SyncEngine.combine(SyncResult.SUCCESS, SyncResult.FAILURE))

    // RETRY 와 FAILURE 충돌 시 RETRY 우선(전송성 오류가 상존하면 백오프 재시도 유지 — 계약 선택, 구현자 전제 참조).
    @Test fun `RETRY 와 FAILURE 충돌은 RETRY 우선 (flush retry pull fail)`() =
        assertEquals(SyncResult.RETRY, SyncEngine.combine(SyncResult.RETRY, SyncResult.FAILURE))

    @Test fun `RETRY 와 FAILURE 충돌은 RETRY 우선 (flush fail pull retry)`() =
        assertEquals(SyncResult.RETRY, SyncEngine.combine(SyncResult.FAILURE, SyncResult.RETRY))

    // ── run(): flush → pull 순차 + 조합 + 예외 미방치 ──

    @Test fun `run 은 flush 뒤 pull 을 순차 호출하고 둘 다 성공이면 SUCCESS`() = runTest {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.Success(applied = 1, retained = 0)
            pullResult = PullOutcome.Success(newCursor = 5, applied = 2, skipped = 0)
        }
        val result = SyncEngine.run(repo)
        assertEquals(SyncResult.SUCCESS, result)
        assertEquals("flush 먼저, pull 나중 — 순차", listOf("flush", "pull"), repo.calls)
    }

    @Test fun `run 은 flush 가 비성공이어도 pull 을 계속 시도한다`() = runTest {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.ServerUnreachable
            pullResult = PullOutcome.Success(newCursor = 5, applied = 0, skipped = 0)
        }
        val result = SyncEngine.run(repo)
        assertEquals("flush RETRY → 조합 RETRY", SyncResult.RETRY, result)
        assertEquals("flush 실패에도 pull 은 호출됨", listOf("flush", "pull"), repo.calls)
    }

    @Test fun `run 은 flush 비재시도 실패면 FAILURE`() = runTest {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.HttpError(400)
            pullResult = PullOutcome.Success(newCursor = 5, applied = 0, skipped = 0)
        }
        assertEquals(SyncResult.FAILURE, SyncEngine.run(repo))
    }

    @Test fun `run 은 pull 이 전송성 오류면 RETRY`() = runTest {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.Success(applied = 0, retained = 0)
            pullResult = PullOutcome.HttpError(500)
        }
        assertEquals(SyncResult.RETRY, SyncEngine.run(repo))
    }

    @Test fun `run 은 예외를 방치하지 않고 RETRY 로 흡수한다 (백오프 재시도)`() = runTest {
        val repo = ThrowingFlushRepository()
        val result = SyncEngine.run(repo) // 던지면 이 줄에서 테스트 실패 — "예외 미방치" 계약
        assertEquals(SyncResult.RETRY, result)
        assertEquals("flush 예외로 pull 도달 전 중단", listOf("flush"), repo.calls)
    }

    // CancellationException 은 RETRY 로 흡수하면 협조적 취소가 깨진다 — 그대로 재전파해야 한다(구조적 동시성 계약).
    @Test fun `run 은 CancellationException 은 흡수하지 않고 재전파한다`() = runTest {
        val repo = ThrowingFlushRepository(CancellationException("취소"))
        try {
            SyncEngine.run(repo)
            fail("CancellationException 은 RETRY 로 삼키지 않고 재전파되어야 한다")
        } catch (c: CancellationException) {
            // 기대 경로: 취소 전파. RETRY 로 삼켰다면 위 fail 로 테스트 실패.
        }
        assertEquals("flush 취소로 pull 도달 전 중단", listOf("flush"), repo.calls)
    }
}
