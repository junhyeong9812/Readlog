package com.readlog.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

/**
 * D-6: 컨테이너를 `@Bean @ServiceConnection`으로 등록해 Spring이 생명주기를 관리한다.
 * (정적 @Container 상속 방식은 컨텍스트 캐시가 살아있는데 컨테이너가 정지되는 불일치가 있음)
 * @Import 로만 적용해 전역 컴포넌트 스캔에 새지 않게 한다.
 */
@TestConfiguration(proxyBeanMethods = false)
class PostgresContainerConfig {
    @Bean
    @ServiceConnection
    fun postgresContainer(): PostgreSQLContainer<*> =
        PostgreSQLContainer(DockerImageName.parse("postgres:16"))
}

/**
 * 스키마 제약/트리거 blind 테스트 공용 베이스.
 *
 * - 스키마 정본은 Flyway V1 SQL 이다 — 엔티티 클래스에 의존하지 않고 **순수 SQL**로만 검증한다.
 * - @SpringBootTest 컨텍스트 기동 자체가 "Flyway V1 적용 + ddl-auto validate 통과"의 검증이다.
 * - 모든 하위 테스트가 같은 컨텍스트/컨테이너를 공유한다(@Import 로 config 주입 → 캐시 재사용).
 * - 각 테스트는 자기 데이터만 만들고(client_uuid = UUID.randomUUID()) 서로 간섭하지 않는다.
 */
@SpringBootTest
@Import(PostgresContainerConfig::class)
abstract class PostgresTestBase {

    @org.springframework.beans.factory.annotation.Autowired
    protected lateinit var jdbc: JdbcTemplate

    @org.springframework.beans.factory.annotation.Autowired
    protected lateinit var txManager: PlatformTransactionManager

    /** DEFERRABLE 케이스용 — @Transactional 롤백이 아니라 실제 commit 경계를 만든다(D-7). */
    protected val tx: TransactionTemplate by lazy { TransactionTemplate(txManager) }

    // ── 해피 INSERT 헬퍼 (RETURNING id — IDENTITY PK, sync_seq/시각은 트리거·DEFAULT 소유) ──

    protected fun insertBook(
        uuid: UUID = UUID.randomUUID(),
        title: String = "book-$uuid",
        author: String? = null,
        exportDir: String? = null,
    ): Long = jdbc.queryForObject(
        "INSERT INTO book(client_uuid, title, author, export_dir, client_updated_at) " +
            "VALUES (?, ?, ?, ?, now()) RETURNING id",
        Long::class.java, uuid, title, author, exportDir,
    )!!

    protected fun insertChapter(
        bookId: Long,
        parentId: Long? = null,
        position: Int = 1,
        uuid: UUID = UUID.randomUUID(),
        title: String = "chapter",
    ): Long = jdbc.queryForObject(
        "INSERT INTO chapter(client_uuid, book_id, parent_id, position, title, client_updated_at) " +
            "VALUES (?, ?, ?, ?, ?, now()) RETURNING id",
        Long::class.java, uuid, bookId, parentId, position, title,
    )!!

    protected fun insertFragment(
        chapterId: Long,
        kind: String = "THOUGHT",
        memo: String = "memo",
        uuid: UUID = UUID.randomUUID(),
    ): Long = jdbc.queryForObject(
        "INSERT INTO fragment(client_uuid, chapter_id, kind, memo, client_updated_at) " +
            "VALUES (?, ?, ?, ?, now()) RETURNING id",
        Long::class.java, uuid, chapterId, kind, memo,
    )!!

    protected fun insertEntry(
        chapterId: Long,
        oneLine: String? = null,
        uuid: UUID = UUID.randomUUID(),
    ): Long = jdbc.queryForObject(
        "INSERT INTO entry(client_uuid, chapter_id, one_line, completed_at, client_updated_at) " +
            "VALUES (?, ?, ?, ?, now()) RETURNING id",
        // V2 정합화: 완성(one_line 존재)이면 completed_at 을 함께 채운다(chk_entry_completed) — 미완성은 NULL 유지.
        Long::class.java, uuid, chapterId, oneLine,
        if (oneLine != null) java.time.OffsetDateTime.now() else null,
    )!!

    // ── 조회 헬퍼 ──

    protected fun syncSeq(table: String, id: Long): Long =
        jdbc.queryForObject("SELECT sync_seq FROM $table WHERE id = ?", Long::class.java, id)!!

    protected fun count(table: String, whereSql: String, vararg args: Any?): Int =
        jdbc.queryForObject("SELECT count(*) FROM $table WHERE $whereSql", Int::class.java, *args)!!
}
