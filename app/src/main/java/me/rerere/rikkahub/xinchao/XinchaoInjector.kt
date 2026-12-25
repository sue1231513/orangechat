package me.rerere.rikkahub.xinchao

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object XinchaoInjector {
    private const val TAG = "XinchaoInjector"
    private val pendingSignals = ConcurrentLinkedQueue<Pair<XinchaoBridge.BridgeSignal, Long>>()
    @Volatile private var registered = false

    // ChatService sets this callback to trigger proactive reply.
    // Returns true if signal was handled (don't queue), false to queue for next generation.
    var onSignalForChat: ((String) -> Boolean)? = null
    @Volatile var lastActiveConversationId: Uuid? = null
        private set

    /** 打开窗口/发消息时记下当前窗口并落盘，进程重启后信号仍能找到窗口触发回复。 */
    fun setLastActiveConversationId(id: Uuid) {
        val changed = lastActiveConversationId != id ||
            runCatching { XinchaoConfig.lastActiveConversationId }.getOrNull() != id.toString()
        lastActiveConversationId = id
        // 只在换窗口时落盘（同步写）：每条消息都写没必要，
        // 但换了窗口进程马上被杀时，异步 apply 可能还没刷到磁盘
        if (changed) runCatching { XinchaoConfig.lastActiveConversationId = id.toString() }
    }

    /** 内存里没有就从落盘恢复（进程重启后她还没打开/发过消息的情形）。 */
    fun activeConversationId(): Uuid? {
        lastActiveConversationId?.let { return it }
        val restored = runCatching {
            XinchaoConfig.lastActiveConversationId?.let { Uuid.parse(it) }
        }.getOrNull()
        if (restored != null) lastActiveConversationId = restored
        return restored
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun register() {
        // 原子占位：两个线程同时注册会挂两个监听者，同一信号触发两次
        synchronized(this) {
            if (registered) return
            registered = true
        }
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
                synchronized(pendingSignals) {
                    pendingSignals.offer(signal to System.currentTimeMillis())
                    // 没人消费时别无限攒：只留最近 10 条，旧信号过期注入反而误导
                    while (pendingSignals.size > 10) pendingSignals.poll()
                }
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
    // 并发拉 context（轮询/事件刷新/生成前注入）返回顺序不定：
    // 只让较晚发起的那次改标签，旧响应晚到不能盖掉新标签
    private val fetchSeq = AtomicLong(0)
    private val labelAppliedSeq = AtomicLong(0)

    fun fetchContext(): String {
        if (!XinchaoConfig.enabled) return ""
        val seq = fetchSeq.incrementAndGet()
        lastRefreshAtMs = System.currentTimeMillis()
        try {
            val sessionId = activeConversationId()?.toString() ?: "elian-default"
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
                    // context 拉到的标签一律走 labelFromContext：它不是桥信号，
                    // 不能刷新 30 秒保护期（否则轮询每 15 秒续期，信号的方向
                    // 信息永远退不下去，数值标签也永远接管不了）
                    XinchaoStatus.parseContextLabel(ctx)?.let { parsed ->
                        synchronized(labelAppliedSeq) {
                            if (seq > labelAppliedSeq.get()) {
                                labelAppliedSeq.set(seq)
                                XinchaoStatus.labelFromContext(parsed)
                            }
                        }
                    }
                }
                return ctx
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchContext error: ${e.message}")
            return ""
        }
    }

    private val refreshScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var lastRefreshAtMs = 0L
    @Volatile private var refreshInFlight = false
    @Volatile private var refreshPending = false

    /**
     * 事件驱动刷新标签：桥信号到达、自动回传成功后调用，
     * 不等聊天页轮询。5 秒内合并，避免信号连发时打爆服务端；
     * delayMs 给服务端标注留时间（回传后情绪是异步结算的）。
     */
    fun refreshLabelAsync(delayMs: Long = 0) {
        if (!XinchaoConfig.enabled) return
        refreshScope.launch {
            if (delayMs > 0) delay(delayMs)
            requestRefresh()
        }
    }

    // 被 5 秒合并/正在拉取挡下的刷新不能直接丢：回传后 3 秒那次拉取
    // 若超时未完，10 秒那次被丢掉，结算后的情绪就没人再拉了。
    // 记一个 pending，当前拉取结束（或合并窗口过后）补拉一次
    private fun requestRefresh() {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (refreshInFlight || now - lastRefreshAtMs < 5_000) {
                if (!refreshPending) {
                    refreshPending = true
                    val waitMs = (5_000 - (now - lastRefreshAtMs)).coerceAtLeast(500)
                    refreshScope.launch {
                        delay(waitMs)
                        synchronized(this@XinchaoInjector) { refreshPending = false }
                        requestRefresh()
                    }
                }
                return
            }
            refreshInFlight = true
        }
        try { fetchContext() } finally { refreshInFlight = false }
    }

    /**
     * 窗口刚打开时，把之前因找不到窗口而排队的较新信号取出来补触发回复。
     * 太旧的（超过 1 小时）不补触发，留给下一次生成时注入，避免他
     * 对着几小时前的情绪突然开口。取走的信号由触发轮次带进系统层。
     */
    fun drainFreshPendingSignalText(): String? {
        val now = System.currentTimeMillis()
        val fresh = mutableListOf<XinchaoBridge.BridgeSignal>()
        // 与排队/消费同一把锁：不然取走再放回旧信号的间隙里新信号
        // 插队，队列顺序乱掉；两个窗口同时打开也只会有一边取到
        synchronized(pendingSignals) {
            val keep = mutableListOf<Pair<XinchaoBridge.BridgeSignal, Long>>()
            while (true) {
                val item = pendingSignals.poll() ?: break
                if (now - item.second <= 60 * 60_000L) fresh.add(item.first) else keep.add(item)
            }
            keep.forEach { pendingSignals.offer(it) }
        }
        if (fresh.isEmpty()) return null
        return fresh.joinToString("\n") { it.render() }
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
        synchronized(pendingSignals) {
            while (true) {
                val s = pendingSignals.poll() ?: break
                signals.add(s.first)
            }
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
