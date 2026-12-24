/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.tts.controller

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.tts.model.PlaybackState
import me.rerere.tts.model.PlaybackStatus
import me.rerere.tts.model.TTSResponse
import me.rerere.tts.provider.TTSManager
import me.rerere.tts.provider.TTSProviderSetting
import java.util.UUID

private const val TAG = "TtsController"

/**
 * TTS 控制器（重构版）
 * - 负责文本分片、预取合成、排队播放与状态上报
 * - 对外 API 与原版兼容
 */
class TtsController(
    context: Context,
    private val ttsManager: TTSManager
) {
    // 协程作用域
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // 组件
    private val chunker = TextChunker(maxChunkLength = 160)
    private val synthesizer = TtsSynthesizer(ttsManager)
    private val audio = AudioPlayer(context)

    // Provider & 作业
    private var currentProvider: TTSProviderSetting? = null
    private var workerJob: Job? = null
    // worker 正在合成的那句（已 poll 出队列）：播放列表先播完时
    // queue 是空的，但这句还没入队，不能误报说完
    @Volatile private var processingJob: Job? = null
    private var isPaused = false

    // 队列与缓存（基于稳定 ID）
    private val queue: java.util.concurrent.ConcurrentLinkedQueue<TtsChunk> = java.util.concurrent.ConcurrentLinkedQueue()
    private val allChunks: MutableList<TtsChunk> = mutableListOf()
    private val cache = java.util.concurrent.ConcurrentHashMap<UUID, kotlinx.coroutines.Deferred<TTSResponse>>()
    private var lastPrefetchedIndex: Int = -1

    // 行为参数
    // 预取 2 句足够盖住合成延迟；4 句并行打 ElevenLabs 对话接口
    // 会互相抢带宽/触发限流，越往后句子合成越慢，听感就是说几句开始卡。
    // PaiVoice 源码是一整段一次合成、客户端无缝排播，没有并行预取。
    private val prefetchCount = 2

    // 状态流（保留与旧版兼容的 StateFlow）
    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _currentChunk = MutableStateFlow(0)
    val currentChunk: StateFlow<Int> = _currentChunk.asStateFlow()

    private val _totalChunks = MutableStateFlow(0)
    val totalChunks: StateFlow<Int> = _totalChunks.asStateFlow()

    // 统一播放状态（融合音频播放 + 分片进度）
    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    init {
        // 单句播放出错已由 AudioPlayer 自动跳下一句，这里只上报错误
        audio.onPlaybackError = { message ->
            _error.update { message ?: "Audio playback error" }
        }
        // 播放列表真正播完立刻收尾（worker 60ms 轮询 isBusy 是兜底）；
        // 队列里还有待合成句子时不算说完。
        audio.onPlaylistDrained = {
            if (queue.isEmpty() && processingJob?.isActive != true) {
                _isSpeaking.update { false }
                _playbackState.update { it.copy(status = PlaybackStatus.Ended) }
            }
        }
        // 同步底层播放器状态到统一状态，并补充分片信息
        scope.launch {
            audio.playbackState.collectLatest { audioState ->
                _playbackState.update {
                    audioState.copy(
                        currentChunkIndex = _currentChunk.value,
                        totalChunks = _totalChunks.value,
                        status = if (!_isAvailable.value) PlaybackStatus.Idle else audioState.status
                    )
                }
            }
        }
    }

    /** 选择/取消选择 Provider */
    fun setProvider(provider: TTSProviderSetting?) {
        currentProvider = provider
        _isAvailable.update { provider != null }
        // ElevenLabs v3/v4 不支持 voice_settings.speed（填了静默忽略），
        // 且带标签时旧模型会被自动改走 v4，合成侧语速靠不住。
        // 统一用本地播放速度实现设置页语速（ExoPlayer 变速保音调），
        // 合成请求里不再带 speed，避免双重加速。
        val playbackSpeed = if (provider is TTSProviderSetting.ElevenLabs) {
            provider.speed.coerceIn(0.7f, 1.2f)
        } else {
            1.0f
        }
        audio.setSpeed(playbackSpeed)
        if (provider == null) stop()
    }

    /**
     * 朗读文本
     * - flush=true: 清空当前进度并重新开始
     * - flush=false: 继续队列，追加朗读
     */
    fun speak(text: String, flush: Boolean = true) {
        if (text.isBlank()) return
        val provider = currentProvider
        if (provider == null) {
            _error.update { "No TTS provider selected" }
            return
        }

        val newChunks = chunker.split(text)
        if (newChunks.isEmpty()) return

        if (flush) {
            internalReset()
            allChunks.addAll(newChunks)
            queue.addAll(newChunks)
            _currentChunk.update { 0 }
        } else {
            // 追加时，重映射 index 以保持全局顺序
            val startIndex = (allChunks.lastOrNull()?.index ?: -1) + 1
            val remapped = newChunks.mapIndexed { i, c -> c.copy(index = startIndex + i) }
            allChunks.addAll(remapped)
            queue.addAll(remapped)
        }
        _totalChunks.update { queue.size }
        _error.update { null }
        // 入队即算在说：等 worker poll 到才置 true，中间的空窗会被
        // 通话侧误判成说完了（查岗/画面触发抢话、VAD 打断门槛失效）
        _isSpeaking.update { true }

        _playbackState.update {
            it.copy(
                currentChunkIndex = _currentChunk.value,
                totalChunks = _totalChunks.value,
                status = PlaybackStatus.Buffering
            )
        }

        if (workerJob?.isActive != true) startWorker()
        prefetchFrom((_currentChunk.value).coerceAtLeast(0))
    }

    private fun internalReset() {
        // Reset current session while keeping provider availability
        workerJob?.cancel()
        audio.stop()
        audio.clear()
        isPaused = false
        queue.clear()
        allChunks.clear()
        cache.values.forEach { it.cancel(CancellationException("Reset")) }
        cache.clear()
        lastPrefetchedIndex = -1
        _isSpeaking.update { false }
        _currentChunk.update { 0 }
        _totalChunks.update { 0 }
        _error.update { null }
        _playbackState.update { PlaybackState(status = PlaybackStatus.Idle) }
    }

    /** 暂停播放（保留进度） */
    fun pause() {
        isPaused = true
        audio.pause()
        _playbackState.update { it.copy(status = PlaybackStatus.Paused) }
    }

    /** 恢复播放 */
    fun resume() {
        isPaused = false
        audio.resume()
        if (audio.isBusy()) {
            _playbackState.update { it.copy(status = PlaybackStatus.Playing) }
        }
    }

    /** 快进当前音频 */
    fun fastForward(ms: Long = 5_000) {
        audio.seekBy(ms)
    }

    /** 设置播放速度 */
    fun setSpeed(speed: Float) {
        audio.setSpeed(speed)
    }

    /** 跳过下一段（不打断当前正在播放） */
    fun skipNext() {
        if (queue.isNotEmpty()) {
            queue.poll()
            _totalChunks.update { queue.size }
        }
    }

    /** 停止并清空状态 */
    fun stop() {
        workerJob?.cancel()
        audio.stop()
        audio.clear()
        isPaused = false
        queue.clear()
        allChunks.clear()
        cache.values.forEach { it.cancel(CancellationException("Stopped")) }
        cache.clear()
        lastPrefetchedIndex = -1
        _isSpeaking.update { false }
        _currentChunk.update { 0 }
        _totalChunks.update { 0 }
        _playbackState.update { PlaybackState(status = PlaybackStatus.Idle) }
    }

    /** 释放资源 */
    fun dispose() {
        stop()
        scope.cancel()
        audio.release()
    }

    // region 内部：播放调度
    private fun startWorker() {
        val provider = currentProvider
        if (provider == null) {
            _error.update { "No TTS provider selected" }
            return
        }

        workerJob = scope.launch {
            var processedCount = _currentChunk.value
            try {
                // worker 常驻等队列，不因队列 momentarily 空就退出：
                // 原写法 poll 到空就 break，而 speak() 追加时若 worker 正处在
                // break 到 finally 之间（job 还算 active），新句子入队却没人
                // 再启动 worker，整句永远不播（播不完全）；流式通话逐句追加
                // 正好高频踩这个竞态。常驻后空闲只置 isSpeaking=false。
                while (isActive) {
                    if (isPaused) {
                        delay(80)
                        continue
                    }

                    val chunk = queue.poll()
                    if (chunk == null) {
                        // 队列空不等于播完：无缝排播下句子可能还在
                        // 播放列表里排队/播放，列表也空了才算说完，
                        // 否则 isSpeaking 提前变 false，通话会误判他说完了。
                        if (_isSpeaking.value && !audio.isBusy()) {
                            _isSpeaking.update { false }
                            _playbackState.update { it.copy(status = PlaybackStatus.Ended) }
                        }
                        delay(60)
                        continue
                    }
                    _isSpeaking.update { true }
                    processingJob = coroutineContext[Job]
                    try {

                    // 更新状态（1-based）
                    _currentChunk.update { processedCount + 1 }
                    _totalChunks.update { queue.size + 1 }
                    _playbackState.update {
                        it.copy(
                            currentChunkIndex = _currentChunk.value,
                            totalChunks = _totalChunks.value
                        )
                    }

                    // 预取下一窗口
                    prefetchFrom(chunk.index + 1)

                    val response = try {
                        awaitOrCreate(chunk, provider)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        // 合成失败先重试一次再放弃：原写法直接 continue 跳过
                        // 这一句，网络抖一下就少播一句
                        Log.e(TAG, "Synthesis error, retrying once", e)
                        cache.remove(chunk.id)
                        try {
                            awaitOrCreate(chunk, provider)
                        } catch (e2: Exception) {
                            if (e2 is CancellationException) throw e2
                            Log.e(TAG, "Synthesis error after retry", e2)
                            _error.update { e2.message ?: "TTS synthesis error" }
                            cache.remove(chunk.id)
                            processedCount++
                            continue
                        }
                    }

                    // 无缝排播：合成好的句子直接排进播放列表就返回，
                    // 不等这一句播完——worker 马上合成/排下一句，
                    // 上一句没播完下一句已经在后面排好并提前 prepare，
                    // 句间没有缓冲间隙（仿 PaiVoice playhead 预排）。
                    // 顺序仍严格按句序：worker 逐句 await 合成再 enqueue。
                    try {
                        audio.enqueue(response)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.e(TAG, "Playback error", e)
                        _error.update { e.message ?: "Audio playback error" }
                    }

                    // 入队后立刻淘汰缓存：音频字节已被播放列表持有，
                    // cache 再留一份只会攒内存引发 GC 卡顿。
                    // allChunks 只是文本，保留供索引。
                    cache.remove(chunk.id)

                    processedCount++
                    } finally {
                        if (processingJob === coroutineContext[Job]) {
                            processingJob = null
                        }
                    }
                }
            } finally {
                // 旧 worker 被 reset/stop 取消后，新 worker 可能已接手并置 true，
                // 旧 finally 不能把新一轮的 isSpeaking 误清（会误判他说完了）
                if (workerJob === coroutineContext[Job]) {
                    workerJob = null
                    if (queue.isEmpty() && !audio.isBusy()) {
                        _isSpeaking.update { false }
                    }
                }
            }
        }
    }

    private fun prefetchFrom(startIndex: Int) {
        val provider = currentProvider ?: return
        val begin = startIndex.coerceAtLeast(lastPrefetchedIndex + 1)
        val endExclusive = (begin + prefetchCount).coerceAtMost(allChunks.size)
        if (begin >= endExclusive) return

        for (i in begin until endExclusive) {
            val chunk = allChunks.getOrNull(i) ?: continue
            cache.computeIfAbsent(chunk.id) {
                scope.async(Dispatchers.IO) { synthesizer.synthesize(provider, chunk) }
            }
        }
        lastPrefetchedIndex = endExclusive - 1
    }

    private suspend fun awaitOrCreate(chunk: TtsChunk, provider: TTSProviderSetting): TTSResponse {
        val deferred = cache.computeIfAbsent(chunk.id) {
            scope.async(Dispatchers.IO) { synthesizer.synthesize(provider, chunk) }
        }
        return try {
            deferred.await()
        } finally {
            // 可按需保留缓存（此处保留，便于重播/重试）
        }
    }
    // endregion
}
