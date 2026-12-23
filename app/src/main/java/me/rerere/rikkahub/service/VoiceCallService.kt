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
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import org.json.JSONArray
import org.json.JSONObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isVoiceCallHidden
import me.rerere.ai.ui.voiceCallSummaryContextText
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
import me.rerere.rikkahub.voice.ActiveCallContext
import me.rerere.rikkahub.voice.VoiceCallManager
import me.rerere.rikkahub.voice.VoiceCallManagerState
import me.rerere.rikkahub.voice.VisionChain
import me.rerere.rikkahub.voice.PaiVoiceClient
import me.rerere.rikkahub.voice.PaiVoiceConfig
import me.rerere.rikkahub.voice.CallHistoryLine
import me.rerere.rikkahub.voice.CallHistoryStore
import me.rerere.rikkahub.voice.CallRecord
import me.rerere.rikkahub.voice.CallRecorder
import me.rerere.tts.provider.TTSProviderSetting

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
    // PaiVoice 打字发送：服务端可能把文字以 transcript 回显，记住原文防重复记行/写回
    private var lastTypedText: String? = null
    private var lastTypedAtMs = 0L
    private var customTtsState: CustomTtsState? = null
    private var visionChain: VisionChain? = null
    // 预览同会话推来的最新帧（CameraX Preview+ImageAnalysis 一起绑，
    // 取帧不再和预览抢摄像头）；没有新鲜帧时回退 CameraService 拍照
    @Volatile private var latestPreviewFrame: ByteArray? = null
    @Volatile private var latestPreviewFrameAtMs = 0L
    // 待带入通话上下文的画面观察/陪伴事件（Eli 忙时先攒着，空闲再触发）
    private var pendingVisionNote: String? = null
    private var lastVisionTriggerAtMs = 0L
    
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
    
    // ========== 通话记录（历史/字幕/录音） ==========
    private var callRecordId: String? = null
    private var callRecorder: CallRecorder? = null
    private var callConversationTitle = ""
    private var callVideo = false
    private var callIncoming = false
    // Eli 主动打来时他自己写的那句来电话语，接通后带给他先开口
    private var incomingReason = ""
    private var incomingGreetingJob: Job? = null
    // PaiVoice 没有系统事件协议，接听首句靠一条静默 text 触发；
    // 这条触发语不显示、不写回窗口，只留他的回复字幕。
    private var suppressPaiVoiceGreetingEcho = false
    private var callAnswered = false
    // 她打来、决策轮他只调了接听工具没说话：接通后补触发他先开口
    private var greetAfterAccept = false
    private var summaryAppended = false
    private var answerDecisionJob: Job? = null
    private var disconnectEnded = false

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
    // 通话中实时动向队列（她切 app/换页面）：只排动向不带显示内容，
    // 他说话/思考期间只入队不打断，空闲后逐条推、一次一条
    private var realtimeContextJob: Job? = null
    private val pendingContextNotes =
        ArrayDeque<Pair<me.rerere.rikkahub.realtime.RealtimeInjection.Category, String>>()
    private var lastContextTriggerAtMs = 0L
    private var lastAssistantMessageId: Uuid? = null
    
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
        liveInstance = this
        super.onCreate()
        Log.d(TAG, "Service创建")
        serviceScope.launch {
            try {
                customTtsState = createCustomTtsState(
                    this@VoiceCallService,
                    settingsStore,
                    overrideProvider = callTtsProvider(),
                )
                // 通话可能已先启动（initVoiceManager 时 TTS 还没创建完），补接入
                customTtsState?.let { voiceManager?.attachTts(it) }
                dbg("TTS_INIT", "customTtsState created OK available=" + customTtsState?.isAvailable?.value)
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
                preAccepted = intent.getBooleanExtra("preAccepted", false),
                incomingReason = intent.getStringExtra("incomingReason").orEmpty(),
            )
        } catch (e: Exception) {
            Log.e(TAG, "启动通话失败", e)
            stopSelf()
        }
        
        return START_NOT_STICKY
    }
    
    override fun onDestroy() {
        if (liveInstance === this) liveInstance = null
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
        usePaiVoice: Boolean = false,
        preAccepted: Boolean = false,
        incomingReason: String = ""
    ) {
        if (isInCall()) {
            Log.w(TAG, "已在通话中")
            return
        }
        
        this.conversationId = conversationId
        // ASR 选了阿里云百炼就走橘瓣本地语音服务（AsrClient 直连百炼），
        // 不走 PaiVoice 服务器识别；其余提供商照旧走 PaiVoice。
        this.usePaiVoice = usePaiVoice &&
            PaiVoiceConfig.load(this).asrProvider != PaiVoiceConfig.ASR_PROVIDER_BAILIAN
        this.generation = 0
        this.callStartTime = System.currentTimeMillis()
        this.aiHungUp = false
        // 通话记录：接通（非来电响铃）才开始录音，挂断时落盘
        this.callRecordId = "call-" + this.callStartTime
        this.callConversationTitle = runCatching { conversation.value.title }.getOrDefault("")
        this.callVideo = videoMode != VideoMode.Off
        this.callIncoming = incomingCall || preAccepted
        this.incomingReason = incomingReason.trim()
        this.incomingGreetingJob?.cancel()
        this.incomingGreetingJob = null
        this.suppressPaiVoiceGreetingEcho = false
        // 楠楠打过来也先响铃：AI 知道来电、自己决定接不接，接了才算通话开始
        this.callAnswered = false
        this.greetAfterAccept = false
        this.isMuted = false
        this.summaryAppended = false
        this.disconnectEnded = false
        
        _activeConversationId.value = conversationId.toString()
        // 通话状态进系统层：响铃先记下，接通后带已通时长（见 ActiveCallContext）
        ActiveCallContext.ringing(
            conversationId = conversationId.toString(),
            callId = this.callRecordId ?: "",
            video = this.callVideo,
            incoming = this.callIncoming,
        )
        
        _uiState.update {
            it.copy(
                status = VoiceCallStatus.Calling,
                isMuted = false,
                isSpeakerOn = true,
                videoMode = videoMode,
                callDurationSeconds = 0,
                dialogue = emptyList()
            )
        }
        
        if (this.usePaiVoice) {
            // PaiVoice：ASR/回复/TTS/视觉都在服务端，本地只推 PCM 和帧
            _uiState.update { it.copy(visionConfigured = true) }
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
        
        // 启动监控任务：先响铃等接听（AI 主动打来等楠楠接，楠楠打来等 AI 决定）
        when {
            preAccepted -> acceptCall()
            incomingCall -> startCallingMonitor()
            else -> startAnswerDecision()
        }
        
        Log.d(TAG, "通话已启动: conversationId=$conversationId, videoMode=$videoMode")
    }
    
    /**
     * 结束通话
     */
    fun endCall(endedBy: String = pendingEndedBy ?: "user") {
        if (!isInCall()) return
        pendingEndedBy = null
        // 挂断即清通话状态，之后的打字聊天不再带通话提示；
        // 通话时长改由聊天框灰字条进上下文（见 voiceCallSummaryContextText）
        if (::conversationId.isInitialized) {
            ActiveCallContext.clear(conversationId.toString(), callRecordId)
        }
        answerDecisionJob?.cancel()
        answerDecisionJob = null
        // 挂断即取消本窗口正在跑的生成：不然他最后一句/待审批工具会一直占着，
        // 通话条和挂断回复排在它后面永远等不到（她挂断没回复的根源之一）。
        if (::conversationId.isInitialized) {
            chatService.cancelGenerationJob(conversationId)
        }
        incomingGreetingJob?.cancel()
        incomingGreetingJob = null
        suppressPaiVoiceGreetingEcho = false

        // 先把这一通的结束事实全部捕获，再清状态：
        // 她挂断后要触发他回复，生成时不能再靠已经清掉的通话状态猜。
        val wasAnswered = callAnswered
        val wasIncoming = callIncoming
        val wasVideo = callVideo
        val durationSeconds = if (wasAnswered) {
            ((System.currentTimeMillis() - callStartTime) / 1000).coerceAtLeast(0)
        } else {
            0L
        }
        val effectiveEndedBy = if (disconnectEnded) "disconnect" else endedBy
        // 全部结束方式都后台明确告诉他并触发回复：她挂断/拒接/取消、
        // 犹豫长时间没接超时取消、他自己挂断、接通后断线。
        // AI 响铃拒接已在 declineByAi 留过话（summaryAppended），不会重复触发。
        // 响铃阶段他自己挂断/断线也要告诉他并触发回复，不能因为没接通就吞掉
        val shouldNotifyReply = effectiveEndedBy == "user" ||
            effectiveEndedBy == "timeout" ||
            effectiveEndedBy == "assistant" ||
            effectiveEndedBy == "disconnect"

        // 聊天框通话条（像微信）：接通过的显示时长，谁挂的都显示；
        // 响铃阶段按拒接/取消/对方已取消显示。AI 拒绝已在 declineByAi 留过条，不重复。
        // notifyReply 时通话条和挂断回复在 ChatService 同一顺序链里落盘，
        // 保证先看到灰字条、再看到他的回复。
        if (!summaryAppended && ::conversationId.isInitialized &&
            (wasAnswered || shouldNotifyReply)
        ) {
            summaryAppended = true
            val kind = if (wasVideo) "视频通话" else "语音通话"
            val summaryText = when {
                wasAnswered -> "$kind ${formatCallDuration(durationSeconds)}"
                effectiveEndedBy == "disconnect" -> "$kind 连接已断开"
                wasIncoming && effectiveEndedBy == "timeout" -> "$kind 对方已取消"
                wasIncoming && effectiveEndedBy == "assistant" -> "$kind 对方已取消"
                wasIncoming -> "$kind 已拒绝"
                effectiveEndedBy == "assistant" -> "$kind 对方已拒绝"
                else -> "$kind 已取消"
            }
            chatService.appendVoiceCallSummary(
                conversationId = conversationId,
                text = summaryText,
                durationSeconds = durationSeconds,
                video = wasVideo,
                incoming = wasIncoming,
                endedBy = effectiveEndedBy,
                // 接通过的等半秒：让 PaiVoice 最后一轮字幕先写回窗口，
                // 挂断回复才能接上完整原文；响铃阶段没有字幕，不用等。
                delayMs = if (wasAnswered) 500 else 0,
                notifyReply = shouldNotifyReply,
                callAnswered = wasAnswered,
            )
        }

        // 挂断悬浮球消失
        CallFloatingBubbleService.dismiss(this)

        // 停止所有任务
        conversationMonitorJob?.cancel()
        timerJob?.cancel()
        cameraJob?.cancel()
        callingMonitorJob?.cancel()
        realtimeContextJob?.cancel()
        realtimeContextJob = null
        synchronized(pendingContextNotes) { pendingContextNotes.clear() }
        lastAssistantMessageId = null
        paiVoiceFrameJob?.cancel()
        paiVoiceFrameJob = null

        // 停止语音管理器 / PaiVoice 客户端（发 hangup 并放麦克风）
        voiceManager?.stopCall()
        voiceManager = null
        flushPendingCallTranscript()
        lastTypedText = null
        paiVoiceClient?.hangup()
        paiVoiceClient = null
        // 通话记录落盘（要在 dialogueLines 清空前；usePaiVoice 还没重置）
        saveCallRecord()
        usePaiVoice = false
        restoreAudioMode()
        
        // 清理视觉链
        visionChain?.release()
        visionChain = null
        latestPreviewFrame = null
        latestPreviewFrameAtMs = 0L
        pendingVisionNote = null
        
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
    
    /** 楠楠打来：响铃期间问 AI 接不接（带当前窗口上下文），超时默认接听。 */
    private fun startAnswerDecision() {
        answerDecisionJob?.cancel()
        val decisionCallId = callRecordId
        val decisionConversationId = conversationId
        answerDecisionJob = serviceScope.launch {
            val decision = withTimeoutOrNull(60_000) {
                chatService.decideVoiceCallAnswer(decisionConversationId, callVideo)
            }
            if (callRecordId != decisionCallId || conversationId != decisionConversationId) return@launch
            if (_uiState.value.status != VoiceCallStatus.Calling) return@launch
            if (decision == null || decision.accept) {
                // 他先说的那句存回同一窗口（VoiceCall 标记：聊天框隐藏、原文进记忆），
                // 接通后通话监控会把它显示为字幕并朗读，是通话第一句。
                val greeting = decision?.message.orEmpty()
                // 只调了接听工具没说话：接通后补一轮让他先开口，别接通了没声
                greetAfterAccept = greeting.isBlank()
                if (greeting.isNotBlank()) {
                    chatService.appendVoiceCallMessages(
                        decisionConversationId,
                        listOf(
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = listOf(UIMessagePart.Text(greeting)),
                                annotations = listOf(
                                    UIMessageAnnotation.VoiceCall(decisionCallId ?: "")
                                ),
                            )
                        ),
                    )
                    if (usePaiVoice) {
                        // PaiVoice 后端生成不走本地监控，字幕先显示这句
                        dialogueLines.add(DialogueLine(speaker = "assistant", text = greeting))
                        updateDialogueUI()
                    }
                }
                acceptCall()
            } else {
                declineByAi(decision.message)
            }
        }
    }

    /** AI 选择不接：通话页显示拒绝+他留的话，聊天框留通话条，他的话也进聊天。 */
    private fun declineByAi(message: String) {
        ActiveCallContext.clear(conversationId.toString(), callRecordId)
        // 让她看清拒接留言后自动收尾：不清理的话 activeConversationId 还占着，
        // 下次拨打会被当成已有通话忽略。通话条已留，endCall 不会重复写。
        serviceScope.launch {
            delay(3500)
            if (_uiState.value.status == VoiceCallStatus.Error) {
                endCall(endedBy = "assistant")
            }
        }
        val text = message.ifBlank { "现在不想接" }
        _uiState.update {
            it.copy(status = VoiceCallStatus.Error, errorMessage = "对方已拒绝：$text")
        }
        if (!summaryAppended) {
            summaryAppended = true
            ActiveCallContext.recordEnded(
                conversationId = conversationId.toString(),
                summaryText = (if (callVideo) "视频通话" else "语音通话") + " 对方已拒绝",
                video = callVideo,
                incoming = false,
                endedBy = "assistant",
                answered = false,
            )
            // 通话条和留言一次按顺序写入：先显示「对方已拒绝」，再显示他留的话，
            // 不让两个异步追加抢顺序。留言原文进上下文和记忆钩子。
            chatService.appendVoiceCallMessages(
                conversationId,
                listOf(
                    UIMessage(
                        role = MessageRole.SYSTEM,
                        parts = listOf(
                            UIMessagePart.Text(
                                (if (callVideo) "视频通话" else "语音通话") + " 对方已拒绝"
                            )
                        ),
                        annotations = listOf(
                            UIMessageAnnotation.VoiceCallSummary(
                                video = callVideo,
                                incoming = false,
                                endedBy = "assistant",
                            )
                        ),
                    ),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text(text)),
                    ),
                ),
            )
        }
    }

    /**
     * 接听来电
     */
    fun acceptCall() {
        if (_uiState.value.status != VoiceCallStatus.Calling) return
        
        callingMonitorJob?.cancel()

        // 接通才开始计时/录音，响铃时间不算通话时长
        callAnswered = true
        // 两条路径接通都先把音频路由切到通话模式（免提默认开）
        applyCallAudioRoute()
        callStartTime = System.currentTimeMillis()
        ActiveCallContext.answered(
            conversationId = conversationId.toString(),
            callId = callRecordId ?: "",
            video = _uiState.value.isVideoOn,
            incoming = callIncoming,
            answeredAtMs = callStartTime,
        )
        startCallRecorder()

        _uiState.update { it.copy(status = VoiceCallStatus.Listening) }

        startCallTimer()
        // 通话悬浮球：接通就挂上（通话页上自动藏，切去别处露出来），挂断消失
        CallFloatingBubbleService.show(this, conversationId.toString(), callStartTime)
        // 通话中她切 app/换页面/打字/来通知，实时动向进通话上下文。
        // 本地路径触发通话内生成，PaiVoice 路径静默 text 递给后端。
        startRealtimeCallContext()

        val micGranted = checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            _uiState.update {
                it.copy(errorMessage = "没有麦克风权限，他听不见你说话；可以打字，或去系统设置给橘瓣开麦克风权限后重新拨打。")
            }
        }
        // Eli 主动打来、她刚接听：他要知道已经接通，并由他先开口，
        // 回复直接进通话界面字幕。她打来、AI 决定接听那条不走这里，
        // 决策轮已经先说了一句，避免接通后重复问候。
        val shouldGreetAfterAnswer = callIncoming || greetAfterAccept
        val greetingReason = if (callIncoming) incomingReason else ""
        if (usePaiVoice) {
            startPaiVoiceClient()
            if (shouldGreetAfterAnswer) {
                triggerPaiVoiceIncomingGreeting(greetingReason, incoming = callIncoming)
            }
        } else {
            val acceptedCallId = callRecordId
            serviceScope.launch {
                voiceManager?.startCall()
                // 语音管理器启动后再监控回复：她拨来时他先说的那句已存进窗口，
                // 监控一开始就会显示并朗读；太早监控会因管理器未 active 把第一句吞掉。
                if (callRecordId == acceptedCallId && _uiState.value.isConnected) {
                    startConversationMonitor()
                    if (shouldGreetAfterAnswer) {
                        triggerLocalIncomingGreeting(
                            callId = acceptedCallId ?: "",
                            reason = if (callIncoming) greetingReason
                            else "这通电话是她打给你的，你刚刚接听了。",
                        )
                    }
                }
            }
        }
        
        Log.d(TAG, "来电已接听")
    }
    
    /**
     * 本地语音路径：她接听 Eli 来电后触发他先开口。
     * 回复带 VoiceCall 标记存回同一窗口，通话监控随即显示字幕并朗读；
     * 她若抢先说话/打字，ChatService 会作废这句问候，她那轮照常回复。
     */
    private fun triggerLocalIncomingGreeting(callId: String, reason: String) {
        if (!callAnswered || !isInCall() || callRecordId != callId) return
        generation++
        val greetingGeneration = generation
        ttsSentLength = 0
        lastAssistantText = ""
        voiceManager?.setThinking(true)
        _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
        val note = if (reason.isNotBlank()) {
            "你打来时想说的是：「$reason」。"
        } else {
            "这通电话是你主动打给她的。"
        }
        val job = chatService.triggerVoiceCallContextReply(
            conversationId = conversationId,
            contextNote = note,
            callId = callId,
            mustReply = true,
        )
        incomingGreetingJob = job
        job.invokeOnCompletion {
            if (incomingGreetingJob === job) incomingGreetingJob = null
            // 她已经抢先开口时 generation 已变，不把她那轮的思考状态清掉；
            // 问候正常落盘时监控会切到朗读，这里只兜底生成失败/被作废。
            if (callRecordId == callId && generation == greetingGeneration &&
                _uiState.value.status == VoiceCallStatus.Processing
            ) {
                voiceManager?.setThinking(false)
                _uiState.update { it.copy(status = VoiceCallStatus.Listening) }
            }
        }
    }

    /**
     * PaiVoice 路径没有系统事件协议：用一条静默 text 触发后端先开口。
     * 触发语不记字幕、不写回窗口；后端 reply_text/TTS 照常进通话界面，
     * 生成结束只把他的回复写回同一窗口。
     */
    private fun triggerPaiVoiceIncomingGreeting(reason: String, incoming: Boolean = true) {
        val instruction = buildString {
            if (incoming) {
                append("[后台静默带入，她看不见这一段] 她刚刚接听了你打来的电话，电话已经接通。")
            } else {
                append("[后台静默带入，她看不见这一段] 她给你打来电话，你刚刚接听了，电话已经接通。")
            }
            if (reason.isNotBlank()) append("你打来时想说的是：「$reason」。")
            append(
                "现在必须由你先开口，结合刚才的上下文自然地说一两句短话；" +
                    "不要提这段提示，不要假装她已经先说话。"
            )
        }
        suppressPaiVoiceGreetingEcho = true
        lastTypedText = instruction
        lastTypedAtMs = System.currentTimeMillis()
        _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
        paiVoiceClient?.sendTextAfterStart(instruction)
    }

    /** 开始录音并把麦克风分流接上（本地/PaiVoice 两条路径都录自己的声音）。 */
    private fun startCallRecorder() {
        val id = callRecordId ?: return
        if (callRecorder != null) return
        val recorder = CallRecorder(this, id)
        callRecorder = recorder
        voiceManager?.onMicPcm = { chunk -> recorder.writePcm(chunk) }
        paiVoiceClient?.onMicPcm = { chunk -> recorder.writePcm(chunk) }
    }

    /** 挂断落盘：没接通（拒接/超时）或完全没内容的不存。 */
    private fun saveCallRecord() {
        val recorder = callRecorder
        callRecorder = null
        voiceManager?.onMicPcm = null
        paiVoiceClient?.onMicPcm = null
        val id = callRecordId
        callRecordId = null
        if (!callAnswered || id == null) {
            recorder?.abort()
            return
        }
        val lines = dialogueLines
            .filter { it.text.isNotBlank() }
            .map { CallHistoryLine(speaker = it.speaker, text = it.text, atMs = it.timestamp) }
        val recordingFile = recorder?.finish()
        if (lines.isEmpty() && recordingFile == null) return
        val title = callConversationTitle.ifBlank {
            runCatching { conversation.value.title }.getOrDefault("")
        }
        val record = CallRecord(
            id = id,
            conversationId = if (::conversationId.isInitialized) conversationId.toString() else "",
            conversationTitle = title,
            startedAtMs = callStartTime,
            endedAtMs = System.currentTimeMillis(),
            video = callVideo,
            incoming = callIncoming,
            backend = if (usePaiVoice) "PaiVoice" else "本地语音",
            lines = lines,
            recordingFile = recordingFile,
        )
        // 写文件放后台，不卡挂断
        Thread { CallHistoryStore.save(this, record) }.start()
    }

    /**
     * 拒绝来电
     */
    fun rejectCall() {
        endCall(endedBy = "user")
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
        val next = !_uiState.value.isSpeakerOn
        _uiState.update { it.copy(isSpeakerOn = next) }
        applyCallAudioRoute()
        Log.d(TAG, "免提状态: $next")
    }

    /**
     * 通话音频路由：MODE_IN_COMMUNICATION + 免提开关。
     * 本地路径（百炼 ASR + 内置 TTS）之前没设通话模式，
     * isSpeakerphoneOn 单独拨无效，免提开关等于摆设；两条路径统一走这里。
     * 关免提走听筒、开免提走扬声器，接通和切换时都重新应用。
     */
    private fun applyCallAudioRoute() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = _uiState.value.isSpeakerOn
        } catch (e: Exception) {
            Log.w(TAG, "音频路由设置失败", e)
        }
    }
    
    /**
     * 通话中打字发送：不说话也能和他说，他仍走通话文本+TTS 回复。
     * 本地路径和开口说话走同一条 processUserInput：同一窗口会话生成、
     * 带 VoiceCall 标记（原文进 Supabase/Serein、能调工具、聊天框隐藏）。
     * AI 正在说/想时发送 = 打断当轮（停播 + sendMessage 取消旧生成），
     * 和开口打断一个意思。PaiVoice 路径发协议 text 消息，回复字幕/TTS 照旧，
     * 用户行先记下、回复完整后成对写回窗口（同样带 VoiceCall 标记）。
     * 返回是否已接受发送（未接通/已断开时 false，界面保留输入内容）。
     */
    fun sendTypedText(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isBlank() || !callAnswered) return false
        val status = _uiState.value.status
        if (status != VoiceCallStatus.Listening &&
            status != VoiceCallStatus.Processing &&
            status != VoiceCallStatus.Speaking
        ) return false

        dialogueLines.add(DialogueLine(speaker = "user", text = text))
        updateDialogueUI()
        dbg("TYPED INPUT", "paiVoice=" + usePaiVoice + " status=" + status + " text=" + text.take(60))

        if (usePaiVoice) {
            // 上一轮还没回复就打字发新一轮，先把上一轮成对写回
            flushPendingCallTranscript()
            pendingCallUserText = text
            lastTypedText = text
            lastTypedAtMs = System.currentTimeMillis()
            // sendText 内部停掉当前播放并切 thinking，服务端回复走 reply_text+TTS
            paiVoiceClient?.sendText(text)
            _uiState.update { it.copy(status = VoiceCallStatus.Processing, errorMessage = null) }
        } else {
            if (status == VoiceCallStatus.Speaking || status == VoiceCallStatus.Processing) {
                voiceManager?.interruptSpeaking()
            }
            serviceScope.launch { processUserInput(text) }
        }
        return true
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
        if (next != VideoMode.Off) callVideo = true
        // 开关摄像头后，下一轮生成带的是当前语音/视频状态
        ActiveCallContext.updateVideo(
            conversationId.toString(), callRecordId ?: "", next != VideoMode.Off
        )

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
            pendingVisionNote = null
        } else if (visionChain == null) {
            // 语音通话中途开摄像头：视觉链还没建，补建（内部会 startCameraCapture）
            initVisionChain()
        } else if (cameraJob == null || cameraJob?.isActive != true) {
            startCameraCapture()
        }
        
        Log.d(TAG, "视频模式切换: $current -> $next")
    }

    /** 前后摄像头翻转：预览和取帧共用 isFrontCamera，不再各拍各的。 */
    fun switchCamera() {
        _uiState.update { it.copy(isFrontCamera = !it.isFrontCamera) }
        // 旧帧是另一个摄像头拍的，作废，免得他看到翻转前的画面
        latestPreviewFrame = null
        latestPreviewFrameAtMs = 0L
    }

    /** 通话页预览同会话 ImageAnalysis 推来的帧（已缩到适合视觉模型的尺寸）。 */
    fun onPreviewFrame(jpeg: ByteArray) {
        if (!_uiState.value.isVideoOn) return
        latestPreviewFrame = jpeg
        latestPreviewFrameAtMs = System.currentTimeMillis()
    }
    
    // ========== 初始化模块 ==========

    /**
     * 本地通话（百炼 ASR）实际朗读用的 TTS 配置。
     *
     * 之前这里走橘瓣全局选中的 TTS provider，单独「语音通话设置」页里
     * 填的 ElevenLabs 模型/声音/语速/稳定性全被忽略：她在那页选了
     * eleven_v4_turbo、调了语速，通话却还在用全局的旧模型，
     * 情绪标签自然读不出来、语速也不变。现在只要那页填了钥匙和声音 ID，
     * 本地通话就用那页的配置；没填才回退全局 provider。
     */
    private fun callTtsProvider(): TTSProviderSetting.ElevenLabs? {
        val config = PaiVoiceConfig.load(this)
        if (config.ttsApiKey.isBlank() || config.ttsVoiceId.isBlank()) return null
        // 设置页地址默认 https://api.elevenlabs.io（无 /v1），
        // provider 拼的是 {base}/text-to-dialogue，需要补 /v1；
        // 自定义代理地址已带路径时原样用。
        var baseUrl = config.ttsUrl.trim().trimEnd('/')
            .removeSuffix("/text-to-speech")
            .removeSuffix("/text-to-dialogue")
        if (!baseUrl.endsWith("/v1")) {
            val afterScheme = baseUrl.substringAfter("://", baseUrl)
            if (!afterScheme.contains('/')) baseUrl = "$baseUrl/v1"
        }
        val provider = TTSProviderSetting.ElevenLabs(
            name = "通话 ElevenLabs",
            apiKey = config.ttsApiKey,
            baseUrl = baseUrl,
            voiceId = config.ttsVoiceId,
            modelId = config.ttsModel,
            stability = config.ttsStability,
            similarityBoost = config.ttsSimilarityBoost,
            speed = config.ttsSpeed,
            style = config.ttsStyle,
            useSpeakerBoost = config.ttsUseSpeakerBoost,
        )
        dbg(
            "TTS_CONFIG",
            "model=" + provider.modelId + " speed=" + provider.speed +
                " stability=" + provider.stability
        )
        return provider
    }

    private fun initVoiceManager() {
        // 每次通话刷新一遍：设置页刚改的模型/语速立刻生效，
        // 不用等 Service 重建。没填单独配置时保持全局 provider 不动。
        callTtsProvider()?.let { customTtsState?.updateProvider(it) }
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
                        amplitudes = (it.amplitudes + state.amplitude).takeLast(60),
                        isMuted = state.isMuted,
                        emotion = state.emotion
                    )
                }
            },
            // 必须传：不传默认 null，分句回调 enqueueText 全是空操作，回复只出字不播
            customTtsState = customTtsState
        )
        // 录音器可能在 init 之前就建好了（去电路径），这里补接分流
        callRecorder?.let { recorder -> voiceManager?.onMicPcm = { recorder.writePcm(it) } }
        dbg("TTS_INIT", "voiceManager ttsAttached=" + (customTtsState != null))
        
        // 配置API Keys：设置页选了百炼就用设置页自由填的地址/模型/钥匙，
        // 没选则回退旧的 voice_config。
        val prefs = getSharedPreferences("voice_config", MODE_PRIVATE)
        val paiConfig = PaiVoiceConfig.load(this)
        if (paiConfig.asrProvider == PaiVoiceConfig.ASR_PROVIDER_BAILIAN) {
            voiceManager?.configure(
                qwenKey = paiConfig.asrApiKey,
                asrModel = paiConfig.asrModel,
                asrWsUrl = paiConfig.asrUrl
            )
        } else {
            voiceManager?.configure(
                qwenKey = prefs.getString("qwen_key", "") ?: "",
                elevenKey = prefs.getString("eleven_key", "") ?: "",
                voiceId = prefs.getString("eleven_voice", "") ?: ""
            )
        }
    }
    
    private fun initVisionChain() {
        val chain = VisionChain()
        // 按 VisionChain 源码设计：视觉模型降级链来自设置页「视觉模型配置」
        // （vision_config/backends，和 SettingVisionPage 同一份存储），
        // 之前从没加载过，backends 一直为空、他什么都看不到。
        chain.backends = loadVisionBackends()
        chain.listener = object : VisionChain.Listener {
            override fun onObservation(description: String) {
                handleVisionNote("你刚从画面里看到：$description", description)
            }

            override fun onCompanionEvent(kind: String, text: String) {
                handleVisionNote("陪伴模式画面事件：$text", text)
            }
        }
        visionChain = chain
        _uiState.update { it.copy(visionConfigured = chain.isEnabled) }
        dbg("VISION", "backends=" + chain.backends.size + " enabled=" + chain.isEnabled)
        if (!chain.isEnabled) {
            Log.w(TAG, "未配置视觉模型，视频只有预览，他看不到画面")
        }
        startCameraCapture()
    }

    private fun loadVisionBackends(): List<VisionChain.VisionBackend> {
        val prefs = getSharedPreferences("vision_config", MODE_PRIVATE)
        val json = prefs.getString("backends", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    if (!obj.optBoolean("enabled", true)) continue
                    val backend = VisionChain.VisionBackend(
                        name = obj.optString("name"),
                        baseUrl = obj.optString("baseUrl").trim().trimEnd('/'),
                        apiKey = obj.optString("apiKey").trim(),
                        model = obj.optString("model").trim(),
                    )
                    // 占位配置（没填 Key/地址/模型）不算配好
                    if (backend.baseUrl.isNotBlank() && backend.apiKey.isNotBlank() &&
                        backend.model.isNotBlank()
                    ) add(backend)
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 画面观察/陪伴事件进通话上下文：只进系统层、不补 user 触发消息
     * （不让他以为是她说的），他可自然开口也可回「·」不说话。
     * 忙时（在想/在说/有排队输入）先攒着，采集循环里空闲了再带。
     */
    private fun handleVisionNote(note: String, displayText: String) {
        // listener 可能在 VisionChain 的 IO 线程回调，统一切回服务主线程串行处理
        serviceScope.launch {
            _uiState.update { it.copy(lastFrameDescription = displayText) }
            pendingVisionNote = note
            dbg("VISION", note.take(80))
            maybeTriggerVisionReply()
        }
    }

    private fun maybeTriggerVisionReply() {
        val note = pendingVisionNote ?: return
        if (!callAnswered || !isInCall() || usePaiVoice) return
        // 接听首句还没说完时不让画面观察抢先触发第二轮
        if (incomingGreetingJob?.isActive == true) return
        // 他说话/思考/TTS 还在播时只攒着，不触发打断（同动向队列）
        if (_uiState.value.status != VoiceCallStatus.Listening) return
        if (pendingQueue.isNotEmpty()) return
        if (voiceManager?.state?.value?.isSpeaking == true) return
        if (voiceManager?.state?.value?.isThinking == true) return
        if (customTtsState?.isSpeaking?.value == true) return
        val now = System.currentTimeMillis()
        if (now - lastVisionTriggerAtMs < 15_000) return
        pendingVisionNote = null
        lastVisionTriggerAtMs = now
        generation++
        ttsSentLength = 0
        lastAssistantText = ""
        chatService.triggerVoiceCallContextReply(
            conversationId = conversationId,
            contextNote = note,
            callId = callRecordId ?: "",
            videoObservation = true,
        )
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
                    // 接听首句的静默触发语回显：不记字幕、不挂 pending，
                    // 只留后端生成的回复。
                    if (suppressPaiVoiceGreetingEcho &&
                        text.startsWith("[后台静默带入")
                    ) {
                        suppressPaiVoiceGreetingEcho = false
                        lastTypedText = null
                        return
                    }
                    // 打字发送的回显：发送时已记行+挂 pending，这里跳过防重复
                    if (text == lastTypedText &&
                        System.currentTimeMillis() - lastTypedAtMs < 15_000
                    ) {
                        lastTypedText = null
                        return
                    }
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
                    disconnectEnded = true
                    flushPendingCallTranscript()
                    paiVoiceFrameJob?.cancel()
                    paiVoiceFrameJob = null
                    // 断线当下就结束通话：后台明确告诉他连接已断开并触发回复，
                    // 不能等她点挂断——她直接退出页面时他就永远不知道断了。
                    // 通话页收到事件自动退回聊天，他的回复会留在聊天里。
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        if (isInCall()) {
                            endCall(endedBy = "disconnect")
                            _aiHangUpEvent.value = System.currentTimeMillis()
                        }
                    }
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
        // 录音器可能在 init 之前就建好了（去电路径），这里补接分流
        callRecorder?.let { recorder -> paiVoiceClient?.onMicPcm = { recorder.writePcm(it) } }
    }

    /** 把待写回的一轮字幕追加进当前窗口（不触发新生成）。 */
    private fun flushPendingCallTranscript() {
        val userText = pendingCallUserText?.takeIf { it.isNotBlank() }
        val replyText = pendingCallReplyText?.takeIf { it.isNotBlank() }
        pendingCallUserText = null
        pendingCallReplyText = null
        if (userText == null && replyText == null) return
        if (!::conversationId.isInitialized) return
        val voiceAnnotation = listOf(UIMessageAnnotation.VoiceCall(callRecordId ?: ""))
        val messages = mutableListOf<UIMessage>()
        userText?.let {
            messages += UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(it)),
                annotations = voiceAnnotation,
            )
        }
        replyText?.let {
            messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(it)),
                annotations = voiceAnnotation,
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
        val recentMessages = conv.currentMessages.takeLast(20)
        // 历史里的通话时长条不混进对话消息，改拼进 system_prompt 让后端 AI 看到
        val summaryContext = recentMessages
            .mapNotNull { it.voiceCallSummaryContextText() }
            .joinToString("\n\n")
        recentMessages.forEach { msg ->
            if (msg.voiceCallSummaryContextText() != null) return@forEach
            val rawText = msg.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }.trim()
            if (rawText.isBlank()) return@forEach
            // 通话原文带标识发给后端，分清通话里说的和打字聊的
            val text = if (msg.isVoiceCallHidden) {
                when (msg.role) {
                    MessageRole.USER -> "[通话中·她说的话] $rawText"
                    MessageRole.ASSISTANT -> "[通话中·你说的话] $rawText"
                    else -> rawText
                }
            } else {
                rawText
            }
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
        val baseSystemPrompt = conv.customSystemPrompt?.takeIf { it.isNotBlank() }
            ?: assistant?.systemPrompt?.takeIf { it.isNotBlank() }
        // 后端接通时一次性收到：历史通话条 + 当前通话状态（语音/视频、计时从 00:00 开始），
        // 让他知道这会儿是在打电话、回复按通话来
        val systemPrompt = listOfNotNull(
            baseSystemPrompt,
            summaryContext.takeIf { it.isNotBlank() },
            ActiveCallContext.connectedPromptForBackend(
                video = _uiState.value.isVideoOn,
                incoming = callIncoming,
            ).trim(),
            if (callIncoming && incomingReason.isNotBlank()) {
                "这通电话是你主动打给她的，你打来时想说的是：「$incomingReason」。" +
                    "她接听后由你先开口，不要等她先说话。"
            } else {
                null
            },
        ).joinToString("\n\n")
        if (systemPrompt.isNotBlank()) context.put("system_prompt", systemPrompt)
        return chat to context
    }

    private fun startPaiVoiceClient() {
        applyCallAudioRoute()
        paiVoiceClient?.setMuted(isMuted)
        paiVoiceClient?.start(initialVideo = _uiState.value.isVideoOn)
        if (_uiState.value.isVideoOn) {
            paiVoiceClient?.setVideoMode(
                companion = _uiState.value.videoMode == VideoMode.Companion
            )
            startPaiVoiceFrameLoop()
        }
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
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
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
        // 同一窗口会话生成：MCP/本地/插件工具、Supabase/Serein 原文记录都和打字聊天一样，
        // 只带通话标记让聊天框隐藏原文（通话界面字幕照常显示）
        chatService.sendMessage(
            conversationId = conversationId,
            content = listOf(UIMessagePart.Text(text)),
            annotations = listOf(UIMessageAnnotation.VoiceCall(callRecordId ?: "")),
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
                if (lastMessage.role != MessageRole.ASSISTANT) return@collect
                // 只念本通电话的回复，接通前历史消息不念
                val isThisCall = lastMessage.annotations.any {
                    it is UIMessageAnnotation.VoiceCall && it.callId == callRecordId
                }
                if (!isThisCall) return@collect

                // 新的一条回复（比如实时动向触发的主动开口）：重置朗读进度，
                // 不然 ttsSentLength 还停在上一条的长度上，新回复会被当成已念完
                if (lastMessage.id != lastAssistantMessageId) {
                    lastAssistantMessageId = lastMessage.id
                    ttsSentLength = 0
                    lastAssistantText = ""
                }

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
        if (lastAssistant != null && fullText.startsWith(lastAssistant.text) &&
            System.currentTimeMillis() - lastAssistant.timestamp < 10000
        ) {
            // 同一轮回复的流式续写，更新文字（打断后的新回复另起一行，不覆盖上一行）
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
            while (isActive && _uiState.value.videoMode != VideoMode.Off) {
                // 响铃还没接通不采集：接通了才让他看画面
                if (callAnswered) {
                    try {
                        val jpeg = captureCurrentFrame()
                        val chain = visionChain
                        if (jpeg != null && chain != null && chain.isEnabled) {
                            when (_uiState.value.videoMode) {
                                // 实时：画面变了且过了最小间隔才描述（VisionChain.shouldDescribe
                                // 内部做变化检测+节流），描述经 listener 进通话上下文
                                VideoMode.Live -> {
                                    if (chain.shouldDescribe(jpeg)) {
                                        chain.describe(jpeg)?.let { desc ->
                                            chain.listener?.onObservation(desc)
                                        }
                                    }
                                }
                                // 陪伴：按源码走 processCompanionFrame 状态机
                                // （离开/回来/手势/久坐），事件经 listener 进上下文
                                VideoMode.Companion -> chain.processCompanionFrame(jpeg)
                                VideoMode.Off -> Unit
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.e(TAG, "摄像头采集失败", e)
                    }
                    // 忙时攒下的画面观察，空闲了补带
                    maybeTriggerVisionReply()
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

        // 预览同会话推来的新鲜帧优先：预览开着时再用 Camera2 单独拍照
        // 会抢同一个摄像头、多数机型直接失败（他看不到画面的主因之一）
        val pushed = latestPreviewFrame
        if (pushed != null &&
            System.currentTimeMillis() - latestPreviewFrameAtMs < 2_000
        ) {
            return pushed
        }

        val useFront = _uiState.value.isFrontCamera
        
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
    
    // ========== 来电监控 ==========
    
    private fun startCallingMonitor() {
        callingMonitorJob?.cancel()
        callingMonitorJob = serviceScope.launch {
            delay(30_000) // 与来电页一致：犹豫 30 秒没接，他取消
            
            if (_uiState.value.status == VoiceCallStatus.Calling) {
                Log.d(TAG, "来电超时，自动挂断")
                endCall(endedBy = "timeout")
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
                delay(250)
            }
        }
    }

    /**
     * 通话中实时动向队列：订阅实时注入的直播流，她切 app/换页面/回桌面/
     * 回橘瓣、在别的软件打字聊天、来系统通知，只把「她的动向」排进队列
     * （聊天原文/打字内容/通知正文等显示内容不进队列；心潮单独走桥）。
     * 他说话、思考、TTS 还在播、或有她排队的话没处理时，动向只排队，
     * 绝不触发新一轮打断他；等他说完且空闲稳定下来，才推队首一条，
     * 其余留在队列里，间隔至少 15 秒再推下一条，不一下子全发。
     * 落盘记录不被这一轮吃掉（见 triggerVoiceCallContextReply），
     * 他沉默时她下一句话那轮注入块还会逐条带上，不会丢。
     */
    private fun startRealtimeCallContext() {
        realtimeContextJob?.cancel()
        synchronized(pendingContextNotes) { pendingContextNotes.clear() }
        lastContextTriggerAtMs = 0L
        realtimeContextJob = serviceScope.launch {
            launch {
                me.rerere.rikkahub.realtime.RealtimeInjection.liveRecords.collect { record ->
                    // 只推她的动向，不推显示内容；后端（心潮）不进动向队列
                    val note = me.rerere.rikkahub.realtime.RealtimeInjection
                        .movementOnlyText(record) ?: return@collect
                    synchronized(pendingContextNotes) {
                        // 只是出去又马上回来、中间没打字没通知：当没发生，
                        // 队列里的纯切软件动向一并作废，不打扰他
                        if (note == "她刚切回橘瓣" && pendingContextNotes.isNotEmpty() &&
                            pendingContextNotes.all {
                                it.first == me.rerere.rikkahub.realtime
                                    .RealtimeInjection.Category.APP_SWITCH
                            }
                        ) {
                            pendingContextNotes.clear()
                        } else if (pendingContextNotes.lastOrNull()?.second != note) {
                            // 连续相同的动向只排一条（整屏快照不能刷屏排队）
                            pendingContextNotes.addLast(record.category to note)
                            // 队列精简：最多攒 12 条，超了丢最旧的
                            while (pendingContextNotes.size > 12) {
                                pendingContextNotes.removeFirst()
                            }
                        }
                    }
                    dbg("CALL CTX QUEUE", note)
                }
            }
            // 他忙到什么时候：说话/思考/播放/排队输入一停，空闲稳定 4 秒才推，
            // 免得句与句的间隙把动向塞进去打断他还没说完的话
            var lastBusyAtMs = System.currentTimeMillis()
            while (isActive) {
                delay(1500)
                if (!callAnswered || !isInCall()) {
                    lastBusyAtMs = System.currentTimeMillis()
                    continue
                }
                val busy = _uiState.value.status != VoiceCallStatus.Listening ||
                    pendingQueue.isNotEmpty() ||
                    incomingGreetingJob?.isActive == true ||
                    voiceManager?.state?.value?.isSpeaking == true ||
                    voiceManager?.state?.value?.isThinking == true ||
                    customTtsState?.isSpeaking?.value == true
                if (busy) {
                    // 他在说话/思考：动向只排队，不触发、不打断
                    lastBusyAtMs = System.currentTimeMillis()
                    continue
                }
                val now = System.currentTimeMillis()
                if (now - lastBusyAtMs < 4_000) continue
                if (now - lastContextTriggerAtMs < 15_000) continue
                // 一次只推队首一条，其余留在队列里等下一轮
                val head = synchronized(pendingContextNotes) {
                    if (pendingContextNotes.isEmpty()) null
                    else pendingContextNotes.removeFirst()
                } ?: continue
                lastContextTriggerAtMs = now
                val contextNote = head.second + "。"
                if (usePaiVoice) {
                    // PaiVoice 没有系统事件通道：静默 text 递动向，触发语
                    // 不记字幕不写回窗口，只留他的回复（同接听首句机制）。
                    val instruction = "[后台静默带入，她看不见这一段] " +
                        "你们正在通话，这是她此刻的动向：$contextNote" +
                        "这不是她说的话，她没有在等你回复。自然地心里有数即可，" +
                        "不要复述，不要猜具体内容；想开口就简短自然地说，" +
                        "不想开口只回一个「·」。"
                    flushPendingCallTranscript()
                    suppressPaiVoiceGreetingEcho = true
                    lastTypedText = instruction
                    lastTypedAtMs = System.currentTimeMillis()
                    _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
                    paiVoiceClient?.sendTextAfterStart(instruction)
                } else {
                    generation++
                    ttsSentLength = 0
                    lastAssistantText = ""
                    chatService.triggerVoiceCallContextReply(
                        conversationId = conversationId,
                        contextNote = contextNote,
                        callId = callRecordId ?: "",
                    )
                }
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
    
    private fun formatCallDuration(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    companion object {
        /** AI 用 end_voice_call 工具挂断时先记下，endCall 据此写通话条。 */
        @Volatile var pendingEndedBy: String? = null

        // 活着的服务实例：通话页 bind 着服务时 stopService 停不掉它
        // （bound+started 两个条件都解除才 onDestroy），AI 挂断必须
        // 直接调实例 endCall，不然他调了工具电话也不挂。
        @Volatile private var liveInstance: VoiceCallService? = null

        /** AI 主动挂断事件（时间戳），通话页收到后自动退回聊天。 */
        private val _aiHangUpEvent = MutableStateFlow(0L)
        val aiHangUpEvent: StateFlow<Long> = _aiHangUpEvent.asStateFlow()

        fun requestAiHangUp(context: Context): Boolean {
            val instance = liveInstance
            if (instance == null || !isInCall()) return false
            pendingEndedBy = "assistant"
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                instance.endCall(endedBy = "assistant")
                _aiHangUpEvent.value = System.currentTimeMillis()
            }
            return true
        }

        private val _activeConversationId = MutableStateFlow<String?>(null)
        val activeConversationId: StateFlow<String?> = _activeConversationId.asStateFlow()

        /** 通话界面当前是否在前台可见（VoiceCallPage 生命周期上报），悬浮球据此藏/露。 */
        private val _callPageVisible = MutableStateFlow(false)
        val callPageVisible: StateFlow<Boolean> = _callPageVisible.asStateFlow()

        fun setCallPageVisible(visible: Boolean) {
            _callPageVisible.value = visible
        }
        
        fun isInCall(): Boolean = _activeConversationId.value != null
        
        /**
         * 停止通话服务
         */
        fun stopService(context: Context) {
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
    }
}