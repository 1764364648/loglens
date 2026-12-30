package dev.loglens.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AI 分析配置（BYOK）：用户填自己的 Base URL / Key / 模型，调用成本归用户，App 不做代理。
 *
 * API Key 用 Android Keystore 的 AES/GCM 密钥加密后才写进 SharedPreferences。
 * 不能明文存：LogLens 自己就在抓 logcat，Key 一旦被任何一行日志带出去，
 * 导出的文件、分享的片段、发给 AI 的正文都会把它一起送出去。
 */
class AiConfig(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("ai_config", Context.MODE_PRIVATE)

    /** 总开关：默认关，关着的时候没有任何网络请求 */
    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(v) = sp.edit { putBoolean(KEY_ENABLED, v) }

    /** 用户已明确读过「选中的日志会被外发」并同意 */
    var consented: Boolean
        get() = sp.getBoolean(KEY_CONSENT, false)
        set(v) = sp.edit { putBoolean(KEY_CONSENT, v) }

    /**
     * 打开 AI 弹窗就自动发送。默认开（点一下就看到结论），
     * 关掉后由用户在弹窗里自己按「发送」——有人就是不想不打招呼就外发。
     */
    var autoSend: Boolean
        get() = sp.getBoolean(KEY_AUTO_SEND, true)
        set(v) = sp.edit { putBoolean(KEY_AUTO_SEND, v) }

    /** OpenAI 兼容端点，形如 https://api.deepseek.com/v1（末尾斜杠会自动去掉） */
    var baseUrl: String
        get() = sp.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE
        set(v) = sp.edit { putString(KEY_BASE, v.trim().trimEnd('/')) }

    var model: String
        get() = sp.getString(KEY_MODEL, "") ?: ""
        set(v) = sp.edit { putString(KEY_MODEL, v.trim()) }

    /** 只留末 4 位用于界面回显，绝不落明文 */
    val keyHint: String
        get() = sp.getString(KEY_HINT, "") ?: ""

    fun setApiKey(raw: String) {
        val k = raw.trim()
        if (k.isEmpty()) {
            clearKey()
            return
        }
        val enc = runCatching { encrypt(k) }.getOrNull()
        if (enc == null) {
            // 加密不可用时宁可不存，也不降级成明文
            clearKey()
            return
        }
        sp.edit {
            putString(KEY_ENC, enc)
            putString(KEY_HINT, "…" + k.takeLast(4))
        }
    }

    fun apiKey(): String? {
        val enc = sp.getString(KEY_ENC, "") ?: ""
        if (enc.isEmpty()) return null
        return runCatching { decrypt(enc) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun hasKey(): Boolean = (sp.getString(KEY_ENC, "") ?: "").isNotEmpty()

    fun clearKey() {
        sp.edit {
            putString(KEY_ENC, "")
            putString(KEY_HINT, "")
        }
    }

    /** 三项都齐了才允许发请求 */
    val isReady: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && hasKey()

    // ── Keystore AES/GCM ─────────────────────────────────────
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        // iv 与密文拼在一起，解密时按固定长度切开
        return Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP)
    }

    private fun decrypt(enc: String): String {
        val raw = Base64.decode(enc, Base64.NO_WRAP)
        if (raw.size <= IV_LEN) return ""
        val iv = raw.copyOfRange(0, IV_LEN)
        val body = raw.copyOfRange(IV_LEN, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }

    companion object {
        /** 默认给一个国内可用的端点，用户也能改成任意 OpenAI 兼容服务 */
        const val DEFAULT_BASE = "https://api.deepseek.com/v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CONSENT = "consented"
        private const val KEY_AUTO_SEND = "auto_send"
        private const val KEY_BASE = "base_url"
        private const val KEY_MODEL = "model"
        private const val KEY_ENC = "key_enc"
        private const val KEY_HINT = "key_hint"
        private const val ALIAS = "loglens_ai_key"
        private const val IV_LEN = 12
    }
}
