/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.tts.controller

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.PlaybackState
import me.rerere.tts.model.PlaybackStatus
import me.rerere.tts.model.TTSResponse
import java.io.ByteArrayOutputStream

class AudioPlayer(context: Context) {
    private val player = ExoPlayer.Builder(context).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private var positionJob: Job? = null
    // 用户暂停后新排进来的句子不能自己起播（合成慢时 pause 在首句入队前）
    private var paused = false

    /** 播放列表播完（最后一句结束）时回调；stop() 主动停不回调。 */
    var onPlaylistDrained: (() -> Unit)? = null
    /** 单句播放出错（已自动跳到下一句或结束）时回调。 */
    var onPlaybackError: ((String?) -> Unit)? = null

    // 无缝排播：仿 PaiVoice 源码 WebAudio playhead 预排——
    // 上一句还没播完，下一句已经排进 ExoPlayer 播放列表并提前 prepare，
    // 句间不再有 setMediaSource+prepare 的缓冲间隙。
    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                    _playbackState.update { it.copy(status = PlaybackStatus.Buffering) }
                    stopPositionUpdates()
                }
                Player.STATE_READY -> {
                    val isPlaying = player.isPlaying
                    val duration = if (player.duration > 0) player.duration else playbackState.value.durationMs
                    _playbackState.update {
                        it.copy(
                            status = if (isPlaying) PlaybackStatus.Playing else PlaybackStatus.Paused,
                            durationMs = duration,
                            positionMs = player.currentPosition
                        )
                    }
                    if (isPlaying) startPositionUpdates() else stopPositionUpdates()
                }
                Player.STATE_ENDED -> {
                    // 整个播放列表播完：先清列表（会同步回调 IDLE），
                    // 再写 Ended，免得 IDLE 把播完状态覆盖掉
                    stopPositionUpdates()
                    val endedPosition = player.duration
                    player.clearMediaItems()
                    _playbackState.update {
                        it.copy(
                            status = PlaybackStatus.Ended,
                            positionMs = endedPosition.coerceAtLeast(it.positionMs),
                            durationMs = if (endedPosition > 0) endedPosition else it.durationMs
                        )
                    }
                    onPlaylistDrained?.invoke()
                }
                Player.STATE_IDLE -> {
                    stopPositionUpdates()
                    _playbackState.update { it.copy(status = PlaybackStatus.Idle) }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            stopPositionUpdates()
            _playbackState.update { it.copy(status = PlaybackStatus.Error, errorMessage = error.message) }
            onPlaybackError?.invoke(error.message)
            // 单句出错不卡死队列：有下一句就跳过去继续播，
            // 没有就当列表播完，通知上层收尾。
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                if (!paused) player.play()
            } else {
                player.clearMediaItems()
                _playbackState.update {
                    it.copy(status = PlaybackStatus.Error, errorMessage = error.message)
                }
                onPlaylistDrained?.invoke()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 播完/停止/出错时 isPlaying 也变 false，不能把 Ended/Idle/Error 覆盖成 Paused
            _playbackState.update {
                when {
                    isPlaying -> it.copy(status = PlaybackStatus.Playing)
                    // Buffering 时 isPlaying 本来就是 false，卡顿不能误报 Paused
                    it.status == PlaybackStatus.Playing ->
                        it.copy(status = PlaybackStatus.Paused)
                    else -> it
                }
            }
            if (isPlaying) startPositionUpdates() else stopPositionUpdates()
        }
    }

    init {
        player.addListener(listener)
    }

    fun pause() {
        paused = true
        player.pause()
    }

    fun resume() {
        paused = false
        player.play()
    }

    /** 立即停并清掉整个播放列表（打断/挂断用），不触发 drained 回调。 */
    fun stop() {
        paused = false
        player.stop()
        player.clearMediaItems()
        stopPositionUpdates()
        _playbackState.update { it.copy(status = PlaybackStatus.Idle, positionMs = 0L) }
    }

    fun clear() {
        player.clearMediaItems()
    }

    fun release() {
        stopPositionUpdates()
        onPlaylistDrained = null
        onPlaybackError = null
        player.removeListener(listener)
        player.release()
        scope.coroutineContext[Job]?.cancel()
    }

    fun seekBy(ms: Long) = player.seekTo(player.currentPosition + ms)
    fun setSpeed(speed: Float) {
        player.playbackParameters = PlaybackParameters(speed)
        _playbackState.update { it.copy(speed = speed) }
    }

    /** 播放列表里还有没播完的句子（正在播/缓冲/排队中）。 */
    fun isBusy(): Boolean =
        player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_ENDED &&
            player.playbackState != Player.STATE_IDLE

    /**
     * 把一句合成好的音频排进播放列表，立即返回不等播完。
     * 列表空闲时起播；正在播时 addMediaSource 排到后面，
     * ExoPlayer 会提前 prepare 下一句，上一句结束无缝接上。
     * 顺序由调用方保证（TtsController 按句序逐句 enqueue）。
     */
    @OptIn(UnstableApi::class)
    fun enqueue(response: TTSResponse) {
        val bytes = if (response.format == AudioFormat.PCM) {
            pcmToWav(response.audioData, response.sampleRate ?: 24000)
        } else response.audioData

        val dataSourceFactory = DataSource.Factory { ByteArrayDataSource(bytes) }
        val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(Uri.EMPTY))

        if (isBusy()) {
            player.addMediaSource(mediaSource)
        } else {
            _playbackState.update {
                it.copy(
                    status = PlaybackStatus.Buffering,
                    positionMs = 0L,
                    durationMs = (response.duration?.times(1000))?.toLong() ?: it.durationMs
                )
            }
            player.setMediaSource(mediaSource)
            player.prepare()
            if (!paused) player.play()
        }
    }

    private fun startPositionUpdates() {
        if (positionJob?.isActive == true) return
        positionJob = scope.launch(Dispatchers.Main.immediate) {
            while (true) {
                _playbackState.update {
                    it.copy(
                        positionMs = player.currentPosition,
                        durationMs = if (player.duration > 0) player.duration else it.durationMs
                    )
                }
                delay(250)
            }
        }
    }

    private fun stopPositionUpdates() {
        positionJob?.cancel()
        positionJob = null
    }

    private fun pcmToWav(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int = 1,
        bitsPerSample: Int = 16
    ): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val out = ByteArrayOutputStream()
        with(out) {
            write("RIFF".toByteArray())
            write(intToBytes(36 + pcm.size))
            write("WAVE".toByteArray())
            write("fmt ".toByteArray())
            write(intToBytes(16))
            write(shortToBytes(1))
            write(shortToBytes(channels.toShort()))
            write(intToBytes(sampleRate))
            write(intToBytes(byteRate))
            write(shortToBytes((channels * bitsPerSample / 8).toShort()))
            write(shortToBytes(bitsPerSample.toShort()))
            write("data".toByteArray())
            write(intToBytes(pcm.size))
            write(pcm)
        }
        return out.toByteArray()
    }

    private fun intToBytes(value: Int) = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    private fun shortToBytes(value: Short) = byteArrayOf(
        (value.toInt() and 0xFF).toByte(),
        ((value.toInt() shr 8) and 0xFF).toByte()
    )
}

