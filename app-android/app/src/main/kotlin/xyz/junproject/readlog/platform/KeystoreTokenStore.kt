package xyz.junproject.readlog.platform

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.junproject.readlog.vm.TokenStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API 토큰을 Android Keystore(AES/GCM)로 암호화해 SharedPreferences 에 저장한다 (C-5).
 *
 * EncryptedSharedPreferences(security-crypto, deprecated) 대신 현행 표준인 AndroidKeyStore 직접 사용:
 * 하드웨어 보안모듈(가능 기기)에 상주하는 AES 키로 GCM 암호화 → 평문 토큰은 디스크에 남지 않는다.
 * 저장 포맷: prefs["token"] = base64(iv):base64(ciphertext). 단일 소유 기기 수준(definition §6 C-16).
 */
class KeystoreTokenStore(context: Context) : TokenStore {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override suspend fun getToken(): String? = withContext(Dispatchers.IO) {
        val stored = prefs.getString(KEY_TOKEN, null) ?: return@withContext null
        val parts = stored.split(SEP)
        if (parts.size != 2) return@withContext null
        try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            // 복호 실패(AEADBadTagException·KeyPermanentlyInvalidatedException·기타 키/암호 오류).
            // 단일 소유 기기(C-16)에서 키 소실의 복구 경로는 토큰 재입력이므로, 되살릴 수 없는
            // 스테일 blob 을 지워 "미설정" 상태로 되돌린다(재입력 가능). 예외를 삼키지 않고 null 로 표면화.
            clearStale()
            null
        } catch (e: IllegalArgumentException) {
            // Base64 디코드 실패(blob 손상) — 동일 복구 경로(스테일 제거 후 재입력).
            clearStale()
            null
        }
    }

    /** 복호 불가/손상된 저장 blob 을 제거해 토큰 재입력이 가능한 미설정 상태로 되돌린다(단일 기기 복구 경로). */
    private fun clearStale() = prefs.edit().remove(KEY_TOKEN).apply()

    override suspend fun setToken(token: String) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(iv, Base64.NO_WRAP) + SEP + Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString(KEY_TOKEN, packed).apply()
    }

    /** AndroidKeyStore 의 AES 키(없으면 생성). */
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val PREFS = "readlog_secure"
        const val KEY_TOKEN = "token"
        const val KEY_ALIAS = "readlog_token_key"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val SEP = ":"
    }
}
