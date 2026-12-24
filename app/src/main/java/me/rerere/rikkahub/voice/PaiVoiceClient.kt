package me.rerere.rikkahub.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

private const val TAG = "PaiVoiceClient"

/**
 * PaiVoice 实时通话客户端（Android 版），协议对照源码：
 * - packages/web-client/voice-call.js（浏览器客户端的行为基准）
 * - packages/realtime-core/server.py（服务端真正处理的消息）
 *
 * 协议要点：
 * 1. 一条 WebSocket 承载全部：二进制帧 = 上行 PCM16 小端、16kHz、单声道；
 *    文本帧 = JSON 控制消息。
 * 2. 连上后先发 {type:"start", video, sample_rate:16000[, token], providers:{...}}；
 *    服务端回 {type:"state", call_session_id, mode:"listening"}。
 *    providers.asr/tts 是通话设置页里配的；providers.chat 由调用方传入
 *    当前聊天窗口的模型配置，start.context 带当前窗口最近对话，通话延续
 *    同一个窗口聊。后端逐字段读 providers，空值回退 env。
 *    密钥只随这条 start 发给自己的 PaiVoice 服务器，不发第三方、不打日志。
 *    注意：start 里的 video 字段服务端并不处理，视频开关必须再单独发
 *    {type:"video", on:true}，否则服务端 call.video 一直是 false、帧会被丢掉
 *    （浏览器客户端只在通话中开摄像头时才发这条，初始开视频时是个坑，这里补上）。
 * 3. 服务端只在收到 speech_start 之后才收集二进制音频（call.active），
 *    speech_end 时把整段 PCM 交给 ASR。所以本地必须做 VAD：
 *    开口发 {type:"speech_start", barge}，说完发 {type:"speech_end"}。
 *    浏览器端是持续推流、靠服务端丢弃；这里为了不丢第一个字，
 *    保留约 0.5 秒预滚缓冲，speech_start 后先补发缓冲再推实时音频。
 * 4. 下行都是 JSON：state / transcript / reply_text / audio /
 *    audio_sentence_end / generation_end / interrupted / nothing_heard /
 *    observation / video / video_mode / error。
 *    audio 的 data 是 base64 音频块（服务端 TTS 给什么格式就是什么格式，
 *    开源版 ElevenLabs 是 MP3），按 generation_id 分组攒齐，
 *    audio_sentence_end 或 generation_end 时拼成整句解码播放；
 *    kind:"ack" 的短提示音在空闲时立即播。旧 generation 的音频直接丢。
 * 5. 打断：对方正在播正式回复、用户持续开口超过 VAD 的 bargeInMs 时，
 *    本地立刻停播并先发 {type:"interrupt", turn_id:"new"} 再发 speech_start。
 * 6. 视频：{type:"video", on} 开关、{type:"video_mode", mode:"live"|"companion"}、
 *    {type:"frame", data: base64 JPEG, ts} 抽帧（实时 5 秒一帧、陪伴 20 秒一帧，
 *    节奏由调用方控制，这里只提供 sendFrame）。
 * 7. 挂断发 {type:"hangup"} 再关连接；不用麦克风时可发 {type:"text", text}。
 */
class PaiVoiceClient(
    private val config: PaiVoiceConfig,
    private val listener: Listener,
    // 当前聊天窗口的模型配置（providers.chat），由 VoiceCallService 按窗口解析后传入
    private val chatProvider: JSONObject? = null,
    // 当前聊天窗口最近对话（start.context），让通话延续这个窗口聊
    private val callContext: JSONObject? = null,
) {
    interface Listener {
        /** mode: listening / thinking / speaking（与浏览器端 state 事件一致） */
        fun onState(mode: String, callSessionId: String?) {}
        fun onTranscript(text: String) {}
        fun onReplyText(text: String, generationId: Long) {}
        /** 一轮回复完整结束（字幕可在此写回聊天窗口） */
        fun onGenerationEnd(generationId: Long) {}
        /** 画面描述，界面可选择显示或不显示 */
        fun onObservation(text: String) {}
        fun onNothingHeard() {}
        fun onError(message: String) {}
        /** 连接断开（主动 hangup 不回调） */
        fun onClosed(reason: String) {}
        fun onPlayingChanged(playing: Boolean) {}
        /** 麦克风电平 0~1，供波形/光球动画 */
        fun onLevel(rms: Float) {}
    }

    /** 通话录音分流：麦克风 PCM16 16k 单声道每块回调一次（采集线程，勿阻塞）。 */
    @Volatile var onMicPcm: ((ShortArray) -> Unit)? = null

    // hangup 会 cancel 掉 scope，同一实例再次 start 时要重建，否则采集/播放协程全是死的
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vad = VadDetector()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var closedByUser = false
    @Volatile private var muted = false
    @Volatile private var mode = "idle" // idle | listening | thinking | speaking
    @Volatile private var playing = false
    @Volatile private var speaking = false // 用户正在说话（已发 speech_start 未发 speech_end）
    @Volatile private var generationId: Long = -1
    private var callSessionId: String? = null
    // 接通后要立刻触发后端先开口的静默 text：等 start 发完再发，
    // 不能抢在 start 前面被服务端当成无会话消息丢掉。
    @Volatile private var pendingInitialText: String? = null

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var captureJob: Job? = null
    // 静音与采集/speech_start/end 同一把锁：不让 speech_end 抢在
    // 静音清缓冲之后发出，把说到一半的半句送去转写
    private val muteLock = Any()

    // 预滚缓冲：没开口时留最近几块，开口瞬间补发，避免吞掉第一个字。
    // 采集线程写、静音/挂断在别的线程清，ArrayDeque 非线程安全，访问都要 synchronized(preRoll)
    private val preRoll = ArrayDeque<ByteArray>()

    // 说话中攒帧发送的缓冲（约 60ms 一帧）；speech_end 前必须先把尾巴发出去，
    // 否则服务端先收到 speech_end、最后几十毫秒音频被丢掉，尾字会被截断
    private val pendingSend = ByteArrayOutputStream()

    // 下行音频：按 generation 攒块，整句到齐再解码入播放队列
    private val pendingAudio = mutableMapOf<Long, MutableList<ByteArray>>()
    private val playQueue = ConcurrentLinkedQueue<PlayItem>()
    private val playbackEpoch = AtomicInteger(0)
    private var playJob: Job? = null
    private val playLock = Any()
    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackChannels = 0

    private data class PlayItem(val data: ByteArray, val generationId: Long, val isAck: Boolean, val epoch: Int)
    private data class DecodedPcm(val data: ByteArray, val sampleRate: Int, val channels: Int)

    // ------------------------------------------------------------------ 连接

    /**
     * 开始通话。initialVideo=true 时连上后立刻打开视频通道（帧由调用方 sendFrame）。
     * 麦克风权限需调用方先拿到，这里拿不到录音会通过 onError 报出来。
     */
    fun start(initialVideo: Boolean = false) {
        if (webSocket != null) return // 已在通话中，重复 start 会漏掉旧 socket/采集
        closedByUser = false
        if (scope.coroutineContext[Job]?.isActive != true) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        // 复用同一实例开新通话时清掉上一通的状态，免得 generation 对不上把音频全丢
        generationId = -1
        callSessionId = null
        pendingInitialText = null
        mode = "idle"
        speaking = false
        synchronized(pendingAudio) { pendingAudio.clear() }
        synchronized(preRoll) { preRoll.clear() }
        synchronized(pendingSend) { pendingSend.reset() }
        stopPlayback()
        val url = config.url.trim()
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            listener.onError("PaiVoice 地址不对：要以 ws:// 或 wss:// 开头")
            return
        }
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            listener.onError("PaiVoice 地址不对：${e.message}")
            return
        }
        webSocket = try {
            buildHttpClient().newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    Log.i(TAG, "已连上 PaiVoice")
                    // 协议：先 start（token 只在这里带，服务端 PAIVOICE_TOKEN 校验的就是它）
                    sendJson(JSONObject().apply {
                        put("type", "start")
                        put("video", initialVideo)
                        put("sample_rate", SAMPLE_RATE)
                        if (config.token.isNotBlank()) put("token", config.token)
                        put("providers", providersJson())
                        callContext?.let { put("context", it) }
                    })
                    if (initialVideo) {
                        // 服务端不看 start.video，必须单独发 video 开关（见类注释第 2 条）
                        sendJson(JSONObject().put("type", "video").put("on", true))
                    }
                    val initialText = pendingInitialText
                    pendingInitialText = null
                    if (!initialText.isNullOrBlank()) {
                        sendJson(JSONObject().put("type", "text").put("text", initialText))
                        setMode("thinking")
                    } else {
                        setMode("listening")
                    }
                    startCapture()
                }

                override fun onMessage(ws: WebSocket, text: String) = onServerMessage(text)

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    // 旧连接的迟到回调不能动新通话的采集/播放
                    if (ws !== webSocket) return
                    webSocket = null
                    pendingInitialText = null
                    Log.w(TAG, "连接失败: ${t.message}")
                    releaseCapture()
                    stopPlayback()
                    releaseTrack()
                    if (!closedByUser) {
                        setMode("idle")
                        listener.onClosed(t.message ?: "连不上通话服务")
                    }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (ws !== webSocket) return
                    webSocket = null
                    pendingInitialText = null
                    releaseCapture()
                    stopPlayback()
                    releaseTrack()
                    if (!closedByUser) {
                        setMode("idle")
                        listener.onClosed(reason.ifBlank { "连接已断开（$code）" })
                    }
                }
            })
        } catch (e: Exception) {
            listener.onError("PaiVoice 连接失败：${e.message}")
            null
        }
    }

    /** 挂断：先发 hangup 让服务端清掉最新帧等状态，再关连接、放麦克风。 */
    fun hangup() {
        closedByUser = true
        pendingInitialText = null
        sendJson(JSONObject().put("type", "hangup"))
        try {
            webSocket?.close(1000, "hangup")
        } catch (_: Exception) {
        }
        webSocket = null
        releaseCapture()
        stopPlayback()
        releaseTrack()
        setMode("idle")
        scope.cancel()
    }

    // ------------------------------------------------------------------ 对外控制

    /**
     * 静音 = 麦克风彻底停录（楠楠 2026-12-24 定版）：
     * AudioRecord stop+release，不读、不喂 VAD、不推流、不进通话录音、
     * 电平归零、她的声音不能打断播放。说到一半静音：这半句丢弃——
     * 不发尾音、不发 speech_end（服务端下一次 speech_start 会清掉
     * 已收的半段，见 server.py begin_turn），不触发转写/回复。
     * 解除静音重建采集，预滚从零攒，没有旧缓冲。打字（sendText）、
     * 对方播放不受影响；查岗计时在 Service 侧照旧。
     */
    /** 返回是否成功：解除静音重建采集失败时保持静音，不假装已开麦。 */
    fun setMuted(yes: Boolean): Boolean = synchronized(muteLock) {
        muted = yes
        if (yes) {
            speaking = false
            vad.reset()
            synchronized(preRoll) { preRoll.clear() }
            synchronized(pendingSend) { pendingSend.reset() }
            releaseCaptureLocked()
            // 不强改 mode：他思考/说话中静音不能把状态打回 listening
            listener.onLevel(0f)
            Log.d(TAG, "静音：麦克风已停录")
            true
        } else {
            vad.reset()
            synchronized(preRoll) { preRoll.clear() }
            synchronized(pendingSend) { pendingSend.reset() }
            val ok = if (webSocket != null && !closedByUser) startCaptureLocked() else true
            if (!ok) {
                muted = true
                listener.onLevel(0f)
            }
            Log.d(TAG, "解除静音：麦克风恢复采集 ok=" + ok)
            ok
        }
    }

    /**
     * 接通首句触发：连接还没 open 时先攒着，start 发完立刻补发；
     * 已经连上则直接发。只用于后台静默触发，不记用户字幕。
     */
    fun sendTextAfterStart(text: String) {
        if (text.isBlank()) return
        if (mode == "listening" || mode == "thinking" || mode == "speaking") {
            sendText(text)
        } else {
            pendingInitialText = text
        }
    }

    /** 不用麦克风直接发文字（协议 text 消息），会停掉当前播放。 */
    fun sendText(text: String) {
        if (text.isBlank()) return
        stopPlayback()
        sendJson(JSONObject().put("type", "text").put("text", text))
        setMode("thinking")
    }

    fun setVideo(on: Boolean) {
        sendJson(JSONObject().put("type", "video").put("on", on))
    }

    /** companion=true 陪伴模式（20 秒一帧、只在离开/回来等时机搭话），false 实时模式。 */
    fun setVideoMode(companion: Boolean) {
        sendJson(
            JSONObject().put("type", "video_mode")
                .put("mode", if (companion) "companion" else "live")
        )
    }

    /** 发一帧画面：JPEG 字节，base64 后走 frame 消息（协议要求 data 不带 data: 前缀）。 */
    fun sendFrame(jpeg: ByteArray) {
        if (jpeg.isEmpty()) return
        sendJson(
            JSONObject().put("type", "frame")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                .put("ts", System.currentTimeMillis())
        )
    }

    // ------------------------------------------------------------------ 采集与 VAD

    private fun startCapture(): Boolean = synchronized(muteLock) { startCaptureLocked() }

    @SuppressLint("MissingPermission")
    private fun startCaptureLocked(): Boolean {
        if (muted) return true // 静音预设：不打开麦克风，解除静音时再建（不算失败）
        if (captureJob?.isActive == true) return true
        vad.reset()
        vad.listener = object : VadDetector.Listener {
            override fun onLevel(rms: Float) = listener.onLevel(if (muted) 0f else rms)
            override fun onSpeechStart(barge: Boolean) = handleSpeechStart(barge)
            override fun onSpeechEnd() = handleSpeechEnd()
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = try {
            AudioRecord(
                // VOICE_COMMUNICATION 自带回声消除/降噪，对应浏览器端 getUserMedia 的 AEC/NS/AGC
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, CHUNK_SAMPLES * 2 * 8),
            )
        } catch (e: Exception) {
            listener.onError("麦克风打不开：${e.message}")
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            listener.onError("麦克风初始化失败，检查录音权限")
            return false
        }
        audioRecord = record
        try {
            record.startRecording()
        } catch (e: Exception) {
            listener.onError("麦克风启动失败：${e.message}")
            releaseCaptureLocked()
            return false
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            listener.onError("麦克风启动失败，检查录音权限")
            releaseCaptureLocked()
            return false
        }

        captureJob = scope.launch {
            val shorts = ShortArray(CHUNK_SAMPLES)
            while (isActive) {
                val read = try {
                    record.read(shorts, 0, CHUNK_SAMPLES)
                } catch (e: Exception) {
                    Log.w(TAG, "录音读取失败: ${e.message}")
                    break
                }
                if (read < 0) {
                    // 静音/快速切换 release 时旧循环 read 返回错误码是预期内的，
                    // 旧循环静默退出，不能误报麦克风失败（新循环已在跑）
                    if (muted || closedByUser || record !== audioRecord) break
                    // 其余负数是真错误（设备被抢等），继续循环只会空转且界面毫无提示
                    Log.w(TAG, "录音读取错误码: $read")
                    listener.onError("麦克风读取失败（$read）")
                    break
                }
                if (read == 0) {
                    delay(10)
                    continue
                }
                val chunk = if (read == CHUNK_SAMPLES) shorts else shorts.copyOf(read)
                // 与 setMuted 同一把锁：静音后尾巴 chunk 不进录音/VAD/推流
                synchronized(muteLock) {
                if (!muted && record === audioRecord) {
                // 通话录音分流（拷贝一份，shorts 会被下一轮复用）
                onMicPcm?.invoke(chunk.copyOf())
                // VAD 永远在听（对方说话时也要听，才能温和打断）；回调里会发 speech_start/end
                vad.isAiPlaying = playing
                vad.aiMode = mode
                vad.onAudioChunk(chunk)
                val bytes = shortsToPcmBytes(chunk)
                if (speaking) {
                    // 攒到约 60ms 再发一帧，和浏览器端 ~64ms 一块的节奏一致
                    synchronized(pendingSend) {
                        pendingSend.write(bytes)
                        if (pendingSend.size() >= SEND_BYTES) {
                            webSocket?.send(pendingSend.toByteArray().toByteString())
                            pendingSend.reset()
                        }
                    }
                } else {
                    // 没开口：只进预滚缓冲，不推流（服务端这时也会把音频丢掉）
                    synchronized(preRoll) {
                        preRoll.addLast(bytes)
                        while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    }
                    synchronized(pendingSend) { pendingSend.reset() }
                }
                }
                }
            }
        }
        return true
    }

    private fun handleSpeechStart(barge: Boolean) = synchronized(muteLock) {
        if (muted) return@synchronized // 静音不发 speech_start、不打断
        speaking = true
        if (barge) {
            // 温和打断：本地先停播，再通知服务端取消当前 generation
            stopPlayback()
            sendJson(JSONObject().put("type", "interrupt").put("turn_id", "new"))
        }
        sendJson(JSONObject().put("type", "speech_start").put("barge", barge))
        // 补发预滚，把开口前的半秒也送过去，免得吞字
        synchronized(preRoll) {
            while (preRoll.isNotEmpty()) {
                webSocket?.send(preRoll.removeFirst().toByteString())
            }
        }
    }

    private fun handleSpeechEnd() = synchronized(muteLock) {
        if (muted) return@synchronized // 静音丢弃半句，不发 speech_end
        speaking = false
        flushPendingSend() // 尾音先于 speech_end 发出，否则尾字被截断
        sendJson(JSONObject().put("type", "speech_end"))
        setMode("thinking")
    }

    private fun flushPendingSend() {
        synchronized(pendingSend) {
            if (pendingSend.size() > 0) {
                webSocket?.send(pendingSend.toByteArray().toByteString())
                pendingSend.reset()
            }
        }
    }

    private fun releaseCapture() = synchronized(muteLock) { releaseCaptureLocked() }

    private fun releaseCaptureLocked() {
        captureJob?.cancel()
        captureJob = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        speaking = false
        synchronized(preRoll) { preRoll.clear() }
        synchronized(pendingSend) { pendingSend.reset() }
    }

    // ------------------------------------------------------------------ 收消息

    private fun onServerMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        when (msg.optString("type")) {
            "state" -> {
                msg.optString("call_session_id").takeIf { it.isNotBlank() }?.let { callSessionId = it }
                val serverMode = msg.optString("mode")
                if (serverMode.isNotBlank()) {
                    // 服务端说 speaking 但本地还没开始播时先显示 thinking，和浏览器端一致
                    setMode(if (serverMode == "speaking" && !playing) "thinking" else serverMode)
                }
            }
            "transcript" -> listener.onTranscript(msg.optString("text"))
            "reply_text" -> {
                val gen = msg.optLong("generation_id", -1)
                if (gen >= 0) generationId = gen
                listener.onReplyText(msg.optString("text"), gen)
            }
            "audio" -> onAudioChunk(msg)
            "audio_sentence_end" -> flushSentence(msg.optLong("generation_id", -1))
            "generation_end" -> {
                val gen = msg.optLong("generation_id", -1)
                flushSentence(gen)
                synchronized(pendingAudio) { pendingAudio.remove(gen) }
                listener.onGenerationEnd(gen)
            }
            "interrupted" -> stopPlayback()
            "nothing_heard" -> {
                listener.onNothingHeard()
                setMode("listening")
            }
            "observation" -> listener.onObservation(
                msg.optString("content").ifBlank { msg.optString("text") }
            )
            "error" -> listener.onError(msg.optString("error", "通话服务出错"))
            // video / video_mode / prosody：状态回执，界面不需要额外处理
            else -> Unit
        }
    }

    private fun onAudioChunk(msg: JSONObject) {
        val data = msg.optString("data")
        if (data.isBlank()) return
        val bytes = try {
            Base64.decode(data, Base64.DEFAULT)
        } catch (_: Exception) {
            return
        }
        val gen = msg.optLong("generation_id", -1)
        if (msg.optString("kind") == "ack") {
            // 短提示音：只在没播正式回复、队列也空时播，不打断人说话
            if (!playing && playQueue.isEmpty()) enqueuePlay(bytes, gen, isAck = true)
            return
        }
        if (gen > generationId) generationId = gen
        if (gen != generationId) return // 旧一轮的音频丢掉
        synchronized(pendingAudio) {
            pendingAudio.getOrPut(gen) { mutableListOf() }.add(bytes)
        }
    }

    private fun flushSentence(gen: Long) {
        val parts = synchronized(pendingAudio) {
            val list = pendingAudio[gen] ?: return
            pendingAudio[gen] = mutableListOf()
            list
        }
        if (parts.isEmpty()) return
        val all = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
        enqueuePlay(all, gen, isAck = false)
    }

    // ------------------------------------------------------------------ 播放

    private fun enqueuePlay(data: ByteArray, gen: Long, isAck: Boolean) {
        playQueue.offer(PlayItem(data, gen, isAck, playbackEpoch.get()))
        ensurePlayLoop()
    }

    private fun ensurePlayLoop() {
        // 启动和退出判定用同一把锁：否则队列刚空、循环正要退出时新音频入队，
        // ensure 看到 playJob 还 active 就不启动，音频会一直卡在队列里没人播
        synchronized(playLock) {
            if (playJob?.isActive == true) return
            playJob = scope.launch {
                while (isActive) {
                    val item = playQueue.poll()
                    if (item == null) {
                        delay(30)
                        val drained = synchronized(playLock) {
                            if (playQueue.isEmpty()) {
                                playJob = null
                                // playing 清理也在锁内做：否则新音频刚入队并开始播，
                                // 旧循环退出时又把 playing 写回 false、模式切回 listening
                                if (playing) {
                                    playing = false
                                    listener.onPlayingChanged(false)
                                    if (mode == "speaking") setMode("listening")
                                }
                                true
                            } else {
                                false
                            }
                        }
                        if (drained) break
                        continue
                    }
                    if (item.epoch != playbackEpoch.get()) continue
                    if (!item.isAck && item.generationId != generationId) continue
                    val pcm = decodeToPcm(item.data) ?: continue
                    if (item.epoch != playbackEpoch.get()) continue
                    playPcm(pcm, item)
                }
            }
        }
    }

    private fun playPcm(pcm: DecodedPcm, item: PlayItem) {
        val track = ensureTrack(pcm.sampleRate, pcm.channels) ?: return
        if (!playing) {
            // 新一段播放前清掉打断时可能残留在 track 缓冲里的旧音频
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
            }
            playing = true
            listener.onPlayingChanged(true)
        }
        if (item.generationId == generationId) setMode("speaking")
        track.play()
        var offset = 0
        while (offset < pcm.data.size) {
            // 打断/挂断后立刻停：epoch 变了或 generation 过期就不再往下写
            if (item.epoch != playbackEpoch.get()) return
            if (!item.isAck && item.generationId != generationId) return
            val len = minOf(4096, pcm.data.size - offset)
            // 非阻塞写：阻塞写在 track 被 pause（打断）且缓冲满时会一直卡住，
            // 播放协程再也退不出来、后面的音频也播不了
            val written = track.write(pcm.data, offset, len, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) return
            if (written == 0) {
                Thread.sleep(10)
                continue
            }
            offset += written
        }
    }

    private fun stopPlayback() {
        playbackEpoch.incrementAndGet()
        playQueue.clear()
        synchronized(pendingAudio) { pendingAudio.clear() }
        try {
            audioTrack?.pause()
            audioTrack?.flush()
        } catch (_: Exception) {
        }
        if (playing) {
            playing = false
            listener.onPlayingChanged(false)
        }
    }

    private fun releaseTrack() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        trackSampleRate = 0
        trackChannels = 0
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        if (sampleRate <= 0 || channels !in 1..2) return null
        if (audioTrack != null && trackSampleRate == sampleRate && trackChannels == channels) {
            return audioTrack
        }
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return null
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // 通话用途：和麦克风同一条通话音频路径，回声消除才对得上
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            // 采样率/声道不合法时 Builder 会抛，不接住会把播放协程打死、playing 卡在 true
            Log.w(TAG, "AudioTrack 创建失败: ${e.message}")
            return null
        }
        audioTrack = track
        trackSampleRate = sampleRate
        trackChannels = channels
        return track
    }

    /**
     * 下行音频解码。服务端 TTS 给什么格式就下发什么格式（开源版 ElevenLabs 是 MP3，
     * 浏览器端靠 decodeAudioData 通吃）；这里按文件头识别：
     * WAV(PCM16) 直接取数据段，MP3/Ogg/FLAC 等容器走 MediaExtractor+MediaCodec 硬解，
     * 认不出来的按 PCM16 16kHz 单声道裸流处理（有些 TTS 直接下发裸 PCM）。
     */
    private fun decodeToPcm(data: ByteArray): DecodedPcm? {
        if (data.size >= 12 && data.copyOfRange(0, 4).contentEquals("RIFF".toByteArray())) {
            parseWavPcm(data)?.let { return it }
            return decodeWithCodec(data)
        }
        val head3 = if (data.size >= 3) String(data, 0, 3, Charsets.US_ASCII) else ""
        val head4 = if (data.size >= 4) String(data, 0, 4, Charsets.US_ASCII) else ""
        val isContainer = head3 == "ID3" || head3 == "Ogg" || head4 == "fLaC" ||
            (data.size >= 2 && data[0].toInt() and 0xFF == 0xFF &&
                data[1].toInt() and 0xE0 == 0xE0) // MP3 帧同步头
        return if (isContainer) decodeWithCodec(data)
        else DecodedPcm(data, SAMPLE_RATE, 1)
    }

    private fun parseWavPcm(data: ByteArray): DecodedPcm? {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var sampleRate = SAMPLE_RATE
        var channels = 1
        var bitsPerSample = 16
        var pos = 12
        while (pos + 8 <= data.size) {
            val chunkId = String(data, pos, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 0) return null
            // chunkSize 异常大时 pos += chunkSize 会溢出成负数、循环不退出甚至越界崩溃
            if (chunkId != "data" && chunkSize > data.size - pos - 8) return null
            when (chunkId) {
                "fmt " -> {
                    if (pos + 8 + 16 > data.size) return null
                    channels = buf.getShort(pos + 10).toInt()
                    sampleRate = buf.getInt(pos + 12)
                    bitsPerSample = buf.getShort(pos + 22).toInt()
                }
                "data" -> {
                    if (bitsPerSample != 16 || sampleRate <= 0 || channels !in 1..2) return null
                    val start = pos + 8
                    val len = minOf(chunkSize, data.size - start)
                    return DecodedPcm(data.copyOfRange(start, start + len), sampleRate, channels)
                }
            }
            pos += 8 + chunkSize + (chunkSize % 2)
        }
        return null
    }

    private fun decodeWithCodec(data: ByteArray): DecodedPcm? {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        return try {
            extractor = MediaExtractor()
            extractor.setDataSource(ByteArrayMediaDataSource(data))
            if (extractor.trackCount == 0) return null
            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val output = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            // 解码器卡住时不能无限循环占着播放协程，10 秒没解完就放弃这一句
            val deadlineMs = System.currentTimeMillis() + 10_000
            while (!outputDone) {
                if (System.currentTimeMillis() > deadlineMs) {
                    Log.w(TAG, "下行音频解码超时，放弃这一句")
                    return null
                }
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val input = codec.getInputBuffer(idx)
                        if (input == null) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                            continue
                        }
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    else -> if (outIdx >= 0) {
                        if (info.size > 0) {
                            codec.getOutputBuffer(outIdx)?.let { outBuffer ->
                                // 不能假设 position 是 0，要按 info.offset 取
                                outBuffer.position(info.offset)
                                outBuffer.limit(info.offset + info.size)
                                val chunk = ByteArray(info.size)
                                outBuffer.get(chunk)
                                output.write(chunk)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            val pcm = output.toByteArray()
            if (pcm.isEmpty()) null else DecodedPcm(pcm, sampleRate, channels)
        } catch (e: Exception) {
            Log.w(TAG, "下行音频解码失败: ${e.message}")
            null
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
            extractor?.release()
        }
    }

    private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= data.size) return -1
            val n = minOf(size, (data.size - position).toInt(), buffer.size - offset)
            if (n <= 0) return -1
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }

    // ------------------------------------------------------------------ 工具

    private fun setMode(newMode: String) {
        if (mode != newMode) {
            mode = newMode
            listener.onState(newMode, callSessionId)
        }
    }

    /**
     * start.providers：ASR/TTS 来自通话设置，chat 是当前聊天窗口的模型配置。
     * 字段名按各家接口的习惯命名，后端读的时候照这个结构取：
     * - asr：provider 是 bailian/groq/siliconflow/custom，url 是接口地址，
     *   api_key 密钥，model 模型名。
     * - tts：ElevenLabs，voice_id 声音 ID，voice_settings 里是
     *   stability/similarity_boost/style/speed/use_speaker_boost，和 ElevenLabs
     *   官方 voice_settings 字段同名，后端可直接透传。
     * - chat：当前窗口模型，含 provider_type（openai/google/claude）、url、
     *   api_key、model 等；后端逐字段读，空值回退 env，不拿空串调接口。
     * 密钥只随 start 发给自己的服务器，绝不打日志。
     */
    private fun providersJson(): JSONObject = JSONObject().apply {
        put("asr", JSONObject().apply {
            put("provider", config.asrProvider)
            put("url", config.asrUrl)
            put("api_key", config.asrApiKey)
            put("model", config.asrModel)
        })
        put("tts", JSONObject().apply {
            put("provider", "elevenlabs")
            put("url", config.ttsUrl)
            put("api_key", config.ttsApiKey)
            put("voice_id", config.ttsVoiceId)
            put("model", config.ttsModel)
            put("voice_settings", JSONObject().apply {
                put("stability", config.ttsStability.toDouble())
                put("similarity_boost", config.ttsSimilarityBoost.toDouble())
                put("style", config.ttsStyle.toDouble())
                put("speed", config.ttsSpeed.toDouble())
                put("use_speaker_boost", config.ttsUseSpeakerBoost)
            })
        })
        // 对话模型用当前窗口的，不在通话设置里单独配
        put("chat", chatProvider ?: JSONObject())
    }

    private fun sendJson(json: JSONObject) {
        webSocket?.send(json.toString())
    }

    private fun shortsToPcmBytes(shorts: ShortArray): ByteArray {
        val bytes = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte() // 小端 PCM16，和服务端 wav() 的约定一致
            bytes[i * 2 + 1] = (v shr 8 and 0xFF).toByte()
        }
        return bytes
    }

    private fun buildHttpClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // 通话长连接不设读超时
            .pingInterval(20, TimeUnit.SECONDS)
        if (config.allowSelfSignedCert) {
            // 自托管服务器常用自签名证书：设置里可关，关掉就走系统证书校验
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 320 // 20ms @16kHz，和 VAD 的块长一致
        const val SEND_BYTES = 320 * 2 * 3 // 攒满 3 块约 60ms 发一帧
        const val PRE_ROLL_CHUNKS = 25 // 25 * 20ms = 0.5 秒预滚
    }
}
