package xyz.junproject.readlog.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * Readlog 로컬 1차 저장소 (@Database v1 — schema export VCS 보관).
 *
 * BundledSQLiteDriver 로 JVM(테스트)·Android(런타임) 공통 구동한다(리서치 headless 전략).
 * 마이그레이션 정책(C-6·C-18): destructive fallback 은 debug flavor 만 — release 는 v1부터 migration 필수.
 */
@Database(
    entities = [
        BookEntity::class,
        ChapterEntity::class,
        FragmentEntity::class,
        EntryEntity::class,
        OutboxEntity::class,
        SyncCursorEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class ReadlogDb : RoomDatabase() {
    abstract fun syncDao(): SyncDao
}
