package com.readlog.export.worker

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.util.concurrent.atomic.AtomicBoolean

/**
 * @Scheduled 폴러 — **한 poll() = 한 runCycle()**(P3R1: 드레인 루프 폐기).
 *
 * 한 주기에 여러 책을 몰아 처리하지 않는다 — 한 책만 처리하고 반환한다. 처리 실패면 다음 fixedDelay 주기가
 * 자연 백오프가 되어 즉시 재시도로 attempts 를 소진시키지 않는다(runCycle 반환 계약은 불변).
 *
 * 기동 스윕(P3R2): initialDelay 대신 **첫 poll() 안에서 recoverStaleRunning 을 1회** 돌린다 — 같은 스레드
 * 직렬 실행이라 recover 가 어떤 클레임보다도 구조적으로 선행한다(ApplicationReady 이벤트 타이밍 의존 제거).
 *
 * 스턱 회수(P3R4): 매 poll() 시작 시 sweepStuckRunning — 전이 tx 실패 등으로 RUNNING 에 갇힌 잡을 회수.
 *
 * 플랫폼 스레드 고정(가상 스레드 미사용 — spring#31749 회피): 가상 스레드 스케줄러를 켜지 않으므로
 * Spring 기본 단일 플랫폼 스레드 스케줄러가 이 메서드를 구동한다. fixedDelay 는 env override 가능(기본 10s).
 *
 * 게이트: 이 빈은 `readlog.export.poller.enabled=true` 일 때만 생성된다([ExportWorkerConfig]) —
 * 테스트 프로파일(enabled=false)에선 빈 미생성이라 스케줄이 돌지 않고, 워커를 직접 호출해 결정론을 얻는다.
 */
class ExportPoller(private val worker: ExportWorker) {
    private val log = LoggerFactory.getLogger(ExportPoller::class.java)
    private val recovered = AtomicBoolean(false)

    @Scheduled(fixedDelayString = "\${readlog.export.poller.fixed-delay-ms:10000}")
    fun poll() {
        try {
            // P3R2: 첫 poll() 기동 스윕(같은 스레드 직렬이라 어떤 클레임보다 선행 보장).
            //   플래그는 성공 후에만 세운다 — 예외 시 다음 poll 이 재시도(1회-성공 보장, 루프2 F2-1).
            //   단일 스케줄 스레드라 get/set 사이 경합 없음. recover 는 멱등 UPDATE.
            if (!recovered.get()) {
                worker.recoverStaleRunning()
                recovered.set(true)
            }
            // P3R4: 전이 tx 실패로 RUNNING 에 스턱된 잡 회수(10분 임계 — 정상 사이클 상한 초과).
            worker.sweepStuckRunning()
            // P3R1: 한 poll = 한 책. 나머지 PENDING 은 다음 fixedDelay 주기가 처리한다.
            worker.runCycle()
        } catch (e: Exception) {
            // 한 사이클의 예외는 잡별 실패 전이가 이미 처리한다. 여기 도달 = 예상 밖 — 다음 주기에 재시도.
            log.error("export 폴러 예상 밖 예외", e)
        }
    }
}
