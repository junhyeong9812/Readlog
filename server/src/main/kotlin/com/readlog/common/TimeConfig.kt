package com.readlog.common

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.ZoneId

/**
 * "오늘"(스트릭 끝점) 판정을 서버 기본 시간대에 의존하지 않도록 Asia/Seoul 고정 Clock 을 제공한다.
 * 실시각(system) — 테스트는 상대 날짜 fixture 를 전제(고정 과거 금지, spec §8 ③).
 */
@Configuration
class TimeConfig {
    @Bean
    fun clock(): Clock = Clock.system(ZoneId.of("Asia/Seoul"))
}
