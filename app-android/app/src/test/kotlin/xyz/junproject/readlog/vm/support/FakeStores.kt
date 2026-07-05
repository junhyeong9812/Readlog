package xyz.junproject.readlog.vm.support

import xyz.junproject.readlog.vm.ServerUrlStore
import xyz.junproject.readlog.vm.TokenStore

/**
 * SettingsVm 용 fake 저장소 — 토큰의 Keystore 구현·URL 의 SharedPreferences 구현은 android 쪽이라
 * blind JVM 테스트에서는 인메모리 fake 로 대체한다(spec §2 "토큰=Keystore 구현은 android 쪽").
 *
 * ── 구현자 전제 ──
 *  · vm/TokenStore·vm/ServerUrlStore 인터페이스(suspend getter/setter)를 :app 이 정의하고,
 *    android 구현(Keystore/Prefs)은 SettingsVm 밖에서 주입한다(포트-어댑터).
 */
class FakeTokenStore(private var token: String? = null) : TokenStore {
    var saveCount = 0
    override suspend fun getToken(): String? = token
    override suspend fun setToken(token: String) { this.token = token; saveCount++ }
}

class FakeServerUrlStore(private var url: String? = null) : ServerUrlStore {
    var saveCount = 0
    override suspend fun getUrl(): String? = url
    override suspend fun setUrl(url: String) { this.url = url; saveCount++ }
}
