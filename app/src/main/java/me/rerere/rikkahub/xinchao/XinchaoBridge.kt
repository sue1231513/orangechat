package me.rerere.rikkahub.xinchao

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 心潮动态桥，照源码 xinchao-runtime-bridge 重写：
 * - protocol.js：协议名、reason 白名单（含放行 self_signal 的实时动态版）、
 *   deliveryId 格式、message 长度上限，全部校验，不合格就拒。
 * - client.js：health 检查、开 SSE 流、取 delivery、严格 ACK、失败回报告。
 * - runner.js：connected 握手后才收 delivery、重复 delivery 忽略、
 *   注入失败重试一次、再失败回报告 retryable_failed、注入成功才 ACK。
 * - sse-parser.js：事件大小上限 65536。
 *
 * [onSignal] 返回 true 表示正确会话已接受（或已排队），这时才 ACK；
 * 返回 false 视为注入失败，走重试与失败回报告，绝不假 ACK。
 */
class XinchaoBridge(private val onSignal: (BridgeSignal) -> Boolean) {

    data class BridgeSignal(
        val deliveryId: String,
        val reason: String,
        val message: String,
    ) {
        /** 照源码 examples/render.mjs 按 reason 渲染。 */
        fun render(): String {
            val text = message.trim()
            if (reason == SELF_SIGNAL_REASON) return "【心潮】$text"
            val label = REASON_LABEL[reason] ?: "消息"
            return "【小屋桥·$label】${text.replace(Regex("\\s+"), " ")}（小屋桥递的，心里有数就行，不用特意回。）"
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // SSE 假死时靠读超时断开重连；服务端心跳正常时不会触发。
        .readTimeout(150, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var running = false
    @Volatile private var sseCall: Call? = null

    fun start() {
        if (running) return
        running = true
        scope.launch { connectLoop() }
    }

    fun stop() {
        running = false
        sseCall?.cancel()
        scope.cancel()
    }

    private suspend fun connectLoop() {
        while (running) {
            try {
                checkHealth()
                openStream()
                throw IOException("bridge stream ended")
            } catch (e: Exception) {
                if (!running) break
                XinchaoStatus.disconnected(e.message ?: "连接断开"); Log.w(TAG, "bridge disconnected: ${e.message}, reconnecting...")
            }
            if (running) delay(XinchaoConfig.SSE_RECONNECT_DELAY_MS)
        }
    }

    private fun auth(request: Request.Builder): Request.Builder =
        request.addHeader("Authorization", "Bearer ${XinchaoConfig.BRIDGE_TOKEN}")

    /** client.js check() */
    private suspend fun checkHealth() = withContext(Dispatchers.IO) {
        val request = auth(Request.Builder().url(XinchaoConfig.url(PATH_HEALTH)))
            .addHeader("Accept", "application/json").get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("bridge health rejected with HTTP ${response.code}")
            }
            val payload = JSONObject(response.body?.string().orEmpty())
            if (payload.optString("protocol") != SERVER_PROTOCOL ||
                payload.optString("status") != "ok"
            ) {
                throw IOException("bridge health returned an incompatible protocol")
            }
        }
    }

    /** client.js openStream() + runner.js runBridge() */
    private suspend fun openStream() {
        val request = auth(Request.Builder().url(XinchaoConfig.url(XinchaoConfig.PATH_BRIDGE_EVENTS)))
            .addHeader("Accept", "text/event-stream").get().build()
        val call = client.newCall(request)
        sseCall = call
        val response = withContext(Dispatchers.IO) { call.execute() }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw IOException("bridge stream rejected with HTTP $code")
        }
        val contentType = response.header("Content-Type").orEmpty()
        if (!contentType.lowercase().startsWith("text/event-stream")) {
            response.close()
            throw IOException("bridge stream did not return text/event-stream")
        }
        var connected = false
        val handled = LinkedHashSet<String>()
        val reader = BufferedReader(
            InputStreamReader(response.body!!.byteStream(), Charsets.UTF_8)
        )
        try {
            val parser = SseParser()
            while (running) {
                val line = withContext(Dispatchers.IO) { reader.readLine() } ?: break
                for (raw in parser.push(line + "\n")) {
                    when (val event = parseStreamEvent(raw)) {
                        is StreamEvent.Ignored ->
                            Log.d(TAG, "ignored stream event ${event.event}")
                        StreamEvent.Connected -> { XinchaoStatus.connected();
                            if (connected) throw IOException("duplicate connected event")
                            connected = true
                            Log.i(TAG, "bridge stream connected")
                        }
                        is StreamEvent.Delivery -> {
                            if (!connected) {
                                throw IOException("delivery received before connected handshake")
                            }
                            if (event.deliveryId in handled) {
                                Log.d(TAG, "ignored duplicate delivery ${event.deliveryId}")
                                continue
                            }
                            val envelope = fetchDelivery(event.deliveryId)
                            try {
                                injectWithBoundedRetry(envelope)
                            } catch (e: Exception) {
                                Log.e(TAG, "delivery remains pending ${event.deliveryId}: ${e.message}")
                                // 回报告失败只记日志，不许把整条 SSE 流带崩重连
                                try { reportFailure(event.deliveryId, "injector_failed") }
                                catch (ackError: Exception) { Log.w(TAG, "reportFailure failed ${event.deliveryId}: ${ackError.message}") }
                                continue
                            }
                            // 先记已处理再 ACK：ACK 失败时本流内不重复注入，
                            // 也不因 ACK 一次失败就断流（服务端重递时靠它自己的 pending 机制）
                            handled.add(event.deliveryId)
                            if (handled.size > 1024) handled.remove(handled.first())
                            try { acknowledge(event.deliveryId) }
                            catch (ackError: Exception) { Log.w(TAG, "ACK failed ${event.deliveryId}: ${ackError.message}") }
                            Log.i(TAG, "delivery acknowledged ${event.deliveryId}")
                        }
                    }
                }
            }
        } finally {
            reader.close()
            response.close()
        }
        if (!connected) throw IOException("bridge stream ended before handshake")
    }

    /** runner.js injectWithBoundedRetry()：最多试两次。 */
    private fun injectWithBoundedRetry(signal: BridgeSignal) {
        var lastError: Exception? = null
        repeat(2) { attempt ->
            try {
                if (!onSignal(signal)) throw IOException("injector did not accept delivery")
                return
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "injector delivery failed ${signal.deliveryId} attempt ${attempt + 1}: ${e.message}")
            }
        }
        throw lastError ?: IOException("injector failed")
    }

    /** client.js fetchDelivery() + protocol.js parseRuntimeEnvelope() */
    private suspend fun fetchDelivery(deliveryId: String): BridgeSignal =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(deliveryId, "UTF-8")
            val request = auth(
                Request.Builder().url("${XinchaoConfig.url(XinchaoConfig.PATH_BRIDGE_ACK)}/$encoded")
            ).addHeader("Accept", "application/json").get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("delivery fetch rejected with HTTP ${response.code}")
                }
                parseRuntimeEnvelope(JSONObject(response.body?.string().orEmpty()), deliveryId)
            }
        }

    /** client.js acknowledge()：严格 ACK，只在注入成功后调用。 */
    private suspend fun acknowledge(deliveryId: String) = ack(deliveryId, "delivered", null)

    /** client.js reportFailure() */
    private suspend fun reportFailure(deliveryId: String, code: String) =
        ack(deliveryId, "retryable_failed", code.take(80))

    private suspend fun ack(deliveryId: String, status: String, code: String?) =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(deliveryId, "UTF-8")
            val body = JSONObject().apply {
                put("status", status)
                if (code != null) put("code", code)
            }.toString().toRequestBody(JSON_TYPE)
            val request = auth(
                Request.Builder()
                    .url("${XinchaoConfig.url(XinchaoConfig.PATH_BRIDGE_ACK)}/$encoded/ack")
            ).post(body).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("delivery ACK rejected with HTTP ${response.code}")
                }
            }
        }

    private sealed interface StreamEvent {
        data object Connected : StreamEvent
        data class Delivery(val deliveryId: String) : StreamEvent
        data class Ignored(val event: String) : StreamEvent
    }

    private data class RawEvent(val event: String, val data: String)

    /** sse-parser.js */
    private class SseParser {
        private var event = "message"
        private val data = mutableListOf<String>()
        private var eventSize = 0

        fun push(chunk: String): List<RawEvent> {
            val output = mutableListOf<RawEvent>()
            for (rawLine in chunk.split("\n").dropLast(1)) {
                val line = rawLine.removeSuffix("\r")
                consumeLine(line)?.let { output.add(it) }
            }
            return output
        }

        private fun consumeLine(line: String): RawEvent? {
            if (line.isEmpty()) return dispatch()
            if (line.startsWith(":")) return null
            val separator = line.indexOf(':')
            val field = if (separator == -1) line else line.substring(0, separator)
            var value = if (separator == -1) "" else line.substring(separator + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            when (field) {
                "event" -> event = value.ifEmpty { "message" }
                "data" -> {
                    eventSize += value.length
                    if (eventSize > MAX_EVENT_BYTES) throw IOException("SSE event exceeds limit")
                    data.add(value)
                }
            }
            return null
        }

        private fun dispatch(): RawEvent? {
            if (data.isEmpty()) {
                event = "message"
                return null
            }
            val result = RawEvent(event, data.joinToString("\n"))
            event = "message"
            data.clear()
            eventSize = 0
            return result
        }
    }

    companion object {
        private const val TAG = "XinchaoBridge"
        private const val PATH_HEALTH = "/bridge/v1/health"
        private const val STREAM_PROTOCOL = "xinchao-bridge-stream/1"
        private const val RUNTIME_PROTOCOL = "xinchao-runtime-wake/1"
        private const val SERVER_PROTOCOL = "xinchao-bridge-server/1"
        private const val MAX_REASON_LENGTH = 128
        private const val MAX_MESSAGE_LENGTH = 4096
        private const val MAX_EVENT_BYTES = 65536
        private const val SELF_SIGNAL_REASON = "self_signal"
        private val USER_INTERACTION_REASONS = setOf(
            "user_interaction", "user_note", "scheduled_interaction", "user_feedback",
        )
        private val REASON_LABEL = mapOf(
            "user_interaction" to "互动",
            "user_note" to "留话",
            "scheduled_interaction" to "预约",
            "user_feedback" to "反馈",
        )
        private val DELIVERY_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{5,159}$")
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        /** protocol.js parseStreamEvent() */
        private fun parseStreamEvent(raw: RawEvent): StreamEvent {
            if (raw.event != "connected" && raw.event != "delivery") {
                return StreamEvent.Ignored(raw.event)
            }
            val payload = try {
                JSONObject(raw.data)
            } catch (e: Exception) {
                throw IOException("invalid JSON for ${raw.event}")
            }
            if (payload.optString("protocol") != STREAM_PROTOCOL) {
                throw IOException("unsupported stream protocol")
            }
            if (raw.event == "connected") return StreamEvent.Connected
            val deliveryId = payload.optString("deliveryId")
            if (!DELIVERY_ID.matches(deliveryId)) throw IOException("invalid deliveryId")
            return StreamEvent.Delivery(deliveryId)
        }

        /**
         * protocol.js parseRuntimeEnvelope()。
         * 实时动态版：放行 self_signal（源码里对应
         * XINCHAO_BRIDGE_ACCEPT_SELF_SIGNALS=true）。
         */
        private fun parseRuntimeEnvelope(value: JSONObject, expectedDeliveryId: String): BridgeSignal {
            if (value.optString("protocol") != RUNTIME_PROTOCOL) {
                throw IOException("unsupported runtime envelope protocol")
            }
            val deliveryId = value.optString("deliveryId")
            if (!DELIVERY_ID.matches(deliveryId)) {
                throw IOException("invalid runtime deliveryId")
            }
            if (deliveryId != expectedDeliveryId) {
                throw IOException("runtime envelope deliveryId mismatch")
            }
            val reason = value.optString("reason")
            if (reason.isBlank() || reason != reason.trim() || reason.length > MAX_REASON_LENGTH) {
                throw IOException("invalid runtime reason")
            }
            if (reason !in USER_INTERACTION_REASONS && reason != SELF_SIGNAL_REASON) {
                throw IOException("runtime bridge accepts user-originated interactions only")
            }
            val message = value.optString("message")
            if (message.isBlank() || message.length > MAX_MESSAGE_LENGTH) {
                throw IOException("invalid runtime message")
            }
            return BridgeSignal(deliveryId = deliveryId, reason = reason, message = message)
        }
    }
}
