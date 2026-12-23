package me.rerere.rikkahub.ui.pages.voice

enum class VoiceCallStatus {
    Idle,
    Calling,    // 正在呼叫，等AI接听
    Listening,
    Processing,
    Speaking,
    Error
}

data class DialogueLine(
    val speaker: String,
    val text: String,
    val isMonologue: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 视频模式
 */
enum class VideoMode {
    Off,       // 摄像头关闭
    Live,      // 实时：画面变化就描述
    Companion  // 陪伴：只在离开/回来/太久没动静时说话
}

data class VoiceCallUiState(
    val status: VoiceCallStatus = VoiceCallStatus.Idle,
    val userTranscript: String = "",
    val assistantText: String = "",
    val errorMessage: String? = null,
    val amplitudes: List<Float> = emptyList(),
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = true,
    val callDurationSeconds: Int = 0,
    // 响铃起始时刻：等待页计时按它算，退出重进不归零（不计入通话时长）
    val ringingStartedAtMs: Long = 0L,
    val dialogue: List<DialogueLine> = emptyList(),
    val queuedMessages: Int = 0,
    // 实时 ASR 返回的用户情绪，供 UI 与心潮集成使用
    val emotion: String = "neutral",
    // 视频相关
    val videoMode: VideoMode = VideoMode.Off,
    val isFrontCamera: Boolean = true,
    val lastFrameDescription: String = "",
    // 视觉模型链是否已配置（本地路径）；没配时只有预览，他看不到画面
    val visionConfigured: Boolean = false,
) {
    val isActive: Boolean
        get() = status != VoiceCallStatus.Idle
    val isConnected: Boolean
        get() = status == VoiceCallStatus.Listening ||
                status == VoiceCallStatus.Processing ||
                status == VoiceCallStatus.Speaking
    val isVideoOn: Boolean
        get() = videoMode != VideoMode.Off
}
