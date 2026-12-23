package me.rerere.rikkahub.voice

import android.content.Context

/**
 * PaiVoice 通话配置，只存在手机本地（SharedPreferences），不进聊天记录、不上传。
 *
 * 这里只配 ASR/TTS。对话模型不单独设置：通话连当前聊天窗口，
 * 由 VoiceCallService 把当前窗口的模型配置和最近对话随 start 发给服务器。
 * 密钥只在通话开始时随 start 消息发给自己的 PaiVoice 服务器（见 PaiVoiceClient），
 * 不发给任何第三方；真正去调 ASR/TTS/对话模型的是服务器。
 *
 * 对照 PaiVoice 源码（packages/realtime-core/server.py）：
 * - 服务端地址是 WebSocket，路径由部署决定，本机默认走 /ws。
 * - token 可选：服务端设了 PAIVOICE_TOKEN 时，客户端要在 start 消息里带 token 字段，
 *   对不上服务端直接回 error: Unauthorized 并断开；没设 token 时可以不填。
 * - ASR/TTS 配置和当前窗口对话模型随 start.providers 发给后端，
 *   后端逐字段读取，空值回退它自己的环境变量（env）。
 */
data class PaiVoiceConfig(
    val url: String = DEFAULT_URL,
    val token: String = "",
    // 服务器用自签名证书时必须打开，否则 wss 连不上；关掉则走系统证书校验。
    val allowSelfSignedCert: Boolean = true,

    // ---- ASR（语音转文字）：bailian（阿里云百炼）/ groq / siliconflow（硅基流动）/ custom（自定义）
    // 提供商/地址/模型/钥匙全部自由填写，下面的默认值只是打开设置页时预填，不限制改。 ----
    val asrProvider: String = ASR_PROVIDER_GROQ,
    val asrUrl: String = ASR_GROQ_URL,
    val asrApiKey: String = "",
    val asrModel: String = ASR_GROQ_MODEL,

    // ---- TTS（文字转语音，ElevenLabs） ----
    val ttsUrl: String = TTS_DEFAULT_URL,
    val ttsApiKey: String = "",
    val ttsVoiceId: String = "",
    val ttsModel: String = TTS_DEFAULT_MODEL,
    // 下面四项是 ElevenLabs 的 voice_settings，范围见各字段注释，保存时会自动夹回范围内。
    val ttsStability: Float = 0.5f, // 稳定性 0~1，越低越有感情起伏，越高越平稳
    val ttsSimilarityBoost: Float = 0.75f, // 相似度增强 0~1，越高越贴近原声音色
    val ttsStyle: Float = 0f, // 风格夸张 0~1，0 是不夸张
    val ttsSpeed: Float = 1.0f, // 语速 0.7~1.2，1.0 是原速
    val ttsUseSpeakerBoost: Boolean = true, // 说话人增强，打开声音更清晰靠前

) {
    companion object {
        const val DEFAULT_URL = "wss://45.152.65.173:8783/ws"

        // ASR 提供商标识，存进本地、也原样发给后端，别改字符串值。
        const val ASR_PROVIDER_BAILIAN = "bailian"
        const val ASR_PROVIDER_GROQ = "groq"
        const val ASR_PROVIDER_SILICONFLOW = "siliconflow"
        const val ASR_PROVIDER_CUSTOM = "custom"

        // ASR 各家默认接口地址和模型（都是 OpenAI 兼容的 /audio/transcriptions）。
        const val ASR_GROQ_URL = "https://api.groq.com/openai/v1"
        const val ASR_GROQ_MODEL = "whisper-large-v3-turbo"
        const val ASR_SILICONFLOW_URL = "https://api.siliconflow.cn/v1"
        const val ASR_SILICONFLOW_MODEL = "FunAudioLLM/SenseVoiceSmall"
        // 百炼地址留空时 AsrClient 会按模型拼她业务空间的默认路径；这里预填 inference 地址方便看。
        const val ASR_BAILIAN_URL = "wss://ws-j0d35q9jai174ox1.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference"
        const val ASR_BAILIAN_MODEL = "qwen-audio-3.1-asr-flash-streaming"

        // TTS（ElevenLabs）默认接口地址和模型。
        const val TTS_DEFAULT_URL = "https://api.elevenlabs.io"
        // 通话要演情绪标签，默认就用支持标签的 v4 Turbo；
        // flash/multilingual 不演标签。
        const val TTS_DEFAULT_MODEL = "eleven_v4_turbo"

        /** 切换 ASR 提供商时自动填的默认地址；自定义没有默认，返回空串。 */
        fun asrDefaultUrl(provider: String): String = when (provider) {
            ASR_PROVIDER_BAILIAN -> ASR_BAILIAN_URL
            ASR_PROVIDER_GROQ -> ASR_GROQ_URL
            ASR_PROVIDER_SILICONFLOW -> ASR_SILICONFLOW_URL
            else -> ""
        }

        /** 切换 ASR 提供商时自动填的默认模型；自定义没有默认，返回空串。 */
        fun asrDefaultModel(provider: String): String = when (provider) {
            ASR_PROVIDER_BAILIAN -> ASR_BAILIAN_MODEL
            ASR_PROVIDER_GROQ -> ASR_GROQ_MODEL
            ASR_PROVIDER_SILICONFLOW -> ASR_SILICONFLOW_MODEL
            else -> ""
        }

        private const val PREFS_NAME = "paivoice_config"
        private const val KEY_URL = "url"
        private const val KEY_TOKEN = "token"
        private const val KEY_ALLOW_SELF_SIGNED = "allow_self_signed"
        private const val KEY_ASR_PROVIDER = "asr_provider"
        private const val KEY_ASR_URL = "asr_url"
        private const val KEY_ASR_API_KEY = "asr_api_key"
        private const val KEY_ASR_MODEL = "asr_model"
        private const val KEY_TTS_URL = "tts_url"
        private const val KEY_TTS_API_KEY = "tts_api_key"
        private const val KEY_TTS_VOICE_ID = "tts_voice_id"
        private const val KEY_TTS_MODEL = "tts_model"
        private const val KEY_TTS_STABILITY = "tts_stability"
        private const val KEY_TTS_SIMILARITY_BOOST = "tts_similarity_boost"
        private const val KEY_TTS_STYLE = "tts_style"
        private const val KEY_TTS_SPEED = "tts_speed"
        private const val KEY_TTS_USE_SPEAKER_BOOST = "tts_use_speaker_boost"

        // NaN/无穷大夹不回范围内（coerceIn 对 NaN 返回 NaN），
        // 而 JSONObject.put(Double.NaN) 会抛异常，所以先兜底成默认值再夹范围
        private fun Float.finiteIn(default: Float, min: Float, max: Float): Float =
            (if (isFinite()) this else default).coerceIn(min, max)

        fun load(context: Context): PaiVoiceConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val asrProvider = prefs.getString(KEY_ASR_PROVIDER, ASR_PROVIDER_GROQ)
                ?.takeIf {
                    it == ASR_PROVIDER_BAILIAN || it == ASR_PROVIDER_GROQ ||
                        it == ASR_PROVIDER_SILICONFLOW || it == ASR_PROVIDER_CUSTOM
                } ?: ASR_PROVIDER_GROQ
            return PaiVoiceConfig(
                url = prefs.getString(KEY_URL, DEFAULT_URL)?.ifBlank { DEFAULT_URL } ?: DEFAULT_URL,
                token = prefs.getString(KEY_TOKEN, "") ?: "",
                allowSelfSignedCert = prefs.getBoolean(KEY_ALLOW_SELF_SIGNED, true),
                asrProvider = asrProvider,
                // 没存过（老版本升级上来）就按当前提供商的默认填，设置页打开就是能用的样子。
                asrUrl = prefs.getString(KEY_ASR_URL, null) ?: asrDefaultUrl(asrProvider),
                asrApiKey = prefs.getString(KEY_ASR_API_KEY, "") ?: "",
                asrModel = prefs.getString(KEY_ASR_MODEL, null) ?: asrDefaultModel(asrProvider),
                ttsUrl = prefs.getString(KEY_TTS_URL, null) ?: TTS_DEFAULT_URL,
                ttsApiKey = prefs.getString(KEY_TTS_API_KEY, "") ?: "",
                ttsVoiceId = prefs.getString(KEY_TTS_VOICE_ID, "") ?: "",
                ttsModel = prefs.getString(KEY_TTS_MODEL, null) ?: TTS_DEFAULT_MODEL,
                ttsStability = prefs.getFloat(KEY_TTS_STABILITY, 0.5f).finiteIn(0.5f, 0f, 1f),
                ttsSimilarityBoost = prefs.getFloat(KEY_TTS_SIMILARITY_BOOST, 0.75f).finiteIn(0.75f, 0f, 1f),
                ttsStyle = prefs.getFloat(KEY_TTS_STYLE, 0f).finiteIn(0f, 0f, 1f),
                ttsSpeed = prefs.getFloat(KEY_TTS_SPEED, 1.0f).finiteIn(1.0f, 0.7f, 1.2f),
                ttsUseSpeakerBoost = prefs.getBoolean(KEY_TTS_USE_SPEAKER_BOOST, true),
            )
        }

        fun save(context: Context, config: PaiVoiceConfig) {
            val provider = config.asrProvider.takeIf {
                it == ASR_PROVIDER_BAILIAN || it == ASR_PROVIDER_GROQ ||
                    it == ASR_PROVIDER_SILICONFLOW || it == ASR_PROVIDER_CUSTOM
            } ?: ASR_PROVIDER_GROQ
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_URL, config.url.trim().ifBlank { DEFAULT_URL })
                .putString(KEY_TOKEN, config.token.trim())
                .putBoolean(KEY_ALLOW_SELF_SIGNED, config.allowSelfSignedCert)
                .putString(KEY_ASR_PROVIDER, provider)
                // Groq/硅基流动地址或模型清空了就恢复该家默认，免得存下用不了的空值；
                // 自定义则原样保留（可以是空的，等用户自己填）。
                .putString(
                    KEY_ASR_URL,
                    config.asrUrl.trim().ifBlank { asrDefaultUrl(provider) },
                )
                .putString(KEY_ASR_API_KEY, config.asrApiKey.trim())
                .putString(
                    KEY_ASR_MODEL,
                    config.asrModel.trim().ifBlank { asrDefaultModel(provider) },
                )
                .putString(KEY_TTS_URL, config.ttsUrl.trim().ifBlank { TTS_DEFAULT_URL })
                .putString(KEY_TTS_API_KEY, config.ttsApiKey.trim())
                .putString(KEY_TTS_VOICE_ID, config.ttsVoiceId.trim())
                .putString(KEY_TTS_MODEL, config.ttsModel.trim().ifBlank { TTS_DEFAULT_MODEL })
                .putFloat(KEY_TTS_STABILITY, config.ttsStability.finiteIn(0.5f, 0f, 1f))
                .putFloat(KEY_TTS_SIMILARITY_BOOST, config.ttsSimilarityBoost.finiteIn(0.75f, 0f, 1f))
                .putFloat(KEY_TTS_STYLE, config.ttsStyle.finiteIn(0f, 0f, 1f))
                .putFloat(KEY_TTS_SPEED, config.ttsSpeed.finiteIn(1.0f, 0.7f, 1.2f))
                .putBoolean(KEY_TTS_USE_SPEAKER_BOOST, config.ttsUseSpeakerBoost)
                .apply()
        }
    }
}
