package com.readlog.reading

import com.readlog.reading.dto.BookDetail
import com.readlog.reading.dto.BookListItem
import com.readlog.reading.dto.ChapterDetail
import com.readlog.reading.dto.StatsResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 조회 API — design §4. 쓰기 경로 없음(phase-03).
 * 비숫자 path variable 은 Spring 이 MethodArgumentTypeMismatchException 을 던져
 * GlobalExceptionHandler 가 400 INVALID_REQUEST 로 매핑한다.
 */
@RestController
@RequestMapping("/api/v1")
class ReadingQueryController(private val service: ReadingQueryService) {

    @GetMapping("/books")
    fun books(): List<BookListItem> = service.listBooks()

    @GetMapping("/books/{id}")
    fun bookDetail(@PathVariable id: Long): BookDetail = service.bookDetail(id)

    @GetMapping("/chapters/{id}")
    fun chapterDetail(@PathVariable id: Long): ChapterDetail = service.chapterDetail(id)

    @GetMapping("/stats")
    fun stats(): StatsResponse = service.stats()
}
