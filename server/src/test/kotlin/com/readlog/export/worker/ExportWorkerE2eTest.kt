package com.readlog.export.worker

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * ★blind★ 통합 acceptance E2E (master-plan §3 / definition §4 E2E 행).
 *
 * 흐름: sync batch 로 책·목차·완성 → 워커 사이클(들) → **bare remote 를 독립 clone** 해
 *   폴더 구조(00-목차 + NN 완성 파일)·완성 파일 내용(한 문장 압축 인용·완성일 KST 헤더)·
 *   커밋 메시지(= 완성 one_line 승격) 검증.
 *
 * 계약 경계: 쓰기는 POST /api/v1/sync/batch(내부 서비스 직접 호출 금지), export_job 은 트리거가 생성.
 * 비-@Transactional(베이스) — sync 커밋이 워커의 독립 tx 에 보여야 하므로 실 커밋으로 간다.
 */
class ExportWorkerE2eTest : ExportWorkerTestBase() {

    private val BATCH = "/api/v1/sync/batch"
    private val kst: ZoneId = ZoneId.of("Asia/Seoul")
    private val cuaBase = OffsetDateTime.of(2030, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHours(9))
    private fun cua(seq: Long) = cuaBase.plusSeconds(seq).toString()

    private fun item(entity: String, uuid: UUID, cua: String, payload: Map<String, Any?>) =
        mapOf("entity" to entity, "clientUuid" to uuid.toString(), "clientUpdatedAt" to cua, "payload" to payload)

    private fun postBatch(vararg items: Map<String, Any?>): MvcResult {
        val json = objectMapper.writeValueAsString(mapOf("items" to items.toList()))
        return mockMvc.perform(post(BATCH).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn()
    }

    private fun bookId(uuid: UUID): Long =
        jdbc.queryForObject("SELECT id FROM book WHERE client_uuid = ?", Long::class.java, uuid)!!

    @Test
    fun `완성이 sync 되면 워커가 bare remote 에 폴더·파일·커밋 메시지를 남긴다`() {
        val book = UUID.randomUUID()
        val chapter = UUID.randomUUID()
        val entry = UUID.randomUUID()
        val title = "관통책"
        val oneLine = "삶은 한 문장으로 압축된다"
        val completedAt = LocalDate.now(kst).atTime(12, 0).atZone(kst).toOffsetDateTime()

        // 1) 책 → 목차 → 완성 entry (완성 전이는 completedAt 동봉).
        assertEquals("OK", resultCode(postBatch(item("BOOK", book, cua(1), mapOf("title" to title, "author" to "저자"))), book))
        assertEquals("OK", resultCode(postBatch(item("CHAPTER", chapter, cua(2), mapOf("bookClientUuid" to book.toString(), "position" to 1, "title" to "1장"))), chapter))
        assertEquals("OK", resultCode(postBatch(item("ENTRY", entry, cua(3), mapOf(
            "chapterClientUuid" to chapter.toString(), "oneLine" to oneLine, "completedAt" to completedAt.toString(),
        ))), entry))

        val bId = bookId(book)

        // 2) 워커 사이클(들) — PENDING 이 소진될 때까지.
        assertTrue(drainCycles() >= 1, "최소 한 사이클은 이 책을 처리한다")

        // 3) bare remote 를 독립 clone 해 사실 검증.
        val clone: Path = cloneRemote()
        val folder = bookFolder(clone, bId)
        assertNotNull(folder, "-b$bId 책 폴더가 원격에 있어야 한다")
        assertTrue(Files.exists(folder!!.resolve("00-목차.md")), "00-목차.md 생성")

        // 완성 파일(NN-*.md) 존재 + 한 문장 압축 인용 + 완성일 KST 헤더.
        val completedFile = Files.walk(folder).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString() != "00-목차.md" }
                .filter { Files.readString(it).contains("> $oneLine") }
                .findFirst().orElse(null)
        }
        assertNotNull(completedFile, "한 문장 압축(> $oneLine) 을 담은 완성 파일이 있어야 한다")
        val content = Files.readString(completedFile!!)
        assertTrue(content.contains("## 3. 한 문장 압축"), "템플릿 3절")
        val kstDate = completedAt.atZoneSameInstant(kst).toLocalDate().toString()
        assertTrue(content.lineSequence().any { it.startsWith("# $kstDate ") }, "완성일 KST 헤더: $kstDate")

        // 목차 체크박스: 완성 챕터는 체크.
        assertTrue(Files.readString(folder.resolve("00-목차.md")).contains("- [x] 1장"), "완성 챕터는 목차에서 체크")

        // 4) 커밋 메시지 = 완성 one_line 승격(첫 줄).
        assertEquals(oneLine, remoteSubject(), "커밋 subject = 완성 one_line")
    }

    @Suppress("UNCHECKED_CAST")
    private fun resultCode(res: MvcResult, uuid: UUID): String? {
        val body = objectMapper.readValue(res.response.contentAsString, Map::class.java)
        val results = body["results"] as List<Map<String, Any?>>
        return results.first { it["clientUuid"] == uuid.toString() }["result"] as String?
    }
}
