package com.readlog.export.git

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** git 프로세스 1회 실행 결과. 비정상 exit 도 예외 없이 그대로 담는다(판정은 호출부). */
data class GitResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/**
 * ProcessBuilder 기반 git 실행 래퍼 — 셸 미경유(인자 배열, 인젝션 원천 차단, D-12).
 *
 * 공통 주입:
 *  - `-c core.quotepath=false` : 비ASCII(한글) 경로를 8진 이스케이프하지 않음.
 *  - `-c user.name/-c user.email` : 커밋 identity 를 로컬 config 위에 강제(백도어·오염 config 방지).
 *  - `-c commit.gpgsign=false` : tty 없는 자동 실행에서 gpg 서명 프롬프트로 hang 방지.
 *
 * env 격리(D-7): [ProcessBuilder.environment] 를 clear 후 화이트리스트만 재구성한다 —
 *  상속된 GIT_DIR·GIT_WORK_TREE·GIT_CONFIG_XXX·SSH_ASKPASS·GIT_ASKPASS 등을 원천 제거.
 *  GIT_CONFIG_GLOBAL=/dev/null·GIT_CONFIG_SYSTEM=/dev/null 로 전역·시스템 config 무력화,
 *  GIT_TERMINAL_PROMPT=0 으로 대화형 프롬프트 차단.
 *
 * 프로세스 안전(D-6): stdout/stderr 를 별 스레드로 **동시 drain**(파이프 교착 방지),
 *  캡처는 각 [CAPTURE_CAP_BYTES] 상한(초과분은 계속 읽어 버리되 저장 안 함 → drain 은 유지),
 *  stdin 즉시 close, 타임아웃 시 자손까지 [Process.destroyForcibly].
 *
 * @param defaultTimeout [run] 의 timeout 인자 미지정 시 기본 타임아웃.
 */
class GitCli(
    private val userName: String,
    private val userEmail: String,
    private val defaultTimeout: Duration,
) {

    /**
     * git 명령 1회 실행. 프로세스 종료 코드와 무관하게 [GitResult] 반환(비정상 exit 에 예외 없음).
     * **타임아웃**만 [GitCommandException](재시도 가능)을 던진다.
     *
     * @param workingDir 작업 디렉토리(-C 대신 ProcessBuilder.directory).
     * @param args `git` 뒤에 붙는 인자(공통 -c 주입은 이 앞에 자동 삽입).
     */
    fun run(
        workingDir: Path,
        args: List<String>,
        timeout: Duration = defaultTimeout,
    ): GitResult {
        val command = ArrayList<String>(args.size + 9).apply {
            add("git")
            add("-c"); add("core.quotepath=false")
            add("-c"); add("user.name=$userName")
            add("-c"); add("user.email=$userEmail")
            add("-c"); add("commit.gpgsign=false")
            addAll(args)
        }

        val pb = ProcessBuilder(command).directory(workingDir.toFile())
        pb.environment().apply {
            clear()
            put("PATH", System.getenv("PATH") ?: "/usr/bin:/bin")
            System.getenv("HOME")?.let { put("HOME", it) }
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_CONFIG_SYSTEM", "/dev/null")
            put("GIT_TERMINAL_PROMPT", "0")
        }

        val process = try {
            pb.start()
        } catch (e: IOException) {
            throw GitCommandException("git 실행 실패: ${command.joinToString(" ")}", e)
        }

        // stdin 즉시 close — git 이 표준입력을 기다리며 hang 하지 않도록.
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            // 이미 닫혔거나 파이프 없음 — 무시.
        }

        var out = ""
        var err = ""
        val outThread = thread(isDaemon = true) { out = drain(process.inputStream) }
        val errThread = thread(isDaemon = true) { err = drain(process.errorStream) }

        val finished = try {
            process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // 인터럽트 — 타임아웃과 동일한 정리(프로세스 트리 kill + drain 종료) 후 재던짐(A-2 ④).
            killProcessTree(process)
            finishDrains(process, outThread, errThread)
            Thread.currentThread().interrupt()
            throw e
        }

        if (!finished) {
            killProcessTree(process)
            finishDrains(process, outThread, errThread)
            throw GitCommandException(
                "git 타임아웃(${timeout.toMillis()}ms): ${command.joinToString(" ")}",
            )
        }

        // 정상 종료 경로도 무기한 join 금지(A-2 ③): 훅이 백그라운드 자식에 stdout/stderr 파이프를
        // 물려주면 git 이 죽어도 EOF 가 오지 않아 drain 이 영구 블록될 수 있다.
        finishDrains(process, outThread, errThread)
        return GitResult(process.exitValue(), out, err)
    }

    /**
     * 프로세스 트리 강제 종료(P2R1·P2R2·A-2 ①②).
     *  ① 부모를 죽이기 **전에** 자손 핸들을 확보한다(부모 종료 후엔 [Process.descendants] 가 자손을 못 잡음).
     *  ② 자손 먼저 [Process.destroyForcibly](파이프 write 단을 닫아 drain EOF 유도) → 부모 → 부모 종료 대기 →
     *     생존 자손 재확인·재킬.
     */
    private fun killProcessTree(process: Process) {
        val descendants = process.descendants().toList() // ① 부모 destroy 전에 확보.
        descendants.forEach { runCatching { it.destroyForcibly() } }
        process.destroyForcibly()
        runCatching { process.waitFor(KILL_WAIT_SECONDS, TimeUnit.SECONDS) }
        descendants.forEach { d -> if (d.isAlive) runCatching { d.destroyForcibly() } } // ② 생존 자손 재킬.
    }

    /**
     * drain 스레드 종료(A-2 ③). 먼저 bounded join 으로 자연 EOF 를 기다리고, 그래도 살아있으면
     * (백그라운드 자식이 파이프를 물고 있는 경우) [Process] 의 stdout/stderr 를 close 해 read() 를
     * 강제로 끊고(EOF/IOException) 다시 bounded join 한다 — 무기한 대기 없음.
     */
    private fun finishDrains(process: Process, outThread: Thread, errThread: Thread) {
        outThread.join(DRAIN_JOIN_MILLIS)
        errThread.join(DRAIN_JOIN_MILLIS)
        if (outThread.isAlive || errThread.isAlive) {
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            outThread.join(DRAIN_JOIN_MILLIS)
            errThread.join(DRAIN_JOIN_MILLIS)
        }
    }

    /**
     * 스트림을 EOF 까지 읽어 교착을 막되, 저장은 [CAPTURE_CAP_BYTES] 까지만 한다.
     * 상한 초과분은 계속 읽어 버려 프로세스가 파이프 가득참에서 블록되지 않게 한다.
     */
    private fun drain(input: InputStream): String {
        val captured = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var stored = 0
        try {
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (stored < CAPTURE_CAP_BYTES) {
                    val take = minOf(n, CAPTURE_CAP_BYTES - stored)
                    captured.write(chunk, 0, take)
                    stored += take
                }
                // 상한 초과분은 읽되 버린다(drain 유지).
            }
        } catch (_: IOException) {
            // 프로세스 강제 종료 등으로 스트림이 끊길 수 있음 — 여기까지 캡처분 반환.
        }
        return captured.toString(Charsets.UTF_8.name())
    }

    private companion object {
        /** stdout/stderr 캡처 상한(64KB) — 로그 폭주·OOM 방지, drain 자체는 상한 무관 지속. */
        const val CAPTURE_CAP_BYTES = 64 * 1024

        /** 프로세스 트리 kill 후 부모 종료를 기다리는 상한(초). */
        const val KILL_WAIT_SECONDS = 5L

        /** drain 스레드 bounded join 상한(ms) — 각 단계마다 이만큼만 대기(무기한 금지). */
        const val DRAIN_JOIN_MILLIS = 500L
    }
}
