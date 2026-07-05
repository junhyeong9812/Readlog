package xyz.junproject.readlog.data.support

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import xyz.junproject.readlog.data.db.ReadlogDb
import java.io.File
import java.nio.file.Files

/**
 * Room JVM 테스트 하네스 — Robolectric·에뮬레이터 없이 순수 JVM 에서 Room 을 구동한다
 * (definition 리서치 §2: :domain 순수 JVM + Room JVM 타깃 BundledSQLiteDriver, Robolectric 회피).
 *
 * · [inMemory]  : 격리된 in-memory DB(대부분의 원자성/직렬화/리포지토리 테스트).
 * · [fileBacked]: 물리 파일 DB — 재시작(close→reopen) 시나리오 전용. 같은 경로로 재오픈하면
 *                 outbox·커서가 보존됨을 검증한다.
 *
 * ── 구현자 전제(빌드 전 확인) ──
 *  1) `xyz.junproject.readlog.data.db.ReadlogDb : RoomDatabase` (@Database v1) 존재.
 *  2) Room 2.8 KMP 빌더 오버로드(Context 불요): `Room.databaseBuilder<T>(name)`,
 *     `Room.inMemoryDatabaseBuilder<T>()` 사용. androidx.sqlite:sqlite-bundled 의존성 필요.
 *  3) setQueryCoroutineContext(Dispatchers.IO) 로 suspend DAO 를 JVM 에서 구동.
 */
object RoomTestSupport {

    /**
     * [컴파일 정합 수정 — 의미 불변, 워커 보고]
     * 전제(2)는 "Context 불요" no-arg Room KMP 빌더(`Room.inMemoryDatabaseBuilder<T>()`)를 가정하나,
     * 실측 결과 **Room 2.8.4 의 Android 아티팩트(room-runtime-android)에는 Context 없는 빌더 오버로드가 없다**
     * (no-Context KMP 빌더는 non-Android 타깃 전용 actual). 4개 빌더 전부 Context 를 요구한다.
     * → 빌더의 Context 는 `SQLiteDriver` 를 세팅하면 연결에 쓰이지 않고 `JournalMode.resolve`(getSystemService)만
     *   건드리며 null 서비스에 내성이 있다. 헤드리스 유지 위해 아래 stub Context 를 주입한다.
     *   DB 구동 의미(BundledSQLiteDriver·in-memory·파일 영속)는 그대로다. (전량 보고 대상)
     */
    private val context: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
        override fun getDatabasePath(name: String): File = File(name)
    }

    fun inMemory(): ReadlogDb =
        Room.inMemoryDatabaseBuilder<ReadlogDb>(context)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    /** 물리 파일 DB. 같은 [path] 로 다시 열면(재시작) 데이터가 보존된다. */
    fun fileBacked(path: String): ReadlogDb =
        Room.databaseBuilder<ReadlogDb>(context, name = path)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    /** 테스트마다 유니크한 임시 DB 파일 경로(자동 삭제는 호출자 tempdir 정리에 위임). */
    fun tempDbPath(): String {
        val dir: File = Files.createTempDirectory("readlog-room-test").toFile()
        return File(dir, "readlog.db").absolutePath
    }
}
