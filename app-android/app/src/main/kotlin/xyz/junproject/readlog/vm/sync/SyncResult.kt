package xyz.junproject.readlog.vm.sync

/**
 * 동기화 1왕복(flush→pull)의 정규화 결과 (T6 — Android/WorkManager 비종속 절단면).
 *
 * WorkManager 의 ListenableWorker.Result 로 번역되기 전의 순수 판정값이다:
 *  · SUCCESS = 완료(또는 재시도 무의미) · RETRY = 전송성 오류(백오프 재시도) · FAILURE = 비재시도 실패(중단).
 * 번역은 [xyz.junproject.readlog.platform.work.SyncWorker] 가 담당(로직은 [SyncEngine] 에 격리).
 */
enum class SyncResult { SUCCESS, RETRY, FAILURE }
