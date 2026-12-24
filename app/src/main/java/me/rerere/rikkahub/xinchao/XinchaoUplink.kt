package me.rerere.rikkahub.xinchao

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

object XinchaoUplink {
    private const val TAG = "XinchaoUplink"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    // 源码 examples/tagging 的节流状态：只存发送时间戳，不落正文
    private val sentAtMs = mutableListOf<Long>()

    /**
     * 自动回传，照动态桥源码 examples/tagging 实现：
     * 每轮聊完把"她说：…\n他回：…"发到 /v1/conversation-event，
     * 类型和语气由心潮服务端判，正文判完即删。
     * 节流三道闸与源码一致：隔 45 分钟回来第一句永远发；
     * 两次至少隔 8 分钟；每小时最多 4 次；她那句超过 45 分钟前说的不标；
     * 以「【」开头的桥递消息不标。
     */
    fun sendConversationEvent(
        userMessage: String,
        aiReply: String,
        thinking: String = "",
        sessionId: String? = null,
        userAtMs: Long? = null,
        prevUserAtMs: Long? = null
    ) {
        if (!XinchaoConfig.enabled) return
        val user = userMessage.trim()
        val reply = aiReply.trim()
        if (user.isEmpty() || reply.isEmpty() || user.startsWith("\u3010")) return
        val now = System.currentTimeMillis()
        if (userAtMs != null && now - userAtMs > 45 * 60_000L) return
        synchronized(sentAtMs) {
            sentAtMs.removeAll { now - it >= 3600_000L }
            val arrival = userAtMs != null && prevUserAtMs != null &&
                userAtMs - prevUserAtMs >= 45 * 60_000L
            if (!arrival) {
                if (sentAtMs.isNotEmpty() && now - sentAtMs.last() < 8 * 60_000L) return
                if (sentAtMs.size >= 4) return
            }
            sentAtMs.add(now)
        }
        val exchange = "\u5979\u8BF4\uFF1A${user.take(600)}\n\u4ED6\u56DE\uFF1A${reply.take(900)}"
        val body = JSONObject().apply {
            put("event_id", "tag-${now / 1000}-${UUID.randomUUID().toString().take(8)}")
            put("exchange", exchange)
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
        }
        postAsync(XinchaoConfig.url(XinchaoConfig.PATH_CONVERSATION_EVENT), XinchaoConfig.CONVERSATION_TOKEN, body)
    }

    fun sendProactiveEvent(signalText: String, aiReply: String, sessionId: String? = null) {
        if (!XinchaoConfig.enabled) return
        val exchange = buildString {
            if (signalText.isNotBlank()) append("心潮信号：").append(signalText.take(600))
            if (aiReply.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append("他回：").append(aiReply.take(600))
            }
        }
        val body = JSONObject().apply {
            put("event_id", "elian-proactive-${UUID.randomUUID().toString().take(12)}")
            put("exchange", exchange)
            put("recent", signalText.take(200))
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
        }
        postAsync(XinchaoConfig.url(XinchaoConfig.PATH_CONVERSATION_EVENT), XinchaoConfig.CONVERSATION_TOKEN, body)
    }

    fun sendHeartbeat(sessionId: String? = null) {
        if (!XinchaoConfig.enabled) return
        val body = JSONObject().apply {
            put("event_id", "elian-hb-${System.currentTimeMillis()}")
            if (!sessionId.isNullOrBlank()) put("session_id", sessionId)
        }
        postAsync(XinchaoConfig.url(XinchaoConfig.PATH_HEARTBEAT), XinchaoConfig.CONVERSATION_TOKEN, body)
    }

    fun sendPhoneActivity(appName: String, packageName: String, durationMinutes: Int) {
        if (!XinchaoConfig.enabled) return
        val body = JSONObject().apply {
            put("app_name", appName)
            put("package_name", packageName)
            put("duration_minutes", durationMinutes)
        }
        postAsync(XinchaoConfig.url(XinchaoConfig.PATH_PHONE_ACTIVITY), XinchaoConfig.PHONE_TOKEN, body)
    }

    private fun postAsync(url: String, token: String, json: JSONObject) {
        scope.launch {
            try {
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $token")
                    .post(json.toString().toRequestBody(JSON_TYPE))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) { Log.d(TAG, "POST $url -> ${response.code}"); if (url.contains("conversation-event")) {
                        XinchaoStatus.uplink()
                        // 服务端标注异步结算情绪：隔几秒拉两次，让标签跟上变化，
                        // 不等聊天页轮询（节流本身照源码不动）
                        XinchaoInjector.refreshLabelAsync(delayMs = 3_000)
                        XinchaoInjector.refreshLabelAsync(delayMs = 10_000)
                    } }
                    else Log.w(TAG, "POST $url -> ${response.code}: ${response.body?.string()?.take(200)}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 不只 IOException：baseUrl 配错时 url() 抛 IllegalArgumentException，
                // 在 SupervisorJob 里没人接会直接崩掉整个应用
                Log.e(TAG, "POST $url failed: ${e.message}")
            }
        }
    }

    fun shutdown() { scope.cancel() }
}
