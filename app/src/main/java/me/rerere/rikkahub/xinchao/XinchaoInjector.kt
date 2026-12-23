package me.rerere.rikkahub.xinchao

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

object XinchaoInjector {
    private const val TAG = "XinchaoInjector"
    private val pendingSignals = ConcurrentLinkedQueue<XinchaoBridge.BridgeSignal>()
    @Volatile private var registered = false

    // ChatService sets this callback to trigger proactive reply.
    // Returns true if signal was handled (don't queue), false to queue for next generation.
    var onSignalForChat: ((String) -> Boolean)? = null
    @Volatile var lastActiveConversationId: Uuid? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun register() {
        if (registered) return
        registered = true
        XinchaoService.signalListeners.add { signal ->
            Log.d(TAG, "Signal received: [${signal.reason}] ${signal.message.take(40)}")
            // Single-path: try callback first, only queue if callback didn't handle it
            val callback = onSignalForChat
            val handled = if (callback != null && signal.message.isNotBlank()) {
                try {
                    callback(signal.render())
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to push signal to chat: ${e.message}")
                    false
                }
            } else false

            if (handled) {
                Log.d(TAG, "Signal handled by triggerSystemReply, not queuing")
            } else {
                pendingSignals.offer(signal)
                // 没人消费时别无限攒：只留最近 10 条，旧信号过期注入反而误导
                while (pendingSignals.size > 10) pendingSignals.poll()
                Log.d(TAG, "Signal queued for next generation")
            }
            // 已处理或已排队都算正确会话接受，桥才可以严格 ACK（照源码 runner.js）
            true
        }
        Log.d(TAG, "Registered as signal listener")
    }

    /**
     * Fetch full context envelope from /v1/context (the "now block").
     * Contains drives, emotion, dreams, handoff notes.
     * Called synchronously before each AI generation.
     */
    fun fetchContext(): String {
        if (!XinchaoConfig.enabled) return ""
        try {
            val sessionId = lastActiveConversationId?.toString() ?: "elian-default"
            val url = XinchaoConfig.url(XinchaoConfig.PATH_CONTEXT) + "?session_id=$sessionId&mode=turn"
            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer ${XinchaoConfig.CONVERSATION_TOKEN}")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "fetchContext failed: ${response.code}")
                    return ""
                }
                val body = response.body?.string() ?: ""
                val json = JSONObject(body)
                val ctx = json.optString("additionalContext", "")
                if (ctx.isNotBlank()) {
                    Log.d(TAG, "Context fetched: ${ctx.take(80)}...")
                    // 标题下动态标签：此刻：想她（涌）、牵挂（涨）、分享欲（平）；情绪 平静
                    val drivesPart = ctx.substringAfter("当前驱力：", "").substringBefore("\n")
                    if (drivesPart.isNotBlank()) {
                        val items = drivesPart.split("；").mapNotNull { seg ->
                            val name = seg.substringBefore("=").split("、").first().substringBefore("：").trim()
                            val v = seg.substringAfter("=", "").trim().toDoubleOrNull()
                            if (name.isBlank() || v == null) null else {
                                val tier = when { v >= 0.8 -> "涌"; v >= 0.6 -> "涨"; v >= 0.4 -> "平"; v >= 0.2 -> "落"; else -> "静" }
                                name + "（" + tier + "）"
                            }
                        }.take(3)
                        val emo = Regex("此刻情绪[：:]\\s*([^（(，,]+)").find(ctx)?.groupValues?.get(1)?.trim() ?: ""
                        if (items.isNotEmpty()) XinchaoStatus.label("此刻：" + items.joinToString("、") + (if (emo.isNotBlank()) "；情绪 " + emo else ""))
                    }
                }
                return ctx
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchContext error: ${e.message}")
            return ""
        }
    }

    /**
     * Drain pending signals + fetch context envelope.
     * Injected into conversationSystemPrompt before each generateText.
     */
    fun consumePendingSignals(): String {
        val sb = StringBuilder()
        // 1. Fetch the "now block" from xinchao
        val context = fetchContext()
        if (context.isNotBlank()) {
            sb.append("\n").append(context).append("\n")
        }
        // 2. Drain any bridge signals that arrived
        val signals = mutableListOf<XinchaoBridge.BridgeSignal>()
        while (true) {
            val s = pendingSignals.poll() ?: break
            signals.add(s)
        }
        if (signals.isNotEmpty()) {
            for (s in signals) {
                sb.append("\n").append(s.render()).append("\n")
            }
            Log.d(TAG, "Injecting ${signals.size} signal(s)")
        }
        return sb.toString()
    }
}
