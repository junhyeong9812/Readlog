package xyz.junproject.readlog.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.junproject.readlog.domain.FullResync
import xyz.junproject.readlog.domain.FullResyncDecision

/**
 * 설정 화면 (spec §1) — 서버 URL·토큰 저장 + 전체 재동기화(pending 가드).
 * 토큰 저장은 [TokenStore](Android Keystore), URL 은 [ServerUrlStore](SharedPreferences) 로 위임한다.
 */
class SettingsVm(
    private val repo: ReadlogRepository,
    private val tokenStore: TokenStore,
    private val urlStore: ServerUrlStore,
) : ViewModel() {

    data class SettingsUiState(
        val serverUrl: String = "",
        val token: String = "",
        val message: String? = null,
        val resyncing: Boolean = false,
    )

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val url = urlStore.getUrl() ?: ""
            val token = tokenStore.getToken() ?: ""
            _state.update { it.copy(serverUrl = url, token = token) }
        }
    }

    fun onSaveUrl(url: String) {
        viewModelScope.launch {
            val trimmed = url.trim()
            val parsed = trimmed.toHttpUrlOrNull()
            if (parsed == null) {
                _state.update { it.copy(message = "서버 주소 형식이 올바르지 않습니다.") }
                return@launch
            }
            // 공개 호스트는 HTTPS 강제(평문 토큰 전송 차단). 단 사설대역/localhost 는 개발·LAN 직결용으로 http 허용.
            if (parsed.scheme != "https" && !isPrivateHost(parsed.host)) {
                _state.update { it.copy(message = "공개 서버 주소는 https 만 허용됩니다.") }
                return@launch
            }
            urlStore.setUrl(trimmed)
            _state.update { it.copy(serverUrl = trimmed, message = "서버 주소를 저장했습니다.") }
        }
    }

    /** RFC1918 사설대역·loopback·localhost 판정 — 이 호스트에 한해 평문 http 를 허용한다(LAN/개발 직결). */
    private fun isPrivateHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        val octets = host.split(".")
        if (octets.size != 4 || octets.any { it.toIntOrNull()?.let { n -> n in 0..255 } != true }) return false
        val a = octets[0].toInt()
        val b = octets[1].toInt()
        return a == 127 ||                    // 127.0.0.0/8 loopback
            a == 10 ||                         // 10.0.0.0/8
            (a == 172 && b in 16..31) ||       // 172.16.0.0/12
            (a == 192 && b == 168)             // 192.168.0.0/16
    }

    fun onSaveToken(token: String) {
        viewModelScope.launch {
            tokenStore.setToken(token)
            _state.update { it.copy(token = token, message = "토큰을 저장했습니다.") }
        }
    }

    fun onFullResync() {
        if (_state.value.resyncing) return // in-flight 중복 트리거 차단(R3) — 플래그는 아래에서 동기적으로 세운다.
        _state.update { it.copy(resyncing = true, message = null) }
        viewModelScope.launch {
            try {
                val pending = repo.pendingCount()
                when (val decision = FullResync.evaluate(pending)) {
                    is FullResyncDecision.Rejected ->
                        _state.update {
                            it.copy(
                                message = "미전송 ${decision.pendingCount}건이 있어 전체 재동기화를 할 수 없습니다. 먼저 동기화하세요.",
                            )
                        }
                    FullResyncDecision.Allowed -> {
                        val outcome = repo.fullResync()
                        _state.update { it.copy(message = SyncMessage.forPull(outcome)) }
                    }
                }
            } finally {
                _state.update { it.copy(resyncing = false) } // 성공·거부·예외 모두 플래그 해제.
            }
        }
    }

    fun onMessageShown() = _state.update { it.copy(message = null) }
}
