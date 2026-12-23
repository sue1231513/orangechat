package me.rerere.rikkahub.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import org.json.JSONArray
import org.json.JSONObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.VOICE_CALL_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.service.CameraService
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.hooks.CustomTtsState
import me.rerere.rikkahub.ui.hooks.createCustomTtsState
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.pages.voice.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.uuid.Uuid
import me.rerere.rikkahub.voice.VoiceCallManager
import me.rerere.rikkahub.voice.VoiceCallManagerState
import me.rerere.rikkahub.voice.VisionChain
import me.rerere.rikkahub.voice.PaiVoiceClient
import me.rerere.rikkahub.voice.PaiVoiceConfig

private const val TAG = "VoiceCallService"

/**
 * Elian 语音/视频通话服务 - pai-voice 完整版
 * 
 * 核心模块：
 * 1. VoiceCallManager - 精准VAD + 温和打断 + 云端ASR/TTS
 * 2. VisionChain - 多模型视觉链 + 画面检测 + 陪伴模式
 * 3. generation机制 - 防止旧回复覆盖新回复
 * 4. 消息队列 - AI说话时用户输入排队
 */
class VoiceCallService : Service(), KoinComponent {
    private val chatService: ChatService by inject()
    private val settingsStore: SettingsStore by inject()
    private val cameraService by lazy { CameraService(this) }

    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "协程异常", e)
        }
    )

    // ========== 核心模块 ==========
    private var voiceManager: VoiceCallManager? = null
    // PaiVoice 后端（聊天页「+」入口）：和原有 VoiceCallManager 二选一，不同时跑
    private var paiVoiceClient: PaiVoiceClient? = null
    private var usePaiVoice = false
    private var paiVoiceFrameJob: Job? = null
    // 通话字幕待写回当前窗口的一轮（用户话先到，回复完整后成对写回）
    private var pendingCallUserText: String? = null
    private var pendingCallReplyText: String? = null
    private var pendingCallModelId: Uuid? = null
    private var customTtsState: CustomTtsState? = null
    private var visionChain: VisionChain? = null
    
    // ========== 对话管理 ==========
    private lateinit var conversationId: Uuid
    private var generation = 0
    private val pendingQueue = ConcurrentLinkedQueue<String>()
    private val dialogueLines = mutableListOf<DialogueLine>()
    
    // ========== UI状态 ==========
    private val _uiState = MutableStateFlow(VoiceCallUiState())
    val uiState: StateFlow<VoiceCallUiState> = _uiState.asStateFlow()
    
    val conversation: StateFlow<Conversation>
        get() = chatService.getConversationFlow(conversationId)
    
    // ========== 通话状态 ==========
    private var callStartTime = 0L
    private var isMuted = false
    private var lastAssistantText = ""
    private var ttsSentLength = 0
    
    // ========== 协程任务 ==========
    private var conversationMonitorJob: Job? = null
    private var timerJob: Job? = null
    private var cameraJob: Job? = null
    private var callingMonitorJob: Job? = null
    
    // ========== 来电状态 ==========
    private var aiHungUp = false
    
    // ========== Service生命周期 ==========
    
    override fun onBind(intent: Intent?): IBinder = VoiceCallBinder()
    
    inner class VoiceCallBinder : Binder() {
        fun getService(): VoiceCallService = this@VoiceCallService
    }
    
    private var dbgId = 9700
    private fun dbg(title: String, msg: String) {
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                nm.createNotificationChannel(android.app.NotificationChannel("vcs_debug", "VCS Debug", android.app.NotificationManager.IMPORTANCE_HIGH))
            }
            nm.notify(dbgId++, NotificationCompat.Builder(this, "vcs_debug")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setPriority(NotificationCompat.PRIORITY_HIGH).build())
        } catch (e: Exception) { Log.e(TAG, "dbg: " + e.message) }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service创建")
        serviceScope.launch {
            try {
                customTtsState = createCustomTtsState(this@VoiceCallService, settingsStore)
                dbg("TTS_INIT", "customTtsState created OK")
                // TTS echo suppression is handled inside VoiceCallManager
            } catch (e: Exception) {
                dbg("TTS_INIT", "FAILED: " + e.message)
            }
        }
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val convIdStr = intent?.getStringExtra("conversationId")
        if (convIdStr == null) {
            Log.w(TAG, "没有 conversationId，停止 Service")
            stopSelf()
            return START_NOT_STICKY
        }
        
        // 已经在通话中，忽略重复启动
        if (_activeConversationId.value == convIdStr) {
            return START_NOT_STICKY
        }
        
        // 已经有别的通话在进行
        if (_activeConversationId.value != null && _activeConversationId.value != convIdStr) {
            Log.w(TAG, "已有通话进行中，拒绝新通话")
            return START_NOT_STICKY
        }
        
        try {
            val uuid = Uuid.parse(convIdStr)
            val isIncoming = intent.getBooleanExtra("incoming", false)
            startCall(
                conversationId = uuid,
                videoMode = if (intent.getBooleanExtra("video", false)) VideoMode.Live else VideoMode.Off,
                incomingCall = isIncoming,
                usePaiVoice = intent.getBooleanExtra("paiVoice", false),
            )
        } catch (e: Exception) {
            Log.e(TAG, "启动通话失败", e)
            stopSelf()
        }
        
        return START_NOT_STICKY
    }
    
    override fun onDestroy() {
        customTtsState?.cleanup()
        customTtsState = null
        super.onDestroy()
        endCall()
        serviceScope.cancel()
        Log.d(TAG, "Service销毁")
    }
    
    // ========== 通话控制 ==========
    
    /**
     * 启动通话
     */
    fun startCall(
        conversationId: Uuid,
        videoMode: VideoMode = VideoMode.Off,
        incomingCall: Boolean = false,
        usePaiVoice: Boolean = false
    ) {
        if (isInCall()) {
            Log.w(TAG, "已在通话中")
            return
        }
        
        this.conversationId = conversationId
        this.usePaiVoice = usePaiVoice
        this.generation = 0
        this.callStartTime = System.currentTimeMillis()
        this.aiHungUp = false
        
        _activeConversationId.value = conversationId.toString()
        
        _uiState.update {
            it.copy(
                status = if (incomingCall) VoiceCallStatus.Calling else VoiceCallStatus.Listening,
                videoMode = videoMode,
                callDurationSeconds = 0,
                dialogue = emptyList()
            )
        }
        
        if (usePaiVoice) {
            // PaiVoice：ASR/回复/TTS/视觉都在服务端，本地只推 PCM 和帧
            initPaiVoiceClient()
        } else {
            // 初始化语音管理器
            initVoiceManager()

            // 初始化视觉链
            if (videoMode != VideoMode.Off) {
                initVisionChain()
            }
        }
        
        // 启动前台服务
        startForeground()
        
        // 启动监控任务
        if (incomingCall) {
            startCallingMonitor()
        } else {
            if (!usePaiVoice) startConversationMonitor()
            startCallTimer()

            if (usePaiVoice) {
                startPaiVoiceClient()
            } else {
                serviceScope.launch {
                    voiceManager?.startCall()
                }
            }
        }
        
        Log.d(TAG, "通话已启动: conversationId=$conversationId, videoMode=$videoMode")
    }
    
    /**
     * 结束通话
     */
    fun endCall() {
        if (!isInCall()) return
        
        // 停止所有任务
        conversationMonitorJob?.cancel()
        timerJob?.cancel()
        cameraJob?.cancel()
        callingMonitorJob?.cancel()
        paiVoiceFrameJob?.cancel()
        paiVoiceFrameJob = null

        // 停止语音管理器 / PaiVoice 客户端（发 hangup 并放麦克风）
        voiceManager?.stopCall()
        voiceManager = null
        flushPendingCallTranscript()
        paiVoiceClient?.hangup()
        paiVoiceClient = null
        usePaiVoice = false
        restoreAudioMode()
        
        // 清理视觉链
        visionChain = null
        
        // 清理状态
        _activeConversationId.value = null
        pendingQueue.clear()
        dialogueLines.clear()
        
        _uiState.value = VoiceCallUiState()
        
        // 停止前台服务
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        
        Log.d(TAG, "通话已结束")
    }
    
    /**
     * 接听来电
     */
    fun acceptCall() {
        if (_uiState.value.status != VoiceCallStatus.Calling) return
        
        callingMonitorJob?.cancel()
        
        _uiState.update { it.copy(status = VoiceCallStatus.Listening) }

        if (!usePaiVoice) startConversationMonitor()
        startCallTimer()

        if (usePaiVoice) {
            startPaiVoiceClient()
        } else {
            serviceScope.launch {
                voiceManager?.startCall()
            }
        }
        
        Log.d(TAG, "来电已接听")
    }
    
    /**
     * 拒绝来电
     */
    fun rejectCall() {
        endCall()
        Log.d(TAG, "来电已拒绝")
    }
    
    /**
     * 切换静音
     */
    fun toggleMute() {
        isMuted = !isMuted
        voiceManager?.mute(isMuted)
        paiVoiceClient?.setMuted(isMuted)
        _uiState.update { it.copy(isMuted = isMuted) }
        Log.d(TAG, "静音状态: $isMuted")
    }
    
    /**
     * 切换扬声器
     */
    fun toggleSpeaker() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val next = !_uiState.value.isSpeakerOn
        audioManager.isSpeakerphoneOn = next
        _uiState.update { it.copy(isSpeakerOn = next) }
        Log.d(TAG, "扬声器状态: $next")
    }
    
    /**
     * 切换视频模式
     */
    fun toggleVideoMode() {
        val current = _uiState.value.videoMode
        val next = when (current) {
            VideoMode.Off -> VideoMode.Live
            VideoMode.Live -> VideoMode.Companion
            VideoMode.Companion -> VideoMode.Off
        }
        
        _uiState.update { it.copy(videoMode = next) }

        if (usePaiVoice) {
            // PaiVoice 协议：video 开关 + video_mode，帧走 frame 消息（见 startPaiVoiceFrameLoop）
            paiVoiceClient?.setVideo(next != VideoMode.Off)
            if (next != VideoMode.Off) {
                paiVoiceClient?.setVideoMode(companion = next == VideoMode.Companion)
                startPaiVoiceFrameLoop()
            } else {
                paiVoiceFrameJob?.cancel()
                paiVoiceFrameJob = null
            }
        } else if (next == VideoMode.Off) {
            cameraJob?.cancel()
            cameraJob = null
        } else if (cameraJob == null) {
            startCameraCapture()
        }
        
        Log.d(TAG, "视频模式切换: $current -> $next")
    }
    
    // ========== 初始化模块 ==========
    
    private fun initVoiceManager() {
        voiceManager = VoiceCallManager(
            context = this,
            scope = serviceScope,
            onUserSpeech = { text ->
                serviceScope.launch {
                    handleUserSpeech(text)
                }
            },
            onStatusChange = { state ->
                _uiState.update {
                    it.copy(
                        status = when {
                            state.isThinking -> VoiceCallStatus.Processing
                            state.isSpeaking -> VoiceCallStatus.Speaking
                            state.isListening -> VoiceCallStatus.Listening
                            else -> it.status
                        },
                        amplitudes = it.amplitudes + state.amplitude,
                        isMuted = state.isMuted,
                        emotion = state.emotion
                    )
                }
            }
        )
        
        // 配置API Keys
        val prefs = getSharedPreferences("voice_config", MODE_PRIVATE)
        voiceManager?.configure(
            qwenKey = prefs.getString("qwen_key", "") ?: "",
            elevenKey = prefs.getString("eleven_key", "") ?: "",
            voiceId = prefs.getString("eleven_voice", "") ?: ""
        )
    }
    
    private fun initVisionChain() {
        visionChain = VisionChain()
        
        startCameraCapture()
    }

    // ========== PaiVoice 后端 ==========

    /**
     * 建 PaiVoice 客户端并把事件映射到现有通话 UI 状态（复用 VoiceCallPage）。
     * 通话连当前聊天窗口：当前窗口模型配置 + 最近对话随 start 发给后端，
     * 通话字幕（用户话+回复）成对写回这个窗口，挂断后打字接着聊。
     */
    private fun initPaiVoiceClient() {
        val (chatProvider, callContext) = buildCurrentWindowCallPayload()
        paiVoiceClient = PaiVoiceClient(
            config = PaiVoiceConfig.load(this),
            chatProvider = chatProvider,
            callContext = callContext,
            listener = object : PaiVoiceClient.Listener {
                override fun onState(mode: String, callSessionId: String?) {
                    _uiState.update {
                        it.copy(
                            status = when (mode) {
                                "thinking" -> VoiceCallStatus.Processing
                                "speaking" -> VoiceCallStatus.Speaking
                                "listening" -> VoiceCallStatus.Listening
                                else -> it.status
                            },
                            errorMessage = if (mode == "listening") null else it.errorMessage,
                        )
                    }
                }

                override fun onTranscript(text: String) {
                    if (text.isBlank()) return
                    // 上一轮还没回复就来了新一轮，先把上一轮用户话写回窗口
                    flushPendingCallTranscript()
                    pendingCallUserText = text
                    dialogueLines.add(DialogueLine(speaker = "user", text = text))
                    updateDialogueUI()
                }

                override fun onReplyText(text: String, generationId: Long) {
                    if (text.isBlank()) return
                    // 服务端整句下发 reply_text；若将来流式下发，前缀续写时更新同一行
                    val last = dialogueLines.lastOrNull { it.speaker == "assistant" }
                    if (last != null && text.startsWith(last.text) &&
                        System.currentTimeMillis() - last.timestamp < 30_000
                    ) {
                        dialogueLines[dialogueLines.lastIndexOf(last)] = last.copy(text = text)
                    } else {
                        dialogueLines.add(DialogueLine(speaker = "assistant", text = text))
                    }
                    pendingCallReplyText = text
                    updateDialogueUI()
                }

                override fun onGenerationEnd(generationId: Long) {
                    // 一轮说完：用户话+回复成对写回当前窗口
                    flushPendingCallTranscript()
                }

                override fun onObservation(text: String) {
                    _uiState.update { it.copy(lastFrameDescription = text) }
                }

                override fun onNothingHeard() {
                    _uiState.update { it.copy(errorMessage = "没听清，再说一次") }
                }

                override fun onError(message: String) {
                    Log.w(TAG, "PaiVoice 错误: $message")
                    _uiState.update { it.copy(errorMessage = message) }
                }

                override fun onClosed(reason: String) {
                    flushPendingCallTranscript()
                    // 断线不自动关界面：留在通话页显示原因，用户点挂断退出
                    _uiState.update {
                        it.copy(
                            status = VoiceCallStatus.Error,
                            errorMessage = "连接已断开：$reason",
                        )
                    }
                    paiVoiceFrameJob?.cancel()
                    paiVoiceFrameJob = null
                }

                override fun onPlayingChanged(playing: Boolean) {
                    _uiState.update {
                        it.copy(
                            status = if (playing) VoiceCallStatus.Speaking
                            else if (it.status == VoiceCallStatus.Speaking) VoiceCallStatus.Listening
                            else it.status
                        )
                    }
                }

                override fun onLevel(rms: Float) {
                    _uiState.update {
                        it.copy(amplitudes = (it.amplitudes + rms).takeLast(60))
                    }
                }
            },
        )
    }

    /** 把待写回的一轮字幕追加进当前窗口（不触发新生成）。 */
    private fun flushPendingCallTranscript() {
        val userText = pendingCallUserText?.takeIf { it.isNotBlank() }
        val replyText = pendingCallReplyText?.takeIf { it.isNotBlank() }
        pendingCallUserText = null
        pendingCallReplyText = null
        if (userText == null && replyText == null) return
        if (!::conversationId.isInitialized) return
        val messages = mutableListOf<UIMessage>()
        userText?.let {
            messages += UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(it)))
        }
        replyText?.let {
            messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(it)),
                modelId = pendingCallModelId,
            )
        }
        chatService.appendVoiceCallMessages(conversationId, messages)
    }

    /**
     * 当前窗口快照：按对话所属助手解析模型（助手模型优先，否则全局默认），
     * 连同提供商配置和最近 20 条对话一起发给后端，通话延续这个窗口聊。
     * 密钥只随 start 发给自己的服务器，不打日志。
     */
    private fun buildCurrentWindowCallPayload(): Pair<JSONObject, JSONObject> {
        val settings = settingsStore.settingsFlow.value
        val conv = conversation.value
        val assistant = settings.getAssistantById(conv.assistantId)
        val modelId = assistant?.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(modelId)
        pendingCallModelId = model?.id
        val provider = settings.providers.firstOrNull { p -> p.models.any { it.id == modelId } }
        val chat = JSONObject()
        if (model != null && provider != null) {
            chat.put("model", model.modelId)
            assistant?.temperature?.let { chat.put("temperature", it.toDouble()) }
            assistant?.topP?.let { chat.put("top_p", it.toDouble()) }
            assistant?.maxTokens?.let { chat.put("max_tokens", it) }
            when (provider) {
                is ProviderSetting.OpenAI -> {
                    chat.put("provider_type", "openai")
                    chat.put("url", provider.baseUrl)
                    chat.put("api_key", provider.apiKey)
                    chat.put("chat_completions_path", provider.chatCompletionsPath)
                    chat.put("use_response_api", provider.useResponseApi)
                }
                is ProviderSetting.Google -> {
                    chat.put("provider_type", "google")
                    chat.put("url", provider.baseUrl)
                    chat.put("api_key", provider.apiKey)
                    chat.put("vertex_ai", provider.vertexAI)
                }
                is ProviderSetting.Claude -> {
                    chat.put("provider_type", "claude")
                    chat.put("url", provider.baseUrl)
                    chat.put("api_key", provider.apiKey)
                }
            }
        }
        val history = JSONArray()
        conv.currentMessages.takeLast(20).forEach { msg ->
            val text = msg.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }.trim()
            if (text.isBlank()) return@forEach
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                MessageRole.SYSTEM -> "system"
                else -> return@forEach
            }
            history.put(JSONObject().put("role", role).put("content", text))
        }
        val context = JSONObject()
            .put("conversation_id", conversationId.toString())
            .put("messages", history)
        val systemPrompt = conv.customSystemPrompt?.takeIf { it.isNotBlank() }
            ?: assistant?.systemPrompt?.takeIf { it.isNotBlank() }
        systemPrompt?.let { context.put("system_prompt", it) }
        return chat to context
    }

    private fun startPaiVoiceClient() {
        // 通话音频模式 + 默认扬声器，和界面上 isSpeakerOn 的初始状态对齐
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = _uiState.value.isSpeakerOn
        paiVoiceClient?.setMuted(isMuted)
        paiVoiceClient?.start(initialVideo = _uiState.value.isVideoOn)
        if (_uiState.value.isVideoOn) startPaiVoiceFrameLoop()
    }

    /**
     * 视频抽帧：实时模式 5 秒一帧、陪伴模式 20 秒一帧（和浏览器客户端一致），
     * JPEG 走协议 frame 消息，画面变化判断和描述都在服务端做。
     * 注意：预览（CameraPreview）和这里的拍照共用摄像头，和原 VisionChain 路径一样，
     * 个别机型可能抢占失败，失败时只是这一帧不发，语音不受影响。
     */
    private fun startPaiVoiceFrameLoop() {
        paiVoiceFrameJob?.cancel()
        paiVoiceFrameJob = serviceScope.launch {
            while (isActive && _uiState.value.isVideoOn) {
                val jpeg = captureCurrentFrame()
                if (jpeg != null) paiVoiceClient?.sendFrame(jpeg)
                delay(if (_uiState.value.videoMode == VideoMode.Companion) 20_000 else 5_000)
            }
        }
    }

    private fun restoreAudioMode() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }
    
    // ========== 用户输入处理 ==========
    
    private suspend fun handleUserSpeech(text: String) {
        if (text.isBlank()) return
        
        // 添加到对话记录
        val dialogue = DialogueLine(
            speaker = "user",
            text = text,
            timestamp = System.currentTimeMillis()
        )
        dialogueLines.add(dialogue)
        updateDialogueUI()
        
        val currentStatus = _uiState.value.status
        
        when (currentStatus) {
            VoiceCallStatus.Speaking, VoiceCallStatus.Processing -> {
                // AI正在说话或思考，排队
                pendingQueue.offer(text)
                Log.d(TAG, "用户输入排队: $text")
            }
            else -> {
                // 立即处理
                processUserInput(text)
            }
        }
    }
    
    private suspend fun processUserInput(text: String) {
        generation++
        ttsSentLength = 0
        lastAssistantText = ""
        dbg("RESET", "gen=" + generation + " ttsSentLength=0 lastAssistantText cleared")
        
        // 发送给ChatService
        chatService.sendMessage(
            conversationId = conversationId,
            content = listOf(UIMessagePart.Text(text))
        )
        
        // 设置思考状态
        voiceManager?.setThinking(true)
        
        dbg("USER INPUT", "gen=" + generation + " text=" + text)
        Log.d(TAG, "处理用户输入 (generation=$generation): $text")
    }
    
    // ========== 对话监控 ==========
    
    private fun startConversationMonitor() {
        conversationMonitorJob?.cancel()
        conversationMonitorJob = serviceScope.launch {
            conversation.collect { conv ->
                val messages = conv.currentMessages
                if (messages.isEmpty()) return@collect
                
                val lastMessage = messages.last()
                
                // 只处理助手消息
                if (lastMessage.role != MessageRole.ASSISTANT) return@collect
                
                // 提取文本内容
                val text = lastMessage.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("") { it.text }
                
                if (text.isBlank()) return@collect
                
                // 检查是否已经处理过
                if (text == lastAssistantText) return@collect
                dbg("MONITOR", "new assistant text len=" + text.length + " preview=" + text.take(50))
                lastAssistantText = text
                
                // 处理助手回复
                handleAssistantResponse(text)
            }
        }
    }
    
    private suspend fun handleAssistantResponse(fullText: String) {
        dbg("ASSISTANT", "handleResponse len=" + fullText.length + " sent=" + ttsSentLength + " text=" + fullText.take(80))
        // 只处理新增的部分
        val newText = if (ttsSentLength < fullText.length) {
            fullText.substring(ttsSentLength)
        } else {
            return
        }
        
        ttsSentLength = fullText.length
        
        // 更新对话记录：更新最后一条assistant行而不是每次加新行
        val lastAssistant = dialogueLines.lastOrNull { it.speaker == "assistant" }
        if (lastAssistant != null && System.currentTimeMillis() - lastAssistant.timestamp < 10000) {
            // 10秒内的同一轮回复，更新文字
            val idx = dialogueLines.lastIndexOf(lastAssistant)
            dialogueLines[idx] = lastAssistant.copy(text = fullText)
        } else {
            // 新一轮回复
            dialogueLines.add(DialogueLine(speaker = "assistant", text = fullText, timestamp = System.currentTimeMillis()))
        }
        updateDialogueUI()

        // 流式播放TTS
        voiceManager?.setThinking(false)
        dbg("SPEAK", "speakStreaming len=" + newText.length + " text=" + newText.take(60))
        voiceManager?.speakStreaming(newText, generation)
        
        // 检查是否有排队的用户输入
        if (_uiState.value.status == VoiceCallStatus.Listening) {
            val pending = pendingQueue.poll()
            if (pending != null) {
                ttsSentLength = 0
                lastAssistantText = ""
                Log.d(TAG, "处理排队的用户输入: $pending")
                processUserInput(pending)
            }
        }
    }
    
    private fun updateDialogueUI() {
        _uiState.update { it.copy(dialogue = dialogueLines.toList()) }
    }
    
    // ========== 视频陪伴模式 ==========
    
    private fun startCameraCapture() {
        if (_uiState.value.videoMode == VideoMode.Off) return
        
        cameraJob?.cancel()
        cameraJob = serviceScope.launch {
            while (isActive) {
                try {
                    val jpeg = captureCurrentFrame()
                    if (jpeg != null) {
                        // 检测画面是否变化
                        if (visionChain?.changed(jpeg) == true) {
                            // 陪伴模式评估
                            val assessment = visionChain?.assess(jpeg)
                            if (assessment != null) {
                                val notification = visionChain?.companionStateMachine(assessment)
                                if (notification != null) {
                                    // 注入系统消息
                                    injectSystemMessage(notification)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "摄像头采集失败", e)
                }
                
                delay(3000) // 3秒一帧
            }
        }
    }
    
    private suspend fun captureCurrentFrame(): ByteArray? {
        if (!cameraService.hasCameraPermission()) {
            Log.w(TAG, "摄像头权限未授予")
            return null
        }
        
        val useFront = if (usePaiVoice) _uiState.value.isFrontCamera
        else _uiState.value.videoMode == VideoMode.Companion
        
        return try {
            val result = cameraService.capturePhoto(
                useFrontCamera = useFront,
                enableFlash = false
            )
            
            if (result.success && result.imageData != null) {
                result.imageData
            } else {
                Log.w(TAG, "拍照失败: ${result.error}")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "拍照异常", e)
            null
        }
    }
    
    private suspend fun injectSystemMessage(text: String) {
        // 系统消息注入上下文，不触发AI回复
        val dialogue = DialogueLine(
            speaker = "system",
            text = text,
            timestamp = System.currentTimeMillis()
        )
        dialogueLines.add(dialogue)
        updateDialogueUI()
        
        Log.d(TAG, "系统消息: $text")
    }
    
    // ========== 来电监控 ==========
    
    private fun startCallingMonitor() {
        callingMonitorJob?.cancel()
        callingMonitorJob = serviceScope.launch {
            delay(8000) // 8秒超时
            
            if (_uiState.value.status == VoiceCallStatus.Calling) {
                Log.d(TAG, "来电超时，自动挂断")
                endCall()
            }
        }
    }
    
    // ========== 通话计时 ==========
    
    private fun startCallTimer() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive) {
                val duration = (System.currentTimeMillis() - callStartTime) / 1000
                _uiState.update { it.copy(callDurationSeconds = duration.toInt()) }
                delay(1000)
            }
        }
    }
    
    // ========== 前台服务通知 ==========
    
    private fun startForeground() {
        val intent = Intent(this, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("openVoiceCallConversationId", conversationId.toString())
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )
        
        val notification = NotificationCompat.Builder(this, VOICE_CALL_NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Elian 通话中")
            .setContentText("点击返回通话界面")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
        
        ServiceCompat.startForeground(
            this,
            1,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or 
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        )
    }
    
    companion object {
        private val _activeConversationId = MutableStateFlow<String?>(null)
        val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()
        
        fun isInCall(): Boolean = _activeConversationId.value != null
        
        /**
         * 停止通话服务
         */
        fun stopService(context: Context) {
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
    }
}