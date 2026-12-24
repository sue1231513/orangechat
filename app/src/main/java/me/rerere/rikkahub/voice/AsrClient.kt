package me.rerere.rikkahub.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 阿里云百炼实时 ASR，模型名和地址都由用户在设置页自由填写，这里不限制模型。
 *
 * 百炼有两套 WebSocket 协议，按地址/模型自动选：
 * 1. inference 协议（qwen-audio-*-asr-flash-streaming、fun-asr-realtime、
 *    paraformer-realtime-v2 等）：连 .../api-ws/v1/inference，发 run-task，
 *    等 task-started 后推二进制 PCM 帧，收 result-generated
 *    （payload.output.sentence，sentence_end=true 是整句定稿），
 *    挂断发 finish-task。官方文档：
 *    https://docs.bailian.console.aliyun.com/en/model-studio/qwen-audio-asr-streaming-server-events
 * 2. realtime 协议（qwen3-asr-flash-realtime）：连 .../api-ws/v1/realtime?model=...，
 *    发 session.update，音频 base64 走 input_audio_buffer.append，
 *    收 conversation.item.input_audio_transcription.completed/.delta。
 *
 * 地址留空时用她业务空间的北京域名拼默认路径；填了保留域名，
 * 但路径段（/inference 与 /realtime）按模型协议自动改写对齐。
 * 鉴权都是握手头 Authorization: Bearer <钥匙>。
 */
class AsrClient(
    private val context: Context? = null,
    private val apiKey: String,
    model: String = DEFAULT_MODEL,
    wsUrl: String = "",
    private val vadThreshold: Float = 0.5f,
    private val silenceDurationMs: Int = 800
) {
    companion object {
        private const val TAG = "AsrClient"
        const val DEFAULT_MODEL = "qwen-audio-3.1-asr-flash-streaming"
        // 她业务空间的北京接入域名（原 qwen3 地址就是这个域名）
        private const val DEFAULT_HOST = "wss://ws-j0d35q9jai174ox1.cn-beijing.maas.aliyuncs.com"
    }

    val model: String = model.trim().ifBlank { DEFAULT_MODEL }

    // 协议由模型决定，地址只决定域名：设置页预填的是 inference 地址，
    // 用户把模型改成 qwen3-asr-flash-realtime 时若原样用预填地址，就会拿
    // realtime 的 session.update 去连 inference 端点，服务端报
    // Missing required parameter 'header.action' 并反复重连（2026-12-23 实测）。
    // 已知 inference 模型同理不能连 /realtime；未知模型才按地址判断。
    // 大小写不敏感：设置页手填 Qwen3-ASR 之类也要认
    /** realtime 协议可 clear 已推音频；inference 已推的半句只能等定稿后丢弃。 */
    val isRealtimeProtocol: Boolean get() = useRealtimeProtocol

    private val useRealtimeProtocol: Boolean = run {
        val m = this.model.lowercase()
        when {
            m.startsWith("qwen3-asr") -> true
            m.startsWith("qwen-audio") || m.startsWith("fun-asr") ||
                m.startsWith("paraformer") -> false
            else -> wsUrl.lowercase().contains("/realtime")
        }
    }

    private val wsUrl: String = run {
        val filled = wsUrl.trim()
        if (filled.isEmpty()) {
            if (useRealtimeProtocol) "$DEFAULT_HOST/api-ws/v1/realtime?model=${this.model}"
            else "$DEFAULT_HOST/api-ws/v1/inference"
        } else {
            // 地址路径和协议对不上就改写路径段，域名/业务空间保留用户填的；
            // 已有的 model= 参数先去掉，realtime 再按当前模型补上，免得模型对不上
            val noModel = filled
                .replace(Regex("([?&])model=[^&]*&?"), "$1")
                .trimEnd('?', '&')
            val fixed = if (useRealtimeProtocol) {
                noModel.replace("/inference", "/realtime")
            } else {
                noModel.replace("/realtime", "/inference")
            }
            if (useRealtimeProtocol) {
                fixed + (if (fixed.contains("?")) "&" else "?") + "model=" + this.model
            } else fixed
        }
    }

    sealed class AsrEvent {
        data class Transcript(val text: String) : AsrEvent()
        data class Partial(val text: String) : AsrEvent()
        object Connected : AsrEvent()
        data class Closed(val reason: String) : AsrEvent()
        data class Error(val message: String) : AsrEvent()
    }

    private var debugId = 9800
    private fun debugNotify(title: String, msg: String) {
        val ctx = context ?: return
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel("asr_debug", "ASR Debug", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            nm.notify(debugId++, NotificationCompat.Builder(ctx, "asr_debug")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setPriority(NotificationCompat.PRIORITY_HIGH).build())
        } catch (e: Exception) { Log.e(TAG, "debugNotify: " + e.message) }
    }

    private val _events = MutableSharedFlow<AsrEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<AsrEvent> = _events
    @Volatile private var ws: WebSocket? = null
    @Volatile var isConnected = false
        private set
    @Volatile private var sessionConfigured = false
    @Volatile private var taskId: String = ""
    private var lastFinalSentenceId = -1
    // 连接代次：disconnect/重连后旧 socket 的迟到回调靠它识别并忽略，
    // 免得旧 onClosed 把新连接状态清掉、或挂断后又冒出 Closed 触发重连
    @Volatile private var connectionGeneration = 0
    @Volatile private var connecting = false
    // task-started 前先到的音频攒着，任务一开就补发，免得丢开头几个字
    private val pendingAudio = ArrayDeque<ByteArray>()
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    fun connect() {
        // connecting 也要挡：握手完成前 isConnected 还是 false，
        // 不挡会连出两条 socket，旧的那条没人关、事件还重复
        if (isConnected || connecting) return
        val request = try {
            Request.Builder().url(wsUrl).header("Authorization", "Bearer $apiKey")
                .apply { if (useRealtimeProtocol) header("OpenAI-Beta", "realtime=v1") }.build()
        } catch (e: Exception) {
            // 地址是设置页手填的，填错格式不能崩，要报成 Error 事件
            _events.tryEmit(AsrEvent.Error("ASR 地址不对：${e.message}"))
            return
        }
        connecting = true
        val generation = ++connectionGeneration
        ws = try {
            client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (generation != connectionGeneration) return
                    connecting = false
                    isConnected = true; sessionConfigured = false; lastFinalSentenceId = -1
                    if (useRealtimeProtocol) sendSessionUpdate(webSocket) else sendRunTask(webSocket)
                    _events.tryEmit(AsrEvent.Connected)
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (generation != connectionGeneration) return
                    handleMessage(text)
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (generation != connectionGeneration) return
                    connecting = false; isConnected = false; sessionConfigured = false
                    _events.tryEmit(AsrEvent.Closed(reason))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (generation != connectionGeneration) return
                    connecting = false; isConnected = false; sessionConfigured = false
                    _events.tryEmit(AsrEvent.Error(t.message ?: "WebSocket failed"))
                }
            })
        } catch (e: Exception) {
            connecting = false
            _events.tryEmit(AsrEvent.Error("ASR 连接失败：${e.message}"))
            null
        }
    }

    fun disconnect() {
        // inference 协议挂断前发 finish-task，让服务端把最后一句定稿发回来
        if (!useRealtimeProtocol && isConnected && taskId.isNotEmpty()) {
            ws?.send(JSONObject().apply {
                put("header", JSONObject().apply {
                    put("action", "finish-task"); put("task_id", taskId); put("streaming", "duplex")
                })
                put("payload", JSONObject().apply { put("input", JSONObject()) })
            }.toString())
        }
        connectionGeneration++ // 旧 socket 之后迟到的回调全部忽略
        connecting = false
        ws?.close(1000, "Client disconnect"); ws = null; isConnected = false; sessionConfigured = false
        synchronized(pendingAudio) { pendingAudio.clear() }
    }

    /** 静音丢弃半句用：断旧任务（定稿被连接代次忽略）并立刻连新任务。 */
    fun restartSession() {
        disconnect()
        connect()
    }

    /** 彻底释放（挂断后不再复用这个实例时调）：断开并关掉 OkHttp 的线程池/连接池。 */
    fun release() {
        disconnect()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private var pushCount = 0
    fun pushAudio(pcm16: ShortArray) {
        // 重连握手期间先攒着（pendingAudio 上限约 2 秒），连好补发，
        // 免得静音后快速解除静音、开口第一句被丢掉
        if (!isConnected && !connecting) return
        pushCount++
        if (pushCount % 50 == 1) {
            debugNotify("ASR push", "audio chunk #" + pushCount + " (" + pcm16.size + " samples) model=" + model)
        }
        val bytes = ByteArray(pcm16.size * 2)
        for (i in pcm16.indices) {
            bytes[i * 2] = (pcm16[i].toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = (pcm16[i].toInt() shr 8 and 0xFF).toByte()
        }
        // 判断+排队/发送和 flushPendingAudio 用同一把锁，
        // 免得任务刚开好时实时帧抢在补发的旧帧前面、音频乱序
        synchronized(pendingAudio) {
            if (!sessionConfigured) {
                // 任务还没开好先攒着（最多约 2 秒），开好补发
                pendingAudio.addLast(bytes)
                while (pendingAudio.size > 100) pendingAudio.removeFirst()
                return
            }
            sendAudioBytes(bytes)
        }
    }

    private fun sendAudioBytes(bytes: ByteArray) {
        val currentWs = ws ?: return
        if (useRealtimeProtocol) {
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            currentWs.send(
                JSONObject().apply { put("type", "input_audio_buffer.append"); put("audio", b64) }.toString()
            )
        } else {
            currentWs.send(bytes.toByteString())
        }
    }

    private fun flushPendingAudio() {
        synchronized(pendingAudio) {
            while (pendingAudio.isNotEmpty()) sendAudioBytes(pendingAudio.removeFirst())
        }
    }

    // inference 协议靠服务端断句（sentence_end），不用 commit/clear；realtime 才发
    fun commitAudioBuffer() {
        if (!isConnected || !useRealtimeProtocol) return
        ws?.send(JSONObject().apply { put("type", "input_audio_buffer.commit") }.toString())
    }

    fun clearAudioBuffer() {
        if (!isConnected || !useRealtimeProtocol) return
        ws?.send(JSONObject().apply { put("type", "input_audio_buffer.clear") }.toString())
    }

    private fun sendRunTask(webSocket: WebSocket) {
        taskId = UUID.randomUUID().toString()
        val msg = JSONObject().apply {
            put("header", JSONObject().apply {
                put("action", "run-task"); put("task_id", taskId); put("streaming", "duplex")
            })
            put("payload", JSONObject().apply {
                put("task_group", "audio"); put("task", "asr"); put("function", "recognition")
                put("model", model)
                put("parameters", JSONObject().apply {
                    put("format", "pcm"); put("sample_rate", 16000)
                })
                put("input", JSONObject())
            })
        }
        val sent = webSocket.send(msg.toString())
        debugNotify("ASR run-task", "model=" + model + " sent=" + sent)
        if (!sent) _events.tryEmit(AsrEvent.Error("Failed to send run-task"))
        // sessionConfigured 等 task-started 回来再置 true
    }

    private fun sendSessionUpdate(webSocket: WebSocket) {
        val session = JSONObject().apply {
            put("model", model)
            put("modalities", JSONArray().apply { put("text") })
            put("input_audio_format", "pcm")
            put("sample_rate", 16000)
            put("turn_detection", JSONObject().apply {
                put("type", "server_vad")
                // 构造参数此前一直没用上，服务端 VAD 一直是默认阈值/静音时长
                put("threshold", (if (vadThreshold.isFinite()) vadThreshold else 0.5f).coerceIn(0f, 1f).toDouble())
                put("silence_duration_ms", silenceDurationMs.coerceIn(100, 10_000))
            })
        }
        val sent = webSocket.send(
            JSONObject().apply { put("type", "session.update"); put("session", session) }.toString()
        )
        if (sent) {
            sessionConfigured = true
            flushPendingAudio()
            debugNotify("ASR session", "session.update sent OK model=" + model)
        } else {
            _events.tryEmit(AsrEvent.Error("Failed to send session config"))
        }
    }

    private fun handleMessage(text: String) {
        debugNotify("ASR RAW", text.take(500))
        try {
            val json = JSONObject(text)
            if (useRealtimeProtocol) handleRealtimeMessage(json) else handleInferenceMessage(json)
        } catch (e: Exception) { Log.e(TAG, "Parse error: ${e.message}") }
    }

    private fun handleInferenceMessage(json: JSONObject) {
        val header = json.optJSONObject("header") ?: return
        when (header.optString("event", "")) {
            "task-started" -> {
                sessionConfigured = true; flushPendingAudio()
                debugNotify("ASR task", "task-started model=" + model)
            }
            "result-generated" -> {
                val sentence = json.optJSONObject("payload")
                    ?.optJSONObject("output")?.optJSONObject("sentence") ?: return
                if (sentence.optBoolean("heartbeat", false)) return
                val t = sentence.optString("text", "").trim()
                if (t.isEmpty()) return
                if (sentence.optBoolean("sentence_end", false)) {
                    val id = sentence.optInt("sentence_id", -1)
                    // 服务端没给 sentence_id 时 id=-1，和初始值相等，
                    // 若照样去重会把每一句定稿都丢掉；只有真给了 id 才去重
                    if (id >= 0 && id == lastFinalSentenceId) return
                    if (id >= 0) lastFinalSentenceId = id
                    _events.tryEmit(AsrEvent.Transcript(t))
                } else {
                    _events.tryEmit(AsrEvent.Partial(t))
                }
            }
            "task-failed" -> {
                sessionConfigured = false
                val msg = header.optString("error_message", "")
                    .ifBlank { header.optString("error_code", "task-failed") }
                _events.tryEmit(AsrEvent.Error(msg))
            }
            "task-finished" -> { sessionConfigured = false }
            else -> {}
        }
    }

    private fun handleRealtimeMessage(json: JSONObject) {
        when (json.optString("type", "")) {
            "session.created", "session.updated" -> { sessionConfigured = true }
            "conversation.item.input_audio_transcription.completed" -> {
                val t = json.optString("transcript", "").trim()
                    .ifBlank { json.optString("text", "").trim() }
                if (t.isNotEmpty()) _events.tryEmit(AsrEvent.Transcript(t))
            }
            "conversation.item.input_audio_transcription.delta" -> {
                val d = json.optString("delta", "").trim()
                    .ifBlank { json.optString("text", "").trim() }
                if (d.isNotEmpty()) _events.tryEmit(AsrEvent.Partial(d))
            }
            "error" -> {
                val msg = json.optJSONObject("error")?.optString("message", "Unknown") ?: "Unknown"
                _events.tryEmit(AsrEvent.Error(msg))
            }
            else -> {}
        }
    }
}
