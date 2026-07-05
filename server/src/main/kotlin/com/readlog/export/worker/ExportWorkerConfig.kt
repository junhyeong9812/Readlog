package com.readlog.export.worker

import com.readlog.export.git.GitCli
import com.readlog.export.git.GitWorkspace
import com.readlog.export.render.BookRenderer
import com.readlog.export.render.BookSnapshotDao
import com.readlog.export.render.StagingWriter
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * export 워커 배선.
 *
 * **`readlog.export.git.dir` 존재 시에만 활성**(@ConditionalOnProperty) — 이 프로퍼티가 없는 컨텍스트
 * (reading/sync 테스트)는 워커·git·스케줄러 빈을 아예 만들지 않아 회귀가 없다. git.dir 이 이미 git repo 면
 * clone 을 스킵하고, 아니면 remote 를 clone 한다(운영 초기 기동). [ExportJobDao]·[ExportAdminController] 는
 * DB 만 쓰므로 이 게이트 밖에서(전역 스캔) 항상 사용 가능하다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = ["readlog.export.git.dir"])
class ExportWorkerConfig {

    @Bean
    fun exportGitCli(
        @Value("\${readlog.export.git.user-name:Readlog Export}") userName: String,
        @Value("\${readlog.export.git.user-email:export@readlog.app}") userEmail: String,
        @Value("\${readlog.export.git.timeout-seconds:60}") timeoutSeconds: Long,
    ): GitCli = GitCli(userName, userEmail, Duration.ofSeconds(timeoutSeconds))

    @Bean
    fun exportGitWorkspace(
        cli: GitCli,
        @Value("\${readlog.export.git.dir}") dir: String,
        @Value("\${readlog.export.git.remote:}") remote: String,
    ): GitWorkspace {
        val root = Path.of(dir)
        Files.createDirectories(root)
        // 이미 git repo 면 clone 스킵(테스트는 미리 init 된 work repo 를 준다). 아니면 remote 를 clone.
        if (!Files.isDirectory(root.resolve(".git"))) {
            require(remote.isNotBlank()) {
                "readlog.export.git.dir($dir)이 git repo 가 아니고 remote 도 비어 있어 clone 할 수 없습니다"
            }
            val parent = root.parent ?: root
            val r = cli.run(parent, listOf("clone", remote, root.toString()))
            check(r.exitCode == 0) { "export repo clone 실패(exit ${r.exitCode}): ${r.stderr.trim()}" }
        }
        return GitWorkspace(root, cli)
    }

    @Bean
    fun exportBookRenderer(): BookRenderer = BookRenderer()

    @Bean
    fun exportStagingWriter(): StagingWriter = StagingWriter()

    @Bean
    fun exportWorker(
        jobDao: ExportJobDao,
        snapshotDao: BookSnapshotDao,
        renderer: BookRenderer,
        stagingWriter: StagingWriter,
        workspace: GitWorkspace,
        @Value("\${readlog.export.git.dir}") dir: String,
    ): ExportWorker = ExportWorker(jobDao, snapshotDao, renderer, stagingWriter, workspace, Path.of(dir))

    /** 폴러 빈은 `readlog.export.poller.enabled=true` 일 때만(테스트는 false → 미생성). */
    @Bean
    @ConditionalOnProperty(name = ["readlog.export.poller.enabled"], havingValue = "true")
    fun exportPoller(worker: ExportWorker): ExportPoller = ExportPoller(worker)
}
