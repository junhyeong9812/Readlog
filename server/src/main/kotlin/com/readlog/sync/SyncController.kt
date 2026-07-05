package com.readlog.sync

import com.readlog.sync.dto.SyncBatchRequest
import com.readlog.sync.dto.SyncBatchResponse
import com.readlog.sync.dto.SyncPullResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 동기화 API — design §4.
 *  · POST /api/v1/sync/batch : 멱등 upsert 배치(항목별 결과, HTTP 200 고정 — 항목 실패는 결과로 표현).
 *  · GET  /api/v1/sync?afterSeq= : 증분 pull.
 *
 * malformed JSON·알 수 없는 entity enum 은 Jackson 역직렬화 실패 → HttpMessageNotReadable →
 * GlobalExceptionHandler 가 400 INVALID_REQUEST 로 전체 거부한다.
 */
@RestController
@RequestMapping("/api/v1/sync")
class SyncController(private val service: SyncService) {

    @PostMapping("/batch")
    fun batch(@RequestBody request: SyncBatchRequest): SyncBatchResponse = service.batch(request)

    @GetMapping
    fun pull(@RequestParam afterSeq: Long): SyncPullResponse = service.pull(afterSeq)
}
