/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.tts.provider.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val TAG = "ElevenLabsTTSProvider"

class ElevenLabsTTSProvider : TTSProvider<TTSProviderSetting.ElevenLabs> {
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.ElevenLabs,
        request: TTSRequest
    ): Flow<AudioChunk> = flow {
        try {
            // clamp 到 API 要求的区间, 防止迁移/导入的旧设置超范围触发 400
            val stability = providerSetting.stability.coerceIn(0f, 1f)
            val similarityBoost = providerSetting.similarityBoost.coerceIn(0f, 1f)
            val speed = providerSetting.speed.coerceIn(0.7f, 1.2f)
            val style = providerSetting.style.coerceIn(0f, 1f)
            val text = normalizeElevenLabsText(request.text)
            val configuredModel = providerSetting.modelId.trim().ifBlank { "eleven_v4_turbo" }
            val hasEmotionTags = EMOTION_TAG.containsMatchIn(text)
            // Audio Tags 只在 v3/v4 系列表演；flash/multilingual 会把
            // [happy] 当普通英文念出来或直接忽略。通话提示词要求每句带标签，
            // 所以带标签却选了旧模型时自动改走 v4 Turbo 的对话接口。
            val modelId = if (hasEmotionTags && !isDialogueModel(configuredModel)) {
                Log.w(TAG, "model $configuredModel does not perform audio tags; using eleven_v4_turbo")
                "eleven_v4_turbo"
            } else {
                configuredModel
            }
            val useDialogue = isDialogueModel(modelId)
            val baseUrl = providerSetting.baseUrl.trim().trimEnd('/')

            val requestBody = if (useDialogue) {
                // v3/v4 的标签接口是 Text to Dialogue，不是普通
                // text-to-speech/{voice_id}。单人通话也传一个 input。
                // settings 只认 stability；v4 另认 similarity（注意不是
                // similarity_boost），speed/style 在 v4 上会被静默忽略，
                // 语速改由本地播放速度实现（见 TtsController.setProvider）。
                JSONObject().apply {
                    put(
                        "inputs",
                        org.json.JSONArray().put(
                            JSONObject().apply {
                                put("text", text)
                                put("voice_id", providerSetting.voiceId)
                            }
                        )
                    )
                    put("model_id", modelId)
                    put("language_code", "zh")
                    put("settings", JSONObject().apply {
                        // stability 太高时标签几乎不响应；通话要情绪，
                        // 上限压到 0.5，设置页调得更低仍按用户的值。
                        put("stability", minOf(stability, 0.5f))
                        if (modelId.startsWith("eleven_v4")) {
                            put("similarity", similarityBoost)
                        }
                    })
                }
            } else {
                JSONObject().apply {
                    put("text", text)
                    put("model_id", modelId)
                    put("voice_settings", JSONObject().apply {
                        put("stability", stability)
                        put("similarity_boost", similarityBoost)
                        put("style", style)
                        // speed 不进请求：统一由 TtsController 本地播放速度
                        // 实现，v4 不支持该字段、旧模型带标签改走 v4 时
                        // 也不会丢语速，更不会双重加速。
                        put("use_speaker_boost", providerSetting.useSpeakerBoost)
                    })
                }
            }

            // 不打正文/钥匙/声音 ID，只留排查模型与标签是否进请求所需信息。
            Log.i(
                TAG,
                "generateSpeech model=$modelId dialogue=$useDialogue " +
                    "emotionTags=${EMOTION_TAG.findAll(text).count()} speed=$speed " +
                    "stability=$stability textLength=${text.length}"
            )

            val url = if (useDialogue) {
                "$baseUrl/text-to-dialogue?output_format=mp3_44100_128"
            } else {
                // output_format 是 query 参数；放 body 里服务端不认，
                // v3 等模型可能默认回 PCM 却被按 MP3 解析。
                "$baseUrl/text-to-speech/${providerSetting.voiceId}" +
                    "?output_format=mp3_44100_128"
            }
            val httpRequest = Request.Builder()
                .url(url)
                .addHeader("xi-api-key", providerSetting.apiKey)
                .addHeader("Content-Type", "application/json")
                .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val response = httpClient.newCall(httpRequest).execute()

            if (!response.isSuccessful) {
                val errorBody = try {
                    response.body.string()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to read error body", e)
                    null
                }
                Log.e(TAG, "generateSpeech failed: code=${response.code}, message=${response.message}, body=$errorBody, model=$modelId")
                throw Exception("ElevenLabs TTS request failed: ${response.code} ${response.message}")
            }

            val audioData = response.body.bytes()

            emit(
                AudioChunk(
                    data = audioData,
                    format = AudioFormat.MP3,
                    isLast = true,
                    metadata = mapOf(
                        "provider" to "elevenlabs",
                        "model" to modelId
                    )
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "generateSpeech exception: modelId=${providerSetting.modelId}", e)
            throw e
        }
    }
}
private val EMOTION_TAG = Regex("\\[[A-Za-z][A-Za-z '\\-]{0,30}\\]")

internal fun isElevenLabsDialogueModel(modelId: String): Boolean =
    modelId.startsWith("eleven_v3") || modelId.startsWith("eleven_v4")

private fun isDialogueModel(modelId: String): Boolean = isElevenLabsDialogueModel(modelId)

/**
 * 送合成前规范化空白：模型常在中文之间、标点前留空格，ElevenLabs 会把
 * 这些空格念成句中停顿，听感就是一句话中间有空。中文与中文标点相邻的
 * 空格全去掉，其余空白（含换行）压成一个空格；情绪标签后保留一个空格，
 * 让标签和正文分得开。英文词间空格不受影响。
 */
internal fun normalizeElevenLabsText(text: String): String {
    val cjk = "\\u4e00-\\u9fff\\u3400-\\u4dbf"
    val cjkPunct = "，。！？；：、…—·「」『』《》〈〉【】（）"
    return text
        .replace(Regex("(\\[[A-Za-z][A-Za-z '\\-]{0,30}\\])(?=[$cjk])"), "$1 ")
        .replace(Regex("[ \\t\\u3000]+"), " ")
        .replace(Regex("(?<=[$cjk$cjkPunct]) +(?=[$cjk$cjkPunct])"), "")
        .replace(Regex(" +(?=[$cjkPunct])"), "")
        .replace(Regex("(?<=[$cjkPunct]) +"), "")
        .replace(Regex("\\s*\\n\\s*"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()
}
