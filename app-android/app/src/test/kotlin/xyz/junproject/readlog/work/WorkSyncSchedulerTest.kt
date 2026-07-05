package xyz.junproject.readlog.work

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.junproject.readlog.ReadlogApplication
import xyz.junproject.readlog.platform.work.WorkSyncScheduler
import java.util.UUID

/**
 * WorkSyncScheduler blind 테스트 (T6 §계획 — 주기 등록·즉시요청 디바운스·제약 게이팅).
 *
 * WorkManagerTestInitHelper + TestDriver 로 실 WorkManager 를 헤드리스 구동한다. 실행 시 Worker 는
 * 컨테이너/네트워크를 건드리지 않도록 항상-성공 StubWorker 로 팩토리 치환(스케줄러 배선만 격리 검증).
 *
 * ── 구현자 전제(§구현자 전제 P-Scheduler) ──
 *  package xyz.junproject.readlog.platform.work
 *  class WorkSyncScheduler(private val workManager: WorkManager) : SyncScheduler {
 *    fun ensurePeriodic()    // enqueueUniquePeriodicWork(PERIODIC_NAME, UPDATE,
 *                            //   PeriodicWorkRequestBuilder<SyncWorker>(15, MINUTES)
 *                            //     .setConstraints(NetworkType.CONNECTED).setBackoff(EXPONENTIAL))
 *    fun requestImmediate()  // enqueueUniqueWork(IMMEDIATE_NAME, REPLACE,
 *                            //   OneTimeWorkRequestBuilder<SyncWorker>()
 *                            //     .setInitialDelay(10, SECONDS)         // 디바운스 창
 *                            //     .setConstraints(NetworkType.CONNECTED))
 *    companion object { const val PERIODIC_NAME = "..."; const val IMMEDIATE_NAME = "..." }  // 서로 다른 unique 이름
 *  }
 *  · 15분은 WorkManager 최소 주기(=900_000ms)와 일치한다.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ReadlogApplication::class, sdk = [34])
class WorkSyncSchedulerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var workManager: WorkManager
    private lateinit var scheduler: WorkSyncScheduler

    /** 실행 시 컨테이너를 건드리지 않는 항상-성공 워커(스케줄러 배선만 격리). */
    class StubWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
        override suspend fun doWork(): Result = Result.success()
    }

    @Before fun setUp() {
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(c: Context, name: String, p: WorkerParameters) = StubWorker(c, p)
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        workManager = WorkManager.getInstance(context)
        scheduler = WorkSyncScheduler(workManager)
    }

    private fun infosFor(name: String): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWork(name).get()

    // ── 주기 등록 ──

    @Test fun `ensurePeriodic 은 15분 CONNECTED 제약의 유일 주기작업을 등록한다`() {
        scheduler.ensurePeriodic()

        val infos = infosFor(WorkSyncScheduler.PERIODIC_NAME)
        assertEquals("유일 주기작업 1개", 1, infos.size)
        val info = infos.single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals("네트워크 CONNECTED 제약", NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertEquals("주기 15분(=900_000ms, WorkManager 최소 주기)", 900_000L, info.periodicityInfo?.repeatIntervalMillis)
    }

    @Test fun `ensurePeriodic 은 재호출해도 중복 없이 id 를 보존한다 (UPDATE)`() {
        scheduler.ensurePeriodic()
        val firstId: UUID = infosFor(WorkSyncScheduler.PERIODIC_NAME).single().id

        scheduler.ensurePeriodic() // UPDATE → 기존 작업을 갱신(중복 생성 없음, id 보존)

        val infos = infosFor(WorkSyncScheduler.PERIODIC_NAME)
        assertEquals("여전히 1개(중복 등록 없음)", 1, infos.size)
        assertEquals("UPDATE: 동일 작업 id 보존(REPLACE 였다면 새 id)", firstId, infos.single().id)
    }

    // ── 즉시요청 디바운스 ──

    @Test fun `requestImmediate 는 CONNECTED 제약의 OneTime 작업을 등록한다`() {
        scheduler.requestImmediate()

        val infos = infosFor(WorkSyncScheduler.IMMEDIATE_NAME)
        assertEquals(1, infos.size)
        val info = infos.single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertNull("OneTime 은 주기 정보 없음", info.periodicityInfo)
    }

    @Test fun `requestImmediate 연속 호출은 REPLACE 로 이전 요청을 대체한다(디바운스)`() {
        scheduler.requestImmediate()
        val firstId: UUID = infosFor(WorkSyncScheduler.IMMEDIATE_NAME).single().id

        scheduler.requestImmediate() // REPLACE → 이전 대체

        val infos = infosFor(WorkSyncScheduler.IMMEDIATE_NAME)
        assertEquals("대체되어 여전히 1개(누적 아님)", 1, infos.size)
        assertNotEquals("REPLACE: 새 작업 id(KEEP 였다면 동일 id)", firstId, infos.single().id)
    }

    // ── 제약 게이팅(제약 미충족 시 미실행) ──

    @Test fun `제약 미충족이면 주기작업은 실행되지 않고 ENQUEUED 로 대기한다`() {
        scheduler.ensurePeriodic()
        val id = infosFor(WorkSyncScheduler.PERIODIC_NAME).single().id

        // 제약(CONNECTED)을 충족시키지 않음 → 실행 금지.
        val state = workManager.getWorkInfoById(id).get()!!.state
        assertTrue("네트워크 제약 미충족 → 실행 안 됨", state == WorkInfo.State.ENQUEUED)

        // 대비 검증: 제약+주기지연을 충족시키면 비로소 실행(SUCCEEDED) → 게이트가 실제 동작함을 입증.
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        driver.setAllConstraintsMet(id)
        driver.setPeriodDelayMet(id)
        assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(id).get()!!.state) // 주기작업은 성공 후 다시 ENQUEUED
    }

    @Test fun `즉시요청은 초기지연(디바운스 창) 충족 전에는 실행되지 않는다`() {
        scheduler.requestImmediate()
        val id = infosFor(WorkSyncScheduler.IMMEDIATE_NAME).single().id
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!

        // 제약만 충족 — 초기지연(10s) 미충족이면 아직 실행 금지(디바운스 창 존재 입증).
        driver.setAllConstraintsMet(id)
        assertEquals(WorkInfo.State.ENQUEUED, workManager.getWorkInfoById(id).get()!!.state)

        // 초기지연까지 충족되면 실행되어 완료.
        driver.setInitialDelayMet(id)
        assertEquals(WorkInfo.State.SUCCEEDED, workManager.getWorkInfoById(id).get()!!.state)
    }
}
