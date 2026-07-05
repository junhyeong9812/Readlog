package com.readlog.export.worker

import com.readlog.common.error.ApiException
import com.readlog.common.error.ErrorCode
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * export_job 운영 API — spec §2 ExportAdminController 행.
 *  · GET  /api/v1/admin/export-jobs?status=  (기본 FAILED) → status 필터 목록.
 *  · POST /api/v1/admin/export-jobs/{id}/retry → FAILED 만 재큐(조건부 UPDATE).
 *      - 비FAILED → 400 INVALID_REQUEST, 없는 id → 404 NOT_FOUND. 동시 두 번째 요청도 400(멱등 아님, D-9).
 */
@RestController
@RequestMapping("/api/v1/admin/export-jobs")
class ExportAdminController(private val jobDao: ExportJobDao) {

    @GetMapping
    fun list(@RequestParam(defaultValue = "FAILED") status: String): List<ExportJobView> =
        jobDao.listByStatus(status)

    @PostMapping("/{id}/retry")
    fun retry(@PathVariable id: Long) {
        // 조건부 UPDATE(FAILED→PENDING·attempts=0)의 rowcount 로 상태를 판정 — TOCTOU 없이 멱등 아님을 계약화.
        if (jobDao.retryFailed(id) == 1) return
        if (jobDao.exists(id)) {
            throw ApiException(ErrorCode.INVALID_REQUEST, "FAILED 상태의 잡만 재시도할 수 있습니다: $id")
        }
        throw ApiException(ErrorCode.NOT_FOUND, "export 잡을 찾을 수 없습니다: $id")
    }
}
