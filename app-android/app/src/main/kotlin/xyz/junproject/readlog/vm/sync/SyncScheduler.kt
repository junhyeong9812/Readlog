package xyz.junproject.readlog.vm.sync

/**
 * 자동 동기화 스케줄 포트 (T6 — Android/WorkManager 비종속).
 *
 * VM(예: [xyz.junproject.readlog.vm.ChapterVm])은 이 포트만 알고, 실 구현
 * ([xyz.junproject.readlog.platform.work.WorkSyncScheduler])이 WorkManager 를 배선한다.
 *  · [ensurePeriodic] — 주기(15분·네트워크 제약) 동기화를 유일 등록(앱 기동 시 1회).
 *  · [requestImmediate] — 쓰기 직후 즉시 동기화를 디바운스 예약(연속 호출은 마지막만 유효).
 */
interface SyncScheduler {
    fun ensurePeriodic()
    fun requestImmediate()
}

/** 아무 것도 하지 않는 기본 구현 — 테스트·미배선 화면의 안전값(널 대신). */
object NoopSyncScheduler : SyncScheduler {
    override fun ensurePeriodic() {}
    override fun requestImmediate() {}
}
