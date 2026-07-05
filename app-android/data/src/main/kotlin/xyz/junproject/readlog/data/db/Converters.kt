package xyz.junproject.readlog.data.db

import androidx.room.TypeConverter
import java.time.Instant

/**
 * Instant ↔ epochMicro(Long) 변환 — Room 저장용 (R8).
 *
 * **MICROS 절단 계약**: 서버는 microsecond 정밀도로 clientUpdatedAt 을 왕복한다. 밀리초 저장은
 * 서버가 보낸 sub-ms 자릿수를 버려 LWW(last-writer-wins) 비교에 미세한 시드 창(서버 micro vs 로컬 ms)
 * 을 만든다. 이를 없애려 epochMicro(Long) 로 저장한다 — 마이크로초는 보존하고 **나노초는 절단**
 * (truncatedTo(MICROS) 와 동등). 정수 저장이라 SQL MAX()/비교가 시간순으로 자연스럽다(클록 시드 쿼리).
 *
 * 마이그레이션 불요 근거(definition C-6 전환점 이전):
 *   release APK 미배포 · 실기기에 이 DB 파일이 존재한 적 없음(첫 실데이터 이전). 따라서 저장 인코딩을
 *   ms→micro 로 바꿔도 이전할 기존 데이터가 없다 — 스키마 v1 을 제자리 수정하고 export 만 재생성한다.
 */
object Converters {
    private const val MICROS_PER_SECOND = 1_000_000L
    private const val NANOS_PER_MICRO = 1_000L

    @TypeConverter
    fun instantToLong(value: Instant?): Long? = value?.let {
        // epochSecond*1e6 + (nano→micro, 절단). nano/1000 이 MICROS 절단을 수행한다.
        Math.addExact(Math.multiplyExact(it.epochSecond, MICROS_PER_SECOND), (it.nano / NANOS_PER_MICRO).toLong())
    }

    @TypeConverter
    fun longToInstant(value: Long?): Instant? = value?.let {
        // floorDiv/floorMod 로 음수 epoch 도 정확히 복원(2030 데이터는 양수지만 계약상 안전).
        Instant.ofEpochSecond(Math.floorDiv(it, MICROS_PER_SECOND), Math.floorMod(it, MICROS_PER_SECOND) * NANOS_PER_MICRO)
    }
}
