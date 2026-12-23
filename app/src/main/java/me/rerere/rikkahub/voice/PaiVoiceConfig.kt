package me.rerere.rikkahub.voice

import android.content.Context

/**
 * PaiVoice 通话配置，只存在手机本地（SharedPreferences），不进聊天记录、不上传。
 *
 * 对照 PaiVoice 源码（packages/realtime-core/server.py）：
 * - 服务端地址是 WebSocket，路径由部署决定，本机默认走 /ws。
 * - token 可选：服务端设了 PAIVOICE_TOKEN 时，客户端要在 start 消息里带 token 字段，
 *   对不上服务端直接回 error: Unauthorized 并断开；没设 token 时可以不填。
 */
data class PaiVoiceConfig(
    val url: String = DEFAULT_URL,
    val token: String = "",
    // 服务器用自签名证书时必须打开，否则 wss 连不上；关掉则走系统证书校验。
    val allowSelfSignedCert: Boolean = true,
) {
    companion object {
        const val DEFAULT_URL = "wss://45.152.65.173:8783/ws"

        private const val PREFS_NAME = "paivoice_config"
        private const val KEY_URL = "url"
        private const val KEY_TOKEN = "token"
        private const val KEY_ALLOW_SELF_SIGNED = "allow_self_signed"

        fun load(context: Context): PaiVoiceConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return PaiVoiceConfig(
                url = prefs.getString(KEY_URL, DEFAULT_URL)?.ifBlank { DEFAULT_URL } ?: DEFAULT_URL,
                token = prefs.getString(KEY_TOKEN, "") ?: "",
                allowSelfSignedCert = prefs.getBoolean(KEY_ALLOW_SELF_SIGNED, true),
            )
        }

        fun save(context: Context, config: PaiVoiceConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_URL, config.url.trim().ifBlank { DEFAULT_URL })
                .putString(KEY_TOKEN, config.token.trim())
                .putBoolean(KEY_ALLOW_SELF_SIGNED, config.allowSelfSignedCert)
                .apply()
        }
    }
}
