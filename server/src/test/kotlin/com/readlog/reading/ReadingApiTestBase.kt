package com.readlog.reading

import com.readlog.support.PostgresTestBase
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * 조회 API blind 테스트 공용 베이스 (phase-02).
 *
 * - PostgresTestBase(phase-01)를 상속해 Testcontainers PG16 + Flyway V1 컨텍스트/컨테이너를 재사용한다.
 * - @AutoConfigureMockMvc: 실제 컨트롤러를 MockMvc(mock dispatch)로 호출하고 응답 JSON을 검증한다.
 * - @Transactional: 각 테스트가 만든 fixture는 테스트 종료 시 롤백된다.
 *     · 서로 다른 테스트가 커밋한 데이터를 보지 않도록 격리한다(트리·롤업·목록은 book id로 필터하지만,
 *       /stats 는 전역 집계라 격리가 필수 — StatsApiTest 는 추가로 `DELETE FROM entry`(같은 tx, 롤백)로
 *       깨끗한 baseline 을 만든 뒤 자기 데이터만으로 결정적 assert 한다).
 *     · 전제: 컨트롤러/서비스 조회가 테스트 트랜잭션에 참여(REQUIRES_NEW 아님)해 uncommitted fixture 를 본다.
 * - 각 테스트는 자기 데이터만 만든다(client_uuid = UUID.randomUUID()).
 */
@AutoConfigureMockMvc
@Transactional
abstract class ReadingApiTestBase : PostgresTestBase() {

    @Autowired
    protected lateinit var mockMvc: MockMvc

    protected val kst: ZoneId = ZoneId.of("Asia/Seoul")

    /** "오늘"(Asia/Seoul) — 서버 streak 판정 기준시각과 같은 존/실시각을 전제로 상대 날짜 fixture 를 만든다. */
    protected val today: LocalDate get() = LocalDate.now(kst)

    /** 주어진 Asia/Seoul 벽시계 시각을 그 순간의 offset(+09:00)으로 만든 값 → timestamptz(순간) 저장용. */
    protected fun kstAt(date: LocalDate, hour: Int = 12, minute: Int = 0): OffsetDateTime =
        date.atTime(hour, minute).atZone(kst).toOffsetDateTime()

    /**
     * completed_at 을 명시 지정하는 entry INSERT (base insertEntry 는 completed_at 미설정).
     * one_line 이 null 이면 미완성/완성취소 상태(완성 판정 I3: one_line IS NOT NULL).
     * sync_seq·created/updated 는 트리거·DEFAULT 소유.
     */
    protected fun insertEntryWith(
        chapterId: Long,
        oneLine: String?,
        completedAt: OffsetDateTime,
        uuid: UUID = UUID.randomUUID(),
    ): Long = jdbc.queryForObject(
        "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
            "VALUES (?, ?, ?, ?, now()) RETURNING id",
        Long::class.java, uuid, chapterId, oneLine, completedAt,
    )!!

    /** fragment soft-delete (deleted_at 설정) — fragmentCount/fragments 목록에서 제외되어야 한다. */
    protected fun softDeleteFragment(id: Long) {
        jdbc.update("UPDATE fragment SET deleted_at = now() WHERE id = ?", id)
    }
}
