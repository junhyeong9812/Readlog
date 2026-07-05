package com.readlog.export.worker

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** 클레임한 묶음(한 책의 PENDING 전부, job id asc). */
data class ClaimedBatch(
    val bookId: Long,
    val exportDir: String?,       // 이전 export 폴더 힌트(삭제 대상, 없으면 null)
    val jobs: List<ClaimedJob>,
)

data class ClaimedJob(val id: Long, val message: String)

/** admin 목록 응답 원소 — camelCase JSON({id, bookId, status, attempts}). */
data class ExportJobView(
    val id: Long,
    val bookId: Long,
    val status: String,
    val attempts: Int,
)

/**
 * export_job 클레임·전이·재시도 DAO (JdbcTemplate — 조회/UPDATE 전용).
 *
 * 트랜잭션 경계는 **워커의 짧은 tx 설계**(spec §2 설계메모)를 따른다 — 클레임과 전이는 각기 자기 짧은 tx,
 * 그 사이 렌더·git 은 tx 밖. @Transactional(프록시) 대신 [TransactionTemplate] 으로 경계를 명시 소유한다.
 *
 * 클레임(D-1): 한 tx 에서 seed(SKIP LOCKED)→같은 책 전체(SKIP LOCKED)→RUNNING. 단일 폴러 불변식 위 추가 방어.
 * 전이(D-10): CAS — `WHERE ... AND status='RUNNING'`. 처리 중 외부가 FAILED 로 뒤집은 잡은 덮어쓰지 않는다.
 */
@Repository
class ExportJobDao(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(txManager)
    private val log = LoggerFactory.getLogger(ExportJobDao::class.java)

    /**
     * 한 tx: seed(가장 오래된 PENDING 책, SKIP LOCKED)→같은 책 PENDING 전부(SKIP LOCKED)→RUNNING.
     * @return 클레임한 묶음, PENDING 이 없으면 null.
     */
    fun claimNextBook(): ClaimedBatch? = tx.execute {
        val bookId = jdbc.query(
            "SELECT book_id FROM export_job WHERE status = 'PENDING' " +
                "ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED",
            { rs, _ -> rs.getLong("book_id") },
        ).firstOrNull() ?: return@execute null

        val jobs = jdbc.query(
            "SELECT id, commit_message FROM export_job " +
                "WHERE status = 'PENDING' AND book_id = ? ORDER BY id FOR UPDATE SKIP LOCKED",
            { rs, _ -> ClaimedJob(rs.getLong("id"), rs.getString("commit_message")) },
            bookId,
        )
        if (jobs.isEmpty()) return@execute null   // seed 가 다른 워커에 잡히면 발생 가능 — 안전 종료.

        val ids = jobs.map { it.id }
        val placeholders = ids.joinToString(",") { "?" }
        jdbc.update("UPDATE export_job SET status = 'RUNNING' WHERE id IN ($placeholders)", *ids.toTypedArray())

        val exportDir = jdbc.query(
            "SELECT export_dir FROM book WHERE id = ?",
            { rs, _ -> rs.getString("export_dir") },
            bookId,
        ).firstOrNull()

        ClaimedBatch(bookId, exportDir, jobs)
    }

    /**
     * 성공 전이: RUNNING → DONE + book.export_dir 갱신(같은 짧은 tx).
     * `AND status='RUNNING'` 이 늦은 덮어쓰기 차단의 소관(WHERE절 CAS). rowcount 는 **관측용** — 기대≠실제면
     * 외부 개입(예: 처리 중 FAILED 뒤집힘) 신호로 warn 만 남긴다(P3R7). 롤백·중단하지 않는다: completeBatch
     * 시점엔 push 가 이미 확정된 외부 효과라 DB 롤백은 오히려 불일치를 만든다.
     */
    fun completeBatch(jobIds: List<Long>, bookId: Long, exportDir: String) {
        tx.executeWithoutResult {
            val placeholders = jobIds.joinToString(",") { "?" }
            val updated = jdbc.update(
                "UPDATE export_job SET status = 'DONE' WHERE id IN ($placeholders) AND status = 'RUNNING'",
                *jobIds.toTypedArray(),
            )
            if (updated != jobIds.size) {
                log.warn("completeBatch CAS 관측: 기대 {} != 실제 {}(외부 개입 가능) jobIds={}", jobIds.size, updated, jobIds)
            }
            jdbc.update("UPDATE book SET export_dir = ? WHERE id = ?", exportDir, bookId)
        }
    }

    /**
     * 실패 전이: attempts++ 후 attempts>=5 이면 FAILED, 아니면 PENDING 복귀 + last_error.
     * `AND status='RUNNING'` 이 늦은 워커의 외부 개입 상태 덮어쓰기를 차단하는 소관(WHERE절 CAS, D-10).
     * rowcount 는 관측용 — 기대≠실제면 warn 만(P3R7, 롤백·중단 없음).
     */
    fun failBatch(jobIds: List<Long>, lastError: String) {
        tx.executeWithoutResult {
            val placeholders = jobIds.joinToString(",") { "?" }
            val args = (listOf<Any?>(lastError) + jobIds).toTypedArray()
            val updated = jdbc.update(
                "UPDATE export_job SET attempts = attempts + 1, " +
                    "status = CASE WHEN attempts + 1 >= 5 THEN 'FAILED' ELSE 'PENDING' END, " +
                    "last_error = ? WHERE id IN ($placeholders) AND status = 'RUNNING'",
                *args,
            )
            if (updated != jobIds.size) {
                log.warn("failBatch CAS 관측: 기대 {} != 실제 {}(외부 개입 가능) jobIds={}", jobIds.size, updated, jobIds)
            }
        }
    }

    /** 기동 스윕(D-7): RUNNING 잔재(=crash) 전부 PENDING. 단일 인스턴스라 기동 시 RUNNING 은 잔재뿐. */
    fun recoverStaleRunning() {
        jdbc.update("UPDATE export_job SET status = 'PENDING' WHERE status = 'RUNNING'")
    }

    /**
     * 스턱 회수(P3R4): 10분 넘게 RUNNING 에 갇힌 잡을 PENDING 재큐. 전이 tx 실패로 클레임만 RUNNING 인 채 남은
     * 잡을 폴러가 주기적으로 회수한다. 정상 사이클 상한(git 타임아웃 합) < 10분이라 임계 초과 = 스턱뿐. @return 회수 행수.
     */
    fun recoverStuckRunning(): Int =
        jdbc.update(
            "UPDATE export_job SET status = 'PENDING' " +
                "WHERE status = 'RUNNING' AND updated_at < now() - interval '10 minutes'",
        )

    /** retry: FAILED 만 PENDING·attempts=0 으로(조건부 UPDATE — 멱등 아님, D-8/D-9). @return 갱신 행수. */
    fun retryFailed(id: Long): Int =
        jdbc.update("UPDATE export_job SET status = 'PENDING', attempts = 0 WHERE id = ? AND status = 'FAILED'", id)

    fun exists(id: Long): Boolean =
        jdbc.queryForObject("SELECT count(*) FROM export_job WHERE id = ?", Int::class.java, id)!! > 0

    fun listByStatus(status: String): List<ExportJobView> = jdbc.query(
        "SELECT id, book_id, status, attempts FROM export_job WHERE status = ? ORDER BY id",
        { rs, _ ->
            ExportJobView(
                id = rs.getLong("id"),
                bookId = rs.getLong("book_id"),
                status = rs.getString("status"),
                attempts = rs.getInt("attempts"),
            )
        },
        status,
    )
}
