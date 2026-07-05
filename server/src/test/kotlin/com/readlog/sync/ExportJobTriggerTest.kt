package com.readlog.sync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * export_job 트리거 판정 전수 (design §6 · definition §4 · spec 계약상세).
 * ExportJobRecorder 는 도메인 write 와 **같은 트랜잭션**에서 job INSERT — 렌더·push 는 T3.
 *
 * 격리: 선행 엔티티는 sync 를 우회한 직접 INSERT(insertBook/Chapter/seedCompletedEntry)로 시드해
 *   해당 책에 export_job 이 0인 깨끗한 상태에서 "이 write 하나"의 job 만 관측한다.
 *
 * 커밋 메시지 계약(quoted): BOOK 신규="[제목] 시작" · 제목변경/완성영향="[제목] 갱신" ·
 *   목차변경="[제목] 목차 갱신" · 완성 전이=one_line 전문.
 */
class ExportJobTriggerTest : SyncTestBase() {

    @Test
    fun `BOOK 신규 생성은 시작 export_job 을 만든다`() {
        val book = UUID.randomUUID()
        postBatch(item("BOOK", book, cua(1), mapOf("title" to "새책", "author" to null)))
        assertEquals(listOf("[새책] 시작"), exportJobs(book))
    }

    @Test
    fun `BOOK 제목 변경은 갱신 export_job 을 만든다`() {
        val book = UUID.randomUUID()
        insertBook(uuid = book, title = "구제목")   // sync 우회 시드 → job 0
        postBatch(item("BOOK", book, cua(9), mapOf("title" to "새제목", "author" to null)))
        assertEquals(listOf("[새제목] 갱신"), exportJobs(book))
    }

    @Test
    fun `BOOK 저자만 변경은 export_job 을 만들지 않는다`() {
        val book = UUID.randomUUID()
        insertBook(uuid = book, title = "제목고정", author = null)
        postBatch(item("BOOK", book, cua(9), mapOf("title" to "제목고정", "author" to "새저자")))
        assertTrue(exportJobs(book).isEmpty(), "저자 변경은 export 트리거가 아니다(design §6 정본)")
    }

    @Test
    fun `CHAPTER 변경은 목차 갱신 job 을 만들고 같은 책 PENDING 이 있으면 디바운스로 skip 된다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "목차책")   // job 0
        // 첫 목차 변경 → job 1개
        postBatch(item("CHAPTER", UUID.randomUUID(), cua(1), mapOf("bookClientUuid" to book.toString(), "position" to 1, "title" to "1장")))
        assertEquals(listOf("[목차책] 목차 갱신"), exportJobs(book))
        // 둘째 목차 변경 → 같은 책 PENDING 존재 → skip
        postBatch(item("CHAPTER", UUID.randomUUID(), cua(2), mapOf("bookClientUuid" to book.toString(), "position" to 2, "title" to "2장")))
        assertEquals(1, exportJobs(book).size, "PENDING 디바운스: 연속 목차 변경은 job 1개")
        assertTrue(bId > 0)
    }

    @Test
    fun `ENTRY 완성 전이는 one_line 전문을 메시지로 하는 job 을 만든다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "완성책")
        val ch = UUID.randomUUID()
        insertChapter(bookId = bId, uuid = ch)
        val entry = UUID.randomUUID()
        postBatch(item("ENTRY", entry, cua(1), mapOf(
            "chapterClientUuid" to ch.toString(), "oneLine" to "삶은 한 문장으로 압축된다", "completedAt" to cuaAt(1).toString(),
        )))
        assertEquals(listOf("삶은 한 문장으로 압축된다"), exportJobs(book), "완성 전이 메시지 = one_line 전문")
    }

    @Test
    fun `완성 Entry 수정은 갱신 job 을 만든다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "수정책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        val entry = UUID.randomUUID()
        seedCompletedEntry(chapterId = chId, oneLine = "이미완성", completedAt = cuaAt(1), uuid = entry)  // job 0
        // 완성 상태 유지하며 summary 수정
        postBatch(item("ENTRY", entry, cua(9), mapOf(
            "chapterClientUuid" to ch.toString(), "oneLine" to "이미완성", "summary" to "정리 추가",
        )))
        assertEquals(listOf("[수정책] 갱신"), exportJobs(book))
    }

    @Test
    fun `완성 챕터에 fragment 추가는 갱신 job 을 만든다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "조각책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        seedCompletedEntry(chapterId = chId, oneLine = "완성됨", completedAt = cuaAt(1))  // job 0
        postBatch(item("FRAGMENT", UUID.randomUUID(), cua(9), mapOf(
            "chapterClientUuid" to ch.toString(), "kind" to "FEELING", "memo" to "완성 후 조각",
        )))
        assertEquals(listOf("[조각책] 갱신"), exportJobs(book))
    }

    @Test
    fun `완성 취소는 갱신 job 을 만든다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "취소책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        val entry = UUID.randomUUID()
        seedCompletedEntry(chapterId = chId, oneLine = "완성됨", completedAt = cuaAt(1), uuid = entry)  // job 0
        postBatch(item("ENTRY", entry, cua(9), mapOf("chapterClientUuid" to ch.toString(), "oneLine" to null)))
        assertEquals(listOf("[취소책] 갱신"), exportJobs(book))
    }

    @Test
    fun `미완성 챕터만 건드는 write 는 export_job 을 만들지 않는다`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "미완성책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        insertEntry(chapterId = chId, oneLine = null)  // 미완성 entry 시드
        // 미완성 entry 의 summary 만 수정 + 미완성 챕터 fragment 추가
        postBatch(
            item("FRAGMENT", UUID.randomUUID(), cua(9), mapOf("chapterClientUuid" to ch.toString(), "kind" to "SENSE", "memo" to "미완성 조각")),
        )
        assertTrue(exportJobs(book).isEmpty(), "미완성 산출물에 영향 없는 write 는 job 없음")
    }

    @Test
    fun `항목이 실패하면 그 항목의 export_job 도 남지 않는다(트랜잭션 원자)`() {
        val book = UUID.randomUUID()
        val bId = insertBook(uuid = book, title = "원자책")
        val ch = UUID.randomUUID()
        val chId = insertChapter(bookId = bId, uuid = ch)
        insertEntry(chapterId = chId, oneLine = null)  // 미완성 시드
        val entry = UUID.randomUUID()
        // 최초 완성인데 completedAt 누락 → FAILED → 도메인 write 와 job 이 함께 롤백
        val res = postBatch(item("ENTRY", entry, cua(9), mapOf(
            "chapterClientUuid" to ch.toString(), "oneLine" to "완성시도",
        )))
        assertEquals("FAILED", resultCode(res, entry))
        assertTrue(exportJobs(book).isEmpty(), "실패 항목은 export_job 도 만들지 않는다")
    }
}
