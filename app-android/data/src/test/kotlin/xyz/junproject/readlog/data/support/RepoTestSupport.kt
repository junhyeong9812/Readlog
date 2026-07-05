package xyz.junproject.readlog.data.support

import retrofit2.converter.kotlinx.serialization.asConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockWebServer
import retrofit2.Retrofit
import xyz.junproject.readlog.data.db.ReadlogDb
import xyz.junproject.readlog.data.net.ReadlogApi
import xyz.junproject.readlog.data.net.ReadlogJson

/**
 * SyncRepository 통합(왕복) 테스트 하네스 — Room(JVM/BundledSQLite) + Retrofit + MockWebServer.
 *
 * 실서버 없이 서버 계약(공유 fixture 와 동일 JSON shape)만으로 flush/pull 왕복을 검증한다
 * (spec 설계메모: "서버 실서버 왕복은 p04, p03 은 MockWebServer + 공유 fixture 가 계약 검증").
 *
 * ── 구현자 전제 ──
 *  R1) net/ 에 Retrofit 인터페이스 ReadlogApi:
 *        @POST("api/v1/sync/batch") suspend fun batch(@Body req: SyncBatchRequestDto): SyncBatchResponseDto
 *        @GET("api/v1/sync")        suspend fun pull(@Query("afterSeq") afterSeq: Long): SyncPullResponseDto
 *  R2) Retrofit converter = retrofit2-kotlinx-serialization-converter(asConverterFactory). ReadlogJson.json 재사용.
 *  R3) 테스트 의존성 추가: okhttp3 mockwebserver, retrofit converter(이미 :data 런타임 의존).
 */
class RepoTestSupport {

    val server = MockWebServer()
    val db: ReadlogDb = RoomTestSupport.inMemory()

    val api: ReadlogApi by lazy {
        val contentType = "application/json".toMediaType()
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(ReadlogJson.json.asConverterFactory(contentType))
            .build()
            .create(ReadlogApi::class.java)
    }

    fun shutdown() {
        db.close()
        server.shutdown()
    }
}
