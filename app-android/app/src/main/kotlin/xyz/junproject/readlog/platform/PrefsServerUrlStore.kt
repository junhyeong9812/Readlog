package xyz.junproject.readlog.platform

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.junproject.readlog.vm.ServerUrlStore

/**
 * 서버 URL 을 SharedPreferences 에 평문 저장한다 (설정 저장 — URL·커서 외는 민감정보 아님).
 */
class PrefsServerUrlStore(context: Context) : ServerUrlStore {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override suspend fun getUrl(): String? = withContext(Dispatchers.IO) {
        prefs.getString(KEY_URL, null)
    }

    override suspend fun setUrl(url: String) = withContext(Dispatchers.IO) {
        prefs.edit().putString(KEY_URL, url).apply()
    }

    private companion object {
        const val PREFS = "readlog_settings"
        const val KEY_URL = "server_url"
    }
}
