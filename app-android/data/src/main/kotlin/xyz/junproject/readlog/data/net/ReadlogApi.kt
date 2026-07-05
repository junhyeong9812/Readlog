package xyz.junproject.readlog.data.net

import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query

/**
 * Readlog sync Retrofit 인터페이스 (net/ 계약 R1).
 *
 * suspend 반환은 바디 타입 직접 반환 — 비 2xx 는 retrofit2.HttpException, 소켓/타임아웃은 IOException.
 * (SyncRepository 가 각각 HttpError / ServerUnreachable 로 분기)
 */
interface ReadlogApi {
    @POST("api/v1/sync/batch")
    suspend fun batch(@Body req: SyncBatchRequestDto): SyncBatchResponseDto

    @GET("api/v1/sync")
    suspend fun pull(@Query("afterSeq") afterSeq: Long): SyncPullResponseDto
}
