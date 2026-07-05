package xyz.junproject.readlog.platform

import android.content.Context
import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import xyz.junproject.readlog.data.db.ReadlogDb
import xyz.junproject.readlog.data.net.ReadlogApi
import xyz.junproject.readlog.data.net.ReadlogJson
import xyz.junproject.readlog.data.repo.SyncRepository
import xyz.junproject.readlog.platform.work.WorkSyncScheduler
import xyz.junproject.readlog.vm.ReadlogRepository
import xyz.junproject.readlog.vm.ServerUrlStore
import xyz.junproject.readlog.vm.TokenStore
import xyz.junproject.readlog.vm.sync.SyncScheduler

/**
 * 수동 DI 컨테이너 (Hilt 불요) — Room·Retrofit·저장소·리포지토리를 1회 조립한다.
 *
 * · DB: android 런타임 BundledSQLiteDriver(p03 이월). release 는 migration 필수라 여기선 fallback 없음.
 * · 네트워크: baseUrl 은 고정 placeholder 이고, 매 요청마다 [DynamicHostInterceptor] 가 설정된 서버 URL 로
 *   호스트/스킴/포트를 갈아끼운다(설정에서 URL 변경 시 재시작·재조립 없이 즉시 반영). [AuthInterceptor] 가
 *   토큰을 Bearer 헤더로 싣는다(HTTPS 강제는 network-security-config).
 */
class AppContainer(context: Context) {

    val tokenStore: TokenStore = KeystoreTokenStore(context)
    val urlStore: ServerUrlStore = PrefsServerUrlStore(context)

    private val db: ReadlogDb =
        Room.databaseBuilder<ReadlogDb>(context.applicationContext, name = context.getDatabasePath(DB_NAME).absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    private val okHttp: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(DynamicHostInterceptor(urlStore))
        .addInterceptor(AuthInterceptor(tokenStore))
        .build()

    private val api: ReadlogApi = Retrofit.Builder()
        .baseUrl(PLACEHOLDER_BASE)
        .client(okHttp)
        .addConverterFactory(ReadlogJson.json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(ReadlogApi::class.java)

    val repository: ReadlogRepository =
        ReadlogRepositoryImpl(db.syncDao()) { SyncRepository.create(db.syncDao(), api) }

    // T6: 자동 동기화 스케줄러(WorkManager). SyncWorker 기본 배선은 이 컨테이너의 repository 를 쓴다.
    val syncScheduler: SyncScheduler =
        WorkSyncScheduler(WorkManager.getInstance(context.applicationContext))

    private companion object {
        const val DB_NAME = "readlog.db"
        const val PLACEHOLDER_BASE = "http://localhost/"
    }
}

/**
 * 매 요청 호스트를 설정된 서버 URL 로 치환. URL 미설정이면 placeholder 유지(요청은 연결 실패로 표면화).
 * malformed·비-https(공개) URL 은 저장단(SettingsVm.onSaveUrl)에서 이미 차단되므로 여기 도달하는 값은
 * 파싱 가능한 것으로 본다 — 방어적으로 toHttpUrlOrNull 이 null 이면 원 요청(placeholder) 그대로 진행한다.
 */
private class DynamicHostInterceptor(private val urlStore: ServerUrlStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val configured = runBlocking { urlStore.getUrl() }?.toHttpUrlOrNull()
        val request = chain.request()
        if (configured == null) return chain.proceed(request)
        val newUrl = request.url.newBuilder()
            .scheme(configured.scheme)
            .host(configured.host)
            .port(configured.port)
            .build()
        return chain.proceed(request.newBuilder().url(newUrl).build())
    }
}

/** 저장된 토큰을 Authorization: Bearer 로 첨부(없으면 원 요청 그대로). */
private class AuthInterceptor(private val tokenStore: TokenStore) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val token = runBlocking { tokenStore.getToken() }
        val request = if (token.isNullOrBlank()) chain.request()
        else chain.request().newBuilder().header("Authorization", "Bearer $token").build()
        return chain.proceed(request)
    }
}
