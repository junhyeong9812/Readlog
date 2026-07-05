package xyz.junproject.readlog.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.junproject.readlog.ReadlogApplication
import xyz.junproject.readlog.data.repo.FlushOutcome
import xyz.junproject.readlog.data.repo.PullOutcome
import xyz.junproject.readlog.domain.CursorRegressionException
import xyz.junproject.readlog.platform.work.SyncWorker
import xyz.junproject.readlog.vm.ReadlogRepository
import xyz.junproject.readlog.vm.support.FakeReadlogRepository

/**
 * SyncWorker Result 번역 blind 테스트 (T6 §1 — SyncResult→ListenableWorker.Result 어댑터).
 *
 * 로직 자체는 SyncEngineTest 가 순수 검증하고, 여기서는 Worker 가 SyncEngine 을 호출해 그 결과를
 * WorkManager 의 Result(success/retry/failure) 로 올바르게 번역하는 절단면만 TestListenableWorkerBuilder
 * 로 확인한다(가짜 repo 를 WorkerFactory 로 주입 — 실 컨테이너/네트워크 비종속).
 *
 * ── 구현자 전제(§구현자 전제 P-Worker) ──
 *  package xyz.junproject.readlog.platform.work
 *  class SyncWorker(
 *    appContext: Context,
 *    params: WorkerParameters,
 *    private val repoProvider: (Context) -> ReadlogRepository =
 *      { (it.applicationContext as ReadlogApplication).container.repository },  // 기본은 앱 컨테이너
 *  ) : CoroutineWorker(appContext, params)
 *    override suspend fun doWork(): Result =
 *      when (SyncEngine.run(repoProvider(applicationContext))) {
 *        SUCCESS -> Result.success(); RETRY -> Result.retry(); FAILURE -> Result.failure() }
 *
 *  · 3-인자 생성자(repoProvider 주입)로 테스트가 가짜 repo 를 넣는다. 기본 인자는 앱 컨테이너 배선.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ReadlogApplication::class, sdk = [34])
class SyncWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** 지정 repo 를 주입한 SyncWorker 를 TestListenableWorkerBuilder 로 만든다. */
    private fun buildWorker(repo: ReadlogRepository): SyncWorker =
        TestListenableWorkerBuilder<SyncWorker>(context)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = SyncWorker(appContext, workerParameters) { repo }
            })
            .build()

    @Test fun `flush pull 둘 다 성공이면 Result success`() {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.Success(applied = 1, retained = 0)
            pullResult = PullOutcome.Success(newCursor = 5, applied = 2, skipped = 0)
        }
        val result = runBlocking { buildWorker(repo).doWork() }
        assertEquals(ListenableWorker.Result.success(), result)
    }

    @Test fun `전송성 오류(ServerUnreachable)는 Result retry`() {
        val repo = FakeReadlogRepository().apply { flushResult = FlushOutcome.ServerUnreachable }
        val result = runBlocking { buildWorker(repo).doWork() }
        assertEquals(ListenableWorker.Result.retry(), result)
    }

    @Test fun `HTTP 5xx 는 Result retry`() {
        val repo = FakeReadlogRepository().apply { flushResult = FlushOutcome.HttpError(503) }
        val result = runBlocking { buildWorker(repo).doWork() }
        assertEquals(ListenableWorker.Result.retry(), result)
    }

    @Test fun `비재시도 실패(DomainFailure)는 Result failure`() {
        val repo = FakeReadlogRepository().apply {
            flushResult = FlushOutcome.DomainFailure(CursorRegressionException(10, 5))
        }
        val result = runBlocking { buildWorker(repo).doWork() }
        assertEquals(ListenableWorker.Result.failure(), result)
    }

    @Test fun `HTTP 4xx 는 Result failure`() {
        val repo = FakeReadlogRepository().apply { flushResult = FlushOutcome.HttpError(401) }
        val result = runBlocking { buildWorker(repo).doWork() }
        assertEquals(ListenableWorker.Result.failure(), result)
    }
}

/** SyncWorker 생성자 형태를 문서화하는 미사용 참조(컴파일 계약) — 실제 구현이 이 시그니처를 만족해야 한다. */
@Suppress("unused")
private fun signatureContract(c: Context, p: WorkerParameters, r: ReadlogRepository): CoroutineWorker =
    SyncWorker(c, p) { r }
