package xyz.junproject.readlog.vm

/**
 * 설정 저장소 포트 (p04) — 토큰은 Android Keystore 암호화(C-5), URL 은 SharedPreferences.
 * android 구현은 SettingsVm 밖에서 주입한다(포트-어댑터). blind 테스트는 인메모리 fake 로 대체.
 */
interface TokenStore {
    suspend fun getToken(): String?
    suspend fun setToken(token: String)
}

interface ServerUrlStore {
    suspend fun getUrl(): String?
    suspend fun setUrl(url: String)
}
