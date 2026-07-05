package com.readlog.export.worker

import com.readlog.export.git.GitWorkspace
import com.readlog.export.render.BookRenderer
import com.readlog.export.render.BookSnapshotDao
import com.readlog.export.render.Slug
import com.readlog.export.render.StagingWriter
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/**
 * export 잡 처리 1사이클(책 단위) — spec §2 ExportWorker 행.
 *
 * 사이클 = **전역에서 가장 오래된 PENDING 책** 하나의 묶음. 클레임(짧은 tx)→렌더/git(tx 밖)→전이(짧은 tx).
 * job 상태와 git 의 원자성은 불가(외부 효과)이므로 **성공 확정 단일 지점 = isSyncedWithRemote()==true**(D-6)
 * 이후에만 DONE 으로 전이한다 — "DONE 인데 미push" 는 불가, 역방향(push 됐는데 RUNNING 잔존)은 멱등으로 흡수.
 *
 * 비-@Transactional: 각 DB 경계는 [ExportJobDao] 의 짧은 tx·[BookSnapshotDao] 의 독립 REPEATABLE_READ tx 가
 * 소유한다. 렌더·git 구간은 DB 커넥션을 점유하지 않는다.
 */
class ExportWorker(
    private val jobDao: ExportJobDao,
    private val snapshotDao: BookSnapshotDao,
    private val renderer: BookRenderer,
    private val stagingWriter: StagingWriter,
    private val workspace: GitWorkspace,
    private val repoRoot: Path,
) {
    private val log = LoggerFactory.getLogger(ExportWorker::class.java)

    /**
     * 기동 스윕(D-7): crash 로 남은 RUNNING 전부 PENDING. 단일 인스턴스 전제 — 기동 시 RUNNING = 잔재뿐.
     * P3R2: ApplicationReady 이벤트 대신 폴러의 첫 poll() 이 1회 호출한다(클레임보다 구조적 선행). 테스트가
     * 직접 호출하는 계약은 그대로 유지(public).
     */
    fun recoverStaleRunning() {
        jobDao.recoverStaleRunning()
    }

    /**
     * 스턱 회수(P3R4): 전이 tx 실패 등으로 10분 넘게 RUNNING 에 갇힌 잡을 PENDING 재큐. 폴러가 매 poll() 시작 시
     * 호출한다. 정상 사이클 상한(normalize·push 등 git 타임아웃 합) < 10분이라 10분 초과 RUNNING = 스턱뿐.
     */
    fun sweepStuckRunning() {
        jobDao.recoverStuckRunning()
    }

    /**
     * 한 사이클 처리. @return 한 책을 처리했으면 true, PENDING 이 없으면 false.
     * 처리 성공/실패 여부와 무관하게 "책을 클레임해 다뤘으면" true(폴러 드레인 루프 종료 조건).
     */
    fun runCycle(): Boolean {
        val batch = jobDao.claimNextBook() ?: return false
        val jobIds = batch.jobs.map { it.id }
        try {
            // ① normalize(사이클 첫 단계 — 이전 실패 잔재 소거, D-2): reset --hard HEAD(ahead 커밋 보존) + clean -fd.
            workspace.normalize()
            // ② snapshot(단일 REPEATABLE_READ tx, 독립 커넥션).
            val snapshot = snapshotDao.load(batch.bookId)
            // ③ 렌더(순수 함수).
            val tree = renderer.render(snapshot)
            // ④ old export_dir 폴더 삭제(멱등 힌트) → repo 에 직접 기록(별도 staging/원자 교체 폐기).
            deleteOldFolder(batch.exportDir, batch.bookId)
            stagingWriter.write(tree, repoRoot)
            // P3R6: newDir 을 스냅샷에서 직접 계산(렌더러의 폴더 규칙과 동일) — tree 엔트리 순서 의존 제거.
            val newDir = "${Slug.slugify(snapshot.title)}-b${snapshot.id}"   // "{slug}-b{id}"
            // ⑤ addAllCommit(병합 메시지). diff 0 이면 no-op(false) — 성공 확정은 ⑦ 이 소유.
            workspace.addAllCommit(mergedMessage(batch.jobs))
            // ⑥ pushIfAhead(이미 동기면 no-op, divergence 는 예외).
            workspace.pushIfAhead()
            // ⑦ 성공 확정 단일 지점(D-6): 원격 == 로컬. 미도달이면 예외 → 재시도.
            check(workspace.isSyncedWithRemote()) { "원격과 일치하지 않아 성공 확정 불가(재시도)" }
            // ⑧ 전이 tx: DONE + book.export_dir 갱신(CAS).
            jobDao.completeBatch(jobIds, batch.bookId, newDir)
        } catch (e: Exception) {
            log.warn("export 사이클 실패(book=${batch.bookId}): {}", e.javaClass.simpleName)
            jobDao.failBatch(jobIds, summarizeError(e))
        }
        return true
    }

    /**
     * 병합 메시지: subject = 최신(job id 최대) 메시지의 **첫 줄만**(P3R5 — 다줄 메시지가 subject 영역으로 새지
     * 않게), 본문 = 전 메시지 개행 연결(id asc, 중복 제거 없음 — 원문은 본문에 온전히 보존).
     */
    private fun mergedMessage(jobs: List<ClaimedJob>): String {
        val subject = jobs.maxByOrNull { it.id }!!.message.lineSequence().firstOrNull().orEmpty()
        val body = jobs.sortedBy { it.id }.joinToString("\n") { it.message }
        return "$subject\n\n$body"
    }

    /**
     * last_error = 예외 클래스 + 메시지 첫 줄(truncate). 개인 글(one_line)은 예외 메시지에 실리지 않는다 —
     * 실패는 git push/원격 계층에서 발생하므로 커밋 본문(개인 글)이 last_error 로 새지 않는다.
     */
    private fun summarizeError(e: Throwable): String {
        val firstLine = e.message?.lineSequence()?.firstOrNull()?.take(500).orEmpty()
        return "${e.javaClass.simpleName}: $firstLine".trim()
    }

    /**
     * 이전 export 폴더 삭제(멱등 힌트). null·빈 값·부재·경로 이탈이면 조용히 스킵 —
     * export_dir 는 '삭제 힌트'일 뿐 부재·불일치여도 전체 재생성이 정합(멱등).
     *
     * P3R3: 삭제 전 폴더명이 이 책 소속("-b{bookId}")인지 검증한다 — 힌트가 오염돼 남의 책 폴더를 가리키면
     * 삭제를 스킵(warn)해 오염이 다른 책 폴더를 지우지 못하게 막는다.
     */
    private fun deleteOldFolder(oldDir: String?, bookId: Long) {
        if (oldDir.isNullOrBlank()) return
        val base = repoRoot.normalize()
        val target = base.resolve(oldDir).normalize()
        if (target == base || !target.startsWith(base)) return   // 루트·이탈 보호.
        if (target.fileName?.toString()?.endsWith("-b$bookId") != true) {
            log.warn("export_dir 힌트가 book={} 소속이 아니라 삭제 스킵: {}", bookId, oldDir)
            return
        }
        if (!Files.isDirectory(target)) return
        Files.walk(target).use { s ->
            s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
