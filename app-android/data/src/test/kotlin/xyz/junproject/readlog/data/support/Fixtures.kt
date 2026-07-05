package xyz.junproject.readlog.data.support

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 공유 계약 fixture 로더 (definition §6 C-4 단일 출처).
 *
 * fixture 는 서버 테스트 리소스 `server/src/test/resources/sync-fixtures/` 가 정본이다.
 * :data 테스트가 **같은 파일**을 소비하도록, Gradle 에서 그 디렉토리를 :data 의 test resources 로
 * 링크한다(구현자 전제 D1). 링크되면 classpath 루트의 `sync-fixtures/…` 로 읽힌다.
 *
 * ── 구현자 전제(빌드 전 확인) ──
 *  D1) :data build.gradle.kts 의 android.sourceSets["test"].resources.srcDir(
 *        "$rootDir/../server/src/test/resources"  // 실제 상대경로는 리포 레이아웃에 맞춰 조정
 *      ) 로 server fixture 디렉토리를 test resource 로 추가. (또는 심볼릭/복사 태스크)
 *      → classpath 에서 `/sync-fixtures/<name>` 로 접근 가능해야 한다.
 */
object Fixtures {

    private fun read(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/sync-fixtures/$name")) {
            "fixture not found on classpath: /sync-fixtures/$name — server fixture 디렉토리가 :data test resource 로 링크됐는지 확인(D1)"
        }.bufferedReader().use { it.readText() }

    fun text(name: String): String = read(name)

    /** 순서·공백 무관 의미 비교를 위해 JsonElement 트리로 파싱. */
    fun element(name: String): JsonElement = Json.parseToJsonElement(read(name))

    const val BATCH_REQUEST = "batch-request.json"
    const val BATCH_RESPONSE = "batch-response.json"
    const val BATCH_RESPONSE_UNKNOWN = "batch-response-unknown-enum.json"
    const val PULL_RESPONSE = "pull-response.json"
}
