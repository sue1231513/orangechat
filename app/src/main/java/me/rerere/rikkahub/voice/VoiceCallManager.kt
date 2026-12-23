package me.rerere.rikkahub.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.ui.hooks.CustomTtsState

private const val TAG = "VoiceCallManager"

/**
 * Elian 语音通话管理器 v2 - pai-voice 完整算法
 *
 * 接口兼容现有 VoiceCallService 的调用方式：
 * - 构造: (context, scope, onUserSpeech, onStatusChange)
 * - configure() / startCall() / stopCall() / speak() / speakStreaming() / mute() / setThinking()
 *
 * 内部用 pai-voice 的好算法：
 * - VadDetector: 双阈值+看门狗+温和打断+噪声自适应+speakingGain
 * - AsrClient: 阿里云百炼 WebSocket 实时 ASR（模型/地址设置页自由填，双协议自动适配）
 * - TtsPlayer: ElevenLabs 流式 TTS + MP3 硬解码 + generationId 队列
 * - SentenceSplitter: 流式分句
 */

data class VoiceCallManagerState(
    val isActive: Boolean = false,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isThinking: Boolean = false,
    val isMuted: Boolean = false,
    val amplitude: Float = 0f,
    val emotion: String = ""
)

class VoiceCallManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onUserSpeech: suspend (String) -> Unit,
    private val onStatusChange: (VoiceCallManagerState) -> Unit,
    private var customTtsState: CustomTtsState? = null
) {
    /** 通话录音分流：麦克风 PCM16 16k 单声道每块回调一次（采集线程，勿阻塞）。 */
    @Volatile var onMicPcm: ((ShortArray) -> Unit)? = null

    // ========== 配置 ==========
    private val SAMPLE_RATE = 16000
    private val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private val CHUNK_SAMPLES = 320  // ~20ms @16kHz

    // ========== DEBUG ==========
    private var debugId = 9900
    private fun debugNotify(title: String, msg: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel("voice_debug", "Voice Debug", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val n = NotificationCompat.Builder(context, "voice_debug")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(debugId++, n)
        } catch (e: Exception) { Log.e(TAG, "debugNotify fail: " + e.message) }
    }

    private var asrApiKey = ""
    private var asrModel = AsrClient.DEFAULT_MODEL
    private var asrWsUrl = ""


    // ========== 子组件（pai-voice 算法） ==========
    private val vad = VadDetector()  // 双阈值+看门狗+温和打断
    private var asr: AsrClient? = null
    // TTS 实例可能晚于通话/回复就绪（Service onCreate 异步创建），
    // 未接入前切好的句子先排队，attachTts 时补播，不丢回复。
    private val pendingTtsSentences = mutableListOf<String>()
    private var ttsSentenceCount = 0
    private var ttsStateJobs: List<Job> = emptyList()

    // markdown/thinking/代码过滤：只播纯正文，状态跨增量 chunk 保留；
    // ElevenLabs 情绪标签（[happy] 等）保留送 TTS 演出来，字幕那边会去掉
    private val speechFilter = SpeechTextFilter(keepEmotionTags = true)
    private var filterGeneration = -1

    // 尾句补播：增量 chunk 不能逐块 flush（会把半句话切成碎片逐片合成，
    // 每片等一次 ElevenLabs 全量下载，听感就是卡卡的、播不完全）。
    // 只 feed 分句器，停顿一小会儿没新 chunk 再 flush 尾巴。
    private var flushJob: Job? = null

    private val splitter = SentenceSplitter { sentence ->
        // 流式分句回调：每句切好后立刻调橘瓣自带TTS
        ttsSentenceCount++
        val tts = customTtsState
        if (tts != null) {
            tts.enqueueText(sentence)
        } else {
            synchronized(pendingTtsSentences) { pendingTtsSentences.add(sentence) }
        }
    }

    /**
     * 接入橘瓣自带 TTS。构造时没传、或 Service 异步创建完成后补传都走这里；
     * 同一实例重复接入不重复订阅。接入后补播排队句子，并把 TTS 错误发调试通知
     * （此前 provider 未选/合成失败只写 error flow，通话里完全无声无提示）。
     */
    fun attachTts(tts: CustomTtsState) {
        if (customTtsState === tts && ttsStateJobs.isNotEmpty()) return
        customTtsState = tts
        ttsStateJobs.forEach { it.cancel() }
        // 监听播放状态，控制温和打断
        val speakingJob = scope.launch {
            tts.isSpeaking.collect { speaking ->
                if (!_state.value.isActive) return@collect
                if (speaking) {
                    vad.isAiPlaying = true
                    vad.aiMode = "speaking"
                    updateState { it.copy(isSpeaking = true, isThinking = false) }
                } else {
                    vad.isAiPlaying = false
                    vad.aiMode = "listening"
                    updateState { it.copy(isSpeaking = false, isListening = true) }
                }
            }
        }
        val errorJob = scope.launch {
            tts.error.collect { error ->
                if (!error.isNullOrBlank()) debugNotify("TTS ERROR", error)
            }
        }
        ttsStateJobs = listOf(speakingJob, errorJob)
        val pending = synchronized(pendingTtsSentences) {
            val copy = pendingTtsSentences.toList()
            pendingTtsSentences.clear()
            copy
        }
        debugNotify(
            "TTS attach",
            "available=" + tts.isAvailable.value + " pendingSentences=" + pending.size
        )
        pending.forEach { tts.enqueueText(it) }
    }

    // ========== 状态 ==========
    private val _state = MutableStateFlow(VoiceCallManagerState())
    val state: StateFlow<VoiceCallManagerState> = _state.asStateFlow()

    private var audioRecord: AudioRecord? = null
    private var audioStreamJob: Job? = null
    private var asrEventJob: Job? = null
    private var asrReconnectJob: Job? = null
    private var asrReconnectAttempts = 0
    private var currentGeneration = 0
    private val stateLock = Any()

    init {
        // 构造时已传 TTS 就立即接入（订阅播放状态/错误）；没传等 Service 补 attachTts
        customTtsState?.let { attachTts(it) }
    }

    // ========== 公开方法 ==========

    // elevenKey/voiceId 是旧接口保留参数（TTS 已改用橘瓣自带），调用方还在传，不能删
    @Suppress("UNUSED_PARAMETER")
    fun configure(
        qwenKey: String,
        elevenKey: String = "",
        voiceId: String = "",
        asrModel: String = AsrClient.DEFAULT_MODEL,
        asrWsUrl: String = ""
    ) {
        // 钥匙清空了就真的清掉，不能留着旧钥匙继续用
        asrApiKey = qwenKey.trim()
        this.asrModel = asrModel.trim().ifBlank { AsrClient.DEFAULT_MODEL }
        this.asrWsUrl = asrWsUrl.trim()
        debugNotify("configure", "asrModel=" + this.asrModel + " TTS=builtin")
    }

    suspend fun startCall() = withContext(Dispatchers.IO) {
        if (_state.value.isActive) return@withContext // 重复 start 会漏掉旧录音/ASR 连接
        try {
            vad.reset()
            splitter.reset()
            speechFilter.reset()
            filterGeneration = -1
            currentGeneration = 0
            asrReconnectAttempts = 0
            // stopCall 时退订了 TTS 状态，重新接通时补订（同一实例重复接入有防重）
            customTtsState?.let { attachTts(it) }

            // 初始化 ASR（旧实例先断开释放，免得两条连接同时收事件、用户话重复）
            asrEventJob?.cancel(); asrEventJob = null
            asrReconnectJob?.cancel(); asrReconnectJob = null
            asr?.release(); asr = null
            if (asrApiKey.isNotBlank()) {
                // 钥匙绝不能进通知/日志，这里只报模型
                debugNotify("ASR init", "model=" + asrModel)
                asr = AsrClient(
                    context = context, apiKey = asrApiKey, model = asrModel, wsUrl = asrWsUrl
                ).also { it.connect() }
            } else {
                debugNotify("ASR SKIP", "asrApiKey is BLANK!")
            }

            debugNotify(
                "TTS init",
                "attached=" + (customTtsState != null) +
                    " available=" + customTtsState?.isAvailable?.value
            )

            // 设置 VAD 回调
            vad.listener = object : VadDetector.Listener {
                override fun onLevel(rms: Float) {
                    updateState { it.copy(amplitude = rms) }
                }

                override fun onSpeechStart(barge: Boolean) {
                    debugNotify("VAD", "speechStart barge=" + barge.toString())
                    if (barge) {
                        Log.i(TAG, "Barge-in! Stopping playback")
                        flushJob?.cancel(); flushJob = null
                        customTtsState?.stop()
                        synchronized(pendingTtsSentences) { pendingTtsSentences.clear() }
                        asr?.clearAudioBuffer()
                    }
                    updateState { it.copy(isListening = true, isSpeaking = false) }
                }

                override fun onSpeechEnd() {
                    debugNotify("VAD", "speechEnd -> commitAudioBuffer")
                    asr?.commitAudioBuffer()
                    updateState { it.copy(isListening = true) }
                }
            }

            // 监听 ASR 事件（Job 必须存下来：不存的话每通电话多一个收集器，
            // 旧收集器还引用着 asr 字段，挂断后也能把转写送进已结束的通话）
            val currentAsr = asr
            asrEventJob = scope.launch {
                currentAsr?.events?.collect { event ->
                    when (event) {
                        is AsrClient.AsrEvent.Transcript -> {
                            if (event.text.isNotBlank() && _state.value.isActive) {
                                Log.i(TAG, "ASR transcript: ${event.text}")
                                onUserSpeech(event.text)
                            }
                        }
                        is AsrClient.AsrEvent.Partial -> {
                            // 实时字幕，暂不处理
                        }
                        is AsrClient.AsrEvent.Connected -> {
                            asrReconnectAttempts = 0
                            debugNotify("ASR", "Connected!")
                            Log.i(TAG, "ASR connected")
                        }
                        is AsrClient.AsrEvent.Closed -> {
                            Log.w(TAG, "ASR closed: ${event.reason}")
                            scheduleAsrReconnect(currentAsr)
                        }
                        is AsrClient.AsrEvent.Error -> {
                            Log.e(TAG, "ASR error: ${event.message}")
                            // 连接失败走的是 Error 不是 Closed，不重连的话断网一次 ASR 就死了；
                            // 还连着时的 Error（task-failed 等）schedule 里会挡掉
                            scheduleAsrReconnect(currentAsr)
                        }
                    }
                }
            }

            // 初始化录音
            val bufferSize = maxOf(
                AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT),
                CHUNK_SAMPLES * 2 * 4
            )
            @Suppress("MissingPermission")
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                // 初始化失败要把刚连上的 ASR 和事件收集一起收掉，不能留半开的通话
                Log.e(TAG, "AudioRecord init failed")
                record.release()
                stopCall()
                return@withContext
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Log.e(TAG, "AudioRecord startRecording failed")
                record.release()
                stopCall()
                return@withContext
            }
            audioRecord = record

            // 开始音频采集循环
            startAudioStreaming()

            updateState { VoiceCallManagerState(isActive = true, isListening = true) }
            debugNotify("CALL STARTED", "Recording + ASR + VAD all running")
            Log.d(TAG, "Voice call started")

        } catch (e: CancellationException) {
            stopCall()
            throw e // 取消不能吞，否则调用方的协程取消失效
        } catch (e: Exception) {
            Log.e(TAG, "Start call failed", e)
            stopCall()
        }
    }

    /**
     * ASR 自动重连：指数退避（1s→2s→…→30s 封顶），单独 Job 不堵事件收集；
     * 醒来后复查通话还在、且还是同一个 ASR 实例，免得挂断后又连上。
     */
    private fun scheduleAsrReconnect(currentAsr: AsrClient?) {
        if (!_state.value.isActive || currentAsr == null || currentAsr.isConnected) return
        val target = currentAsr
        asrReconnectJob?.cancel()
        val backoffMs = minOf(1000L shl minOf(asrReconnectAttempts, 5), 30_000L)
        asrReconnectAttempts++
        asrReconnectJob = scope.launch {
            delay(backoffMs)
            if (_state.value.isActive && asr === target) {
                target.connect()
            }
        }
    }

    fun stopCall() {
        flushJob?.cancel(); flushJob = null
        audioStreamJob?.cancel()
        audioStreamJob = null
        asrEventJob?.cancel(); asrEventJob = null
        asrReconnectJob?.cancel(); asrReconnectJob = null
        // TTS 状态订阅也退掉：manager 每通电话重建，不退会在 serviceScope 里越积越多、
        // 旧 manager 还会重复发 TTS ERROR 通知；下次 startCall 会重新 attachTts
        ttsStateJobs.forEach { it.cancel() }
        ttsStateJobs = emptyList()

        asr?.release()
        asr = null
        synchronized(pendingTtsSentences) { pendingTtsSentences.clear() }
        customTtsState?.stop()

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        vad.reset()
        splitter.reset()
        speechFilter.reset()
        filterGeneration = -1

        updateState { VoiceCallManagerState() }
        Log.d(TAG, "Voice call stopped")
    }

    /**
     * 整段文字 TTS 播放（VoiceCallService 调这个）。
     * 用 SentenceSplitter 流式分句，每句独立调 TTS。
     */
    suspend fun speakStreaming(fullText: String, generation: Int) {
        if (fullText.isBlank() || !_state.value.isActive) return
        if (generation < currentGeneration) {
            Log.d(TAG, "Old generation=$generation, current=$currentGeneration, skip")
            return
        }
        currentGeneration = generation
        // 调用方喂的是同一轮回复的增量 chunk：只有新一轮才停掉上一轮朗读、
        // 清排队句子、重置过滤/分句状态；同轮每个 chunk 都 stop 会把
        // 还没播完的上一句掐掉，最后只听得到最后一小块
        val isNewGeneration = generation != filterGeneration
        if (isNewGeneration) {
            flushJob?.cancel(); flushJob = null
            speechFilter.reset()
            filterGeneration = generation
            customTtsState?.stop()
            synchronized(pendingTtsSentences) { pendingTtsSentences.clear() }
            ttsSentenceCount = 0
            splitter.reset()
        }
        // markdown 全部剥离：thinking 代码块/行内代码/标题/列表/加粗/链接等只留纯正文
        val cleanText = speechFilter.feed(fullText)
        if (cleanText.isBlank()) {
            debugNotify("TTS skip", "markdown/thinking only, nothing to speak")
            return
        }

        updateState { it.copy(isSpeaking = true, isThinking = false) }

        // 流式分句 → 整句自动触发 TTS（通过 splitter 的回调）；
        // 没凑满整句的尾巴先留在分句器里，停顿 1200ms 没新 chunk 再补播，
        // 这样碎片合并成整句合成，句间不再逐片等合成、尾句也不丢
        splitter.feed(cleanText)
        flushJob?.cancel()
        val gen = generation
        flushJob = scope.launch {
            delay(1200)
            if (_state.value.isActive && gen == currentGeneration) splitter.flush()
        }
        debugNotify(
            "TTS speak",
            "sentences=" + ttsSentenceCount +
                " attached=" + (customTtsState != null) +
                " available=" + customTtsState?.isAvailable?.value +
                " text=" + cleanText.take(60)
        )
    }

    /**
     * 单句 TTS 播放（兼容旧接口）。
     */
    suspend fun speak(text: String, generation: Int) {
        speakStreaming(text, generation)
    }

    /**
     * 打断当前朗读（楠楠通话中打字发送时用，和开口打断一样立刻停播）。
     * 已切好排队的句子一并清掉，避免新回复前还播旧的。
     */
    fun interruptSpeaking() {
        flushJob?.cancel(); flushJob = null
        customTtsState?.stop()
        synchronized(pendingTtsSentences) { pendingTtsSentences.clear() }
        splitter.reset()
        speechFilter.reset()
        filterGeneration = -1
        // 已挂断时不要把状态写回 listening，免得 UI 挂断后又跳回聆听
        if (_state.value.isActive) {
            updateState { it.copy(isSpeaking = false, isListening = true) }
        }
    }

    fun setThinking(thinking: Boolean) {
        if (_state.value.isActive) updateState { it.copy(isThinking = thinking) }
    }

    fun mute(muted: Boolean) {
        updateState { it.copy(isMuted = muted) }
        if (muted) {
            if (vad.isSpeaking) vad.reset()
            // 说到一半静音：清掉 ASR 已收的半句，免得解除静音后拼到下一句前面
            asr?.clearAudioBuffer()
        }
    }

    // ========== 音频采集循环 ==========

    private fun startAudioStreaming() {
        audioStreamJob?.cancel()
        audioStreamJob = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(CHUNK_SAMPLES)

            while (isActive) {
                if (!_state.value.isActive || _state.value.isMuted) {
                    delay(50)
                    continue
                }

                val record = audioRecord
                if (record == null || record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    delay(20)
                    continue
                }

                val read = try {
                    record.read(buffer, 0, CHUNK_SAMPLES)
                } catch (e: Exception) {
                    Log.e(TAG, "Mic read failed", e)
                    delay(100)
                    continue
                }

                if (read < 0) {
                    // AudioRecord.read 返回负数是错误码（设备被抢/已释放），
                    // 继续循环只会空转，退出采集
                    Log.e(TAG, "Mic read error code=$read, stop streaming")
                    break
                }
                if (read == 0) {
                    delay(20)
                    continue
                }

                val chunk = if (read == CHUNK_SAMPLES) buffer else buffer.copyOf(read)

                // 0. 通话录音分流（拷贝一份，buffer 会被下一轮复用）
                onMicPcm?.invoke(chunk.copyOf())

                // 1. 始终喂 VAD（即使 AI 在说话也喂，VAD 需要跟踪噪声底）
                vad.onAudioChunk(chunk)

                // 2. 说话中才推给 ASR
                if (vad.isSpeaking) {
                    asr?.pushAudio(chunk)
                }
            }
        }
    }

    // ========== 状态更新 ==========

    private fun updateState(transform: (VoiceCallManagerState) -> VoiceCallManagerState) {
        // 采集线程（电平）、TTS 收集器、主线程都会改状态，
        // 读-改-写不加锁会互相覆盖（比如电平更新把 isSpeaking 冲掉）
        synchronized(stateLock) {
            val newState = transform(_state.value)
            _state.value = newState
            onStatusChange(newState)
        }
    }
}
