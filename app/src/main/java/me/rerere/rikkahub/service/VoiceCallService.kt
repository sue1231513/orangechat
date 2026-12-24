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
import me.rerere.ai.ui.isVoiceCallMessage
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
    // PaiVoice 接通首句写回时聊天框也显示（同本地路径 showInChat）
    private var pendingCallReplyShowInChat = false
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
    private var visionReplyJob: Job? = null
    // PaiVoice 服务端模式/本地播放分开记：句间 playing=false 不能把
    // thinking/speaking 误判成聆听，画面/查岗静默 text 会打断后端生成
    @Volatile private var paiVoiceServerMode = ""
    @Volatile private var paiVoicePlaying = false
    @Volatile private var lastPreviewFrameDbgAtMs = 0L
    @Volatile private var previewFrameCount = 0L
    private var lastVisionNoFrameDbgAtMs = 0L
    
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
    // 她打来、决策轮结束（接听/超时默认接听）：接通后触发他先开口
    private var greetAfterAccept = false
    // 响铃决策句原文：接通首句提示里明说不要重复这句。
    // 决策句落盘是异步的，接通首句生成读历史时可能还没落进去，
    // 只靠历史防重复会漏，所以原文随触发一起带过去。
    private var lastRingingDecisionText = ""
    // 通话监控已朗读进度（按消息 id）：问候后紧跟别的话也不漏念
    private val spokenTextById = mutableMapOf<Uuid, String>()
    private var lastDialogueAssistantMessageId: Uuid? = null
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
    // 通话中动向取消推送/排队（激进模式通话外照常）：改一分钟
    // 没回话查岗计时。接通开始计，她说话/打字重置，挂断取消，
    // 同一段沉默只触发一次，他忙时等空闲不打断。
    private var callIdleCheckJob: Job? = null
    private var lastUserInputAtMs = 0L
    private var idleCheckTriggeredForSilence = false
    private var lastAssistantMessageId: Uuid? = null
    
    // ========== 来电状态 ==========
    private var aiHungUp = false
    
    // ========== Service生命周期 ==========
    
    override fun onBind(intent: Intent?): IBinder = VoiceCallBinder()
    
    inner class VoiceCallBinder : Binder() {
        fun getService(): VoiceCallService = this@VoiceCallService
    }
    
    private val dbgId = java.util.concurrent.atomic.AtomicInteger(9700)
    private val dbgLastAt = mutableMapOf<String, Long>()
    @Volatile private var dbgChannelReady = false
    @Volatile private var lastPaiLevelAt = 0L
    private fun dbg(title: String, msg: String) {
        // 调试通知节流 1 秒：流式 chunk 每块都发系统通知会抢主线程，
        // 是通话说几句后开始卡的来源之一。调试通知保留，只降频。
        // 节流键带消息类别（数字归一）：同为 VISION 的 config/describe
        // start/ok/failed 不能互相挤掉，同类流式消息照样被节流。
        val key = title + "|" + msg.take(32).replace(Regex("[0-9]+"), "#")
        val nowMs = System.currentTimeMillis()
        synchronized(dbgLastAt) {
            if (nowMs - (dbgLastAt[key] ?: 0L) < 1000L) return
            dbgLastAt[key] = nowMs
        }
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                !dbgChannelReady
            ) {
                nm.createNotificationChannel(android.app.NotificationChannel("vcs_debug", "VCS Debug", android.app.NotificationManager.IMPORTANCE_HIGH))
                dbgChannelReady = true
            }
            nm.notify(dbgId.getAndIncrement(), NotificationCompat.Builder(this, "vcs_debug")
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
        this.lastUserInputAtMs = 0L
        this.idleCheckTriggeredForSilence = false
        this.callIdleCheckJob?.cancel()
        this.callIdleCheckJob = null
        this.greetAfterAccept = false
        this.lastRingingDecisionText = ""
        spokenTextById.clear()
        this.lastDialogueAssistantMessageId = null
        this.pendingVisionNote = null
        this.lastVisionTriggerAtMs = 0L
        this.visionReplyJob?.cancel()
        this.visionReplyJob = null
        this.paiVoiceServerMode = ""
        this.paiVoicePlaying = false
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
                ringingStartedAtMs = this.callStartTime,
                dialogue = emptyList()
            )
        }
        
        if (this.usePaiVoice) {
            // PaiVoice 后端视觉只认服务器环境变量，设置页配的视觉模型不会发给它，
            // 之前这里写死 visionConfigured=true、本地链根本不建：她配了也看不到。
            // 现在本地 VisionChain 照常跑（读设置页配置），描述再静默带给后端；
            // visionConfigured 按本地链真实状态显示。
            if (videoMode != VideoMode.Off) {
                initVisionChain()
            }
            initPaiVoiceClient()
        } else {
            // 初始化语音管理器
            initVoiceManager()

            // 初始化视觉链
            if (videoMode != VideoMode.Off) {
                initVisionChain()
            }
        }
        
        // 启动前台服务（失败就清理状态，别卡在等待页无限响铃）
        try {
            startForeground()
        } catch (e: Exception) {
            Log.e(TAG, "前台服务启动失败", e)
            _uiState.update {
                it.copy(
                    status = VoiceCallStatus.Idle,
                    errorMessage = "通话服务没启动起来，检查麦克风权限后重新拨打。",
                )
            }
            _activeConversationId.value = null
            ActiveCallContext.clear(conversationId.toString(), callRecordId)
            stopSelf()
            return
        }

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
        // 挂断后不再触发通话查岗（挂断回复照常走聊天框禁标签）
        callIdleCheckJob?.cancel()
        callIdleCheckJob = null
        lastUserInputAtMs = 0L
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
        visionReplyJob?.cancel()
        visionReplyJob = null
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
        previewFrameCount = 0L
        lastPreviewFrameDbgAtMs = 0L

        // 清理状态
        _activeConversationId.value = null
        pendingQueue.clear()
        dialogueLines.clear()
        spokenTextById.clear()
        lastDialogueAssistantMessageId = null
        paiVoiceServerMode = ""
        paiVoicePlaying = false
        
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
                // 响铃决策句只进聊天框（ringingDecision 标记、原文进记忆），
                // 不进通话界面字幕、不朗读、不带情绪标签（决策轮已硬剥）。
                // 接通后另触发一轮让他先开口（带标签、通话界面显示），
                // 不拿决策句当通话首句——那正是接通首句没标签的根源。
                val greeting = decision?.message.orEmpty()
                greetAfterAccept = true
                lastRingingDecisionText = greeting
                if (greeting.isNotBlank()) {
                    chatService.appendVoiceCallMessages(
                        decisionConversationId,
                        listOf(
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = listOf(UIMessagePart.Text(greeting)),
                                annotations = listOf(
                                    UIMessageAnnotation.VoiceCall(
                                        decisionCallId ?: "",
                                        showInChat = true,
                                        ringingDecision = true,
                                    )
                                ),
                            )
                        ),
                    )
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
        // 拒接留言是聊天文字不是朗读：情绪标签去掉再显示/落盘
        val text = me.rerere.rikkahub.voice.stripEmotionTags(message)
            .trim().ifBlank { "现在不想接" }
        _uiState.update {
            it.copy(status = VoiceCallStatus.Error, errorMessage = "对方已拒绝：$text")
        }
        if (!summaryAppended) {
            summaryAppended = true
            // 拒接留言后不查岗：一分钟查岗只限通话接通期间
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
                        // 响铃拒接留言是聊天框文字：标 ringingDecision，
                        // 进上下文知道是响铃时在聊天框说的，不冒充通话中
                        annotations = listOf(
                            UIMessageAnnotation.VoiceCall(
                                callRecordId ?: "",
                                showInChat = true,
                                ringingDecision = true,
                            )
                        ),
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
        // 通话中动向不推不排队：接通开始一分钟没回话查岗计时
        resetCallIdleCheck()

        val micGranted = checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            _uiState.update {
                it.copy(errorMessage = "没有麦克风权限，他听不见你说话；可以打字，或去系统设置给橘瓣开麦克风权限后重新拨打。")
            }
        }
        // 接通触发（两个方向都走）：后台告诉他已经接通、由他先开口，
        // 回复进通话界面字幕并带情绪标签朗读。她打来时响铃决策句
        // 只在聊天框，接通首句是新生成的一句，不重复决策句。
        val shouldGreetAfterAnswer = callIncoming || greetAfterAccept
        val greetingReason = if (callIncoming) incomingReason else ""
        if (usePaiVoice) {
            // 响铃时建客户端抓的历史快照里没有响铃决策句（那时还没生成），
            // 接通时按当前窗口重建，后端历史才带决策句+标识。
            // 客户端响铃阶段还没 start，重建不丢连接状态。
            initPaiVoiceClient()
            startPaiVoiceClient()
            if (shouldGreetAfterAnswer) {
                triggerPaiVoiceIncomingGreeting(
                    greetingReason,
                    incoming = callIncoming,
                )
            }
        } else {
            val acceptedCallId = callRecordId
            serviceScope.launch {
                voiceManager?.startCall()
                // 语音管理器启动后再监控回复并触发接通首句：响铃决策句
                // 只在聊天框、监控会排除它；太早监控会因管理器未 active
                // 把接通首句吞掉。
                if (callRecordId == acceptedCallId && _uiState.value.isConnected) {
                    startConversationMonitor()
                    if (shouldGreetAfterAnswer) {
                        triggerLocalIncomingGreeting(
                            callId = acceptedCallId ?: "",
                            note = if (callIncoming) {
                                if (greetingReason.isNotBlank()) {
                                    "你打来时想说的是：「$greetingReason」。"
                                } else {
                                    "这通电话是你主动打给她的。"
                                }
                            } else {
                                "这通电话是她打给你的，你刚刚接听了。" +
                                    if (lastRingingDecisionText.isNotBlank()) {
                                        "响铃时你在聊天框里回她的是：「$lastRingingDecisionText」，" +
                                            "接通首句不要原样重复那句。"
                                    } else {
                                        "响铃时你已经在聊天框里回过她一句了，" +
                                            "接通首句不要原样重复那句。"
                                    }
                            },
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
    private fun triggerLocalIncomingGreeting(callId: String, note: String) {
        if (!callAnswered || !isInCall() || callRecordId != callId) return
        generation++
        val greetingGeneration = generation
        ttsSentLength = 0
        lastAssistantText = ""
        voiceManager?.setThinking(true)
        _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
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
    private fun triggerPaiVoiceIncomingGreeting(
        reason: String,
        incoming: Boolean = true,
    ) {
        val instruction = buildString {
            if (incoming) {
                append("[后台静默带入，她看不见这一段] 她刚刚接听了你打来的电话，电话已经接通。")
            } else {
                append("[后台静默带入，她看不见这一段] 她给你打来电话，你刚刚接听了，电话已经接通。")
            }
            if (reason.isNotBlank()) append("你打来时想说的是：「$reason」。")
            if (!incoming) {
                if (lastRingingDecisionText.isNotBlank()) {
                    append(
                        "响铃时你在聊天框里回她的是：「$lastRingingDecisionText」，" +
                            "接通首句不要原样重复那句。"
                    )
                } else {
                    append("响铃时你已经在聊天框里回过她一句了，接通首句不要原样重复那句。")
                }
            }
            append(
                "现在必须由你先开口，结合刚才的上下文自然地说一两句短话；" +
                    "这一句显示在通话界面并会被念出来，每一句都必须带英文情绪标签" +
                    "（句首定情绪、句中可再加，一句两三个），不许出现没有标签的裸句；" +
                    "不要提这段提示，不要假装她已经先说话。"
            )
        }
        suppressPaiVoiceGreetingEcho = true
        // 接通首句聊天框也留一句（显示剥标签），同本地路径定版
        pendingCallReplyShowInChat = true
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
        val localOk = voiceManager?.mute(isMuted) ?: true
        val paiOk = paiVoiceClient?.setMuted(isMuted) ?: true
        if (!isMuted && (!localOk || !paiOk)) {
            // 解除静音重建麦克风失败（权限被撤等）：保持静音显示，
            // 不能界面说已开麦、实际他什么都听不见
            isMuted = true
            _uiState.update {
                it.copy(
                    isMuted = true,
                    amplitudes = it.amplitudes + 0f,
                    errorMessage = "麦克风没打开，检查录音权限后再解除静音。"
                )
            }
            dbg("MUTE ERROR", "unmute failed, stay muted")
            return
        }
        _uiState.update { it.copy(isMuted = isMuted, amplitudes = if (isMuted) it.amplitudes + 0f else it.amplitudes) }
        // 静音=麦克风停录、流式 ASR 不再录（两条路径都已停采集）；
        // 打字照常，查岗计时不重置（静音沉默仍算没回话）
        dbg("MUTE", "muted=" + isMuted + " micCapture=" + if (isMuted) "stopped" else "resumed")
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
     * 通话查岗计时重置：接通、她说话、通话内打字都从这一刻重新计
     * 一分钟。挂断/未接通不计时。普通聊天不走这里。
     */
    private fun resetCallIdleCheck() {
        lastUserInputAtMs = System.currentTimeMillis()
        idleCheckTriggeredForSilence = false
        callIdleCheckJob?.cancel()
        callIdleCheckJob = null
        if (!callAnswered || !isInCall()) return
        val armedCallId = callRecordId
        callIdleCheckJob = serviceScope.launch {
            while (true) {
                val remaining = me.rerere.rikkahub.voice.CallIdleCheckPolicy
                    .remainingMs(System.currentTimeMillis(), lastUserInputAtMs)
                if (remaining > 0) {
                    delay(remaining)
                    continue
                }
                // 到期先核对状态：已挂断/换了一通/她刚回话就作废
                if (!callAnswered || !isInCall() || callRecordId != armedCallId) {
                    return@launch
                }
                if (!me.rerere.rikkahub.voice.CallIdleCheckPolicy.shouldTrigger(
                        nowMs = System.currentTimeMillis(),
                        lastUserInputAtMs = lastUserInputAtMs,
                        answered = callAnswered,
                        ended = !isInCall(),
                        alreadyTriggeredForThisSilence = idleCheckTriggeredForSilence,
                    )
                ) {
                    return@launch
                }
                // 他正在想/说、接通首句没说完、她的话排队中：不打断，
                // 等空闲再查岗（她这期间回话会重置计时取消本 job）
                val busy = _uiState.value.status != VoiceCallStatus.Listening ||
                    pendingQueue.isNotEmpty() ||
                    incomingGreetingJob?.isActive == true ||
                    visionReplyJob?.isActive == true ||
                    (usePaiVoice && (paiVoicePlaying ||
                        paiVoiceServerMode == "thinking" ||
                        paiVoiceServerMode == "speaking")) ||
                    voiceManager?.state?.value?.isSpeaking == true ||
                    voiceManager?.state?.value?.isThinking == true ||
                    customTtsState?.isSpeaking?.value == true
                if (busy) {
                    delay(5_000)
                    continue
                }
                idleCheckTriggeredForSilence = true
                triggerCallIdleCheck(armedCallId ?: "")
                return@launch
            }
        }
    }

    /**
     * 通话中她一分钟没回话：后台静默注入原话，触发他真调
     * realtime_query 查她在干嘛。本地路径回复进通话界面带情绪
     * 标签、朗读过滤标识/markdown（走通话监控）；PaiVoice 后端
     * 生成调不了本地工具，只能静默 text 触发后端开口。
     */
    private fun triggerCallIdleCheck(callId: String) {
        if (!callAnswered || !isInCall() || callRecordId != callId) return
        if (usePaiVoice) {
            val instruction = "[后台静默带入，她看不见这一段] " +
                "对方一分钟没回话了，调用工具看看她在干嘛。" +
                "你们正在通话，她已经一分钟没回你的话了。结合通话上下文" +
                "自然地说一两句短话找她，每句带情绪标签；不要凭空猜她" +
                "在干什么，不要提这段提示，只说正文，不要 markdown 或代码。"
            suppressPaiVoiceGreetingEcho = true
            pendingCallReplyShowInChat = false
            lastTypedText = instruction
            lastTypedAtMs = System.currentTimeMillis()
            _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
            paiVoiceClient?.sendTextAfterStart(instruction)
            return
        }
        generation++
        ttsSentLength = 0
        lastAssistantText = ""
        voiceManager?.setThinking(true)
        _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
        val idleGeneration = generation
        val job = chatService.triggerVoiceCallContextReply(
            conversationId = conversationId,
            contextNote = "",
            callId = callId,
            idleCheck = true,
        )
        job.invokeOnCompletion {
            if (callRecordId == callId && generation == idleGeneration &&
                _uiState.value.status == VoiceCallStatus.Processing
            ) {
                voiceManager?.setThinking(false)
                _uiState.update { it.copy(status = VoiceCallStatus.Listening) }
            }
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
        // 她通话内打字回话了：查岗计时重置
        resetCallIdleCheck()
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
        if (next != VideoMode.Off) {
            callVideo = true
            // 中途开相机：刷新前台服务类型带上 camera（权限已在页面侧拿到）
            runCatching { startForeground() }
        }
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
                // 本地视觉链读设置页配置（后端不读），中途开相机也要补建/重启采集
                if (visionChain == null) initVisionChain()
                else if (cameraJob == null || cameraJob?.isActive != true) startCameraCapture()
            } else {
                paiVoiceFrameJob?.cancel()
                paiVoiceFrameJob = null
                cameraJob?.cancel()
                cameraJob = null
                pendingVisionNote = null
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
        previewFrameCount++
        // 帧到达调试：第一帧 + 每 15 秒一条，确认抽帧真的进服务了（不带图片数据）
        if (previewFrameCount == 1L ||
            latestPreviewFrameAtMs - lastPreviewFrameDbgAtMs >= 15_000
        ) {
            lastPreviewFrameDbgAtMs = latestPreviewFrameAtMs
            dbg("VISION_FRAME", "count=" + previewFrameCount + " bytes=" + jpeg.size)
        }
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
                if (state.isListening && !state.isSpeaking && !state.isThinking &&
                    pendingQueue.isNotEmpty()
                ) {
                    // 他说完切回聆听：她排队的话立刻处理，别永远躺在队列里
                    serviceScope.launch { drainPendingQueue() }
                }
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
        // 重建前释放旧链，避免旧 scope/监听器残留回调进新通话
        visionChain?.release()
        visionChain = null
        val chain = VisionChain()
        // 按 VisionChain 源码设计：视觉模型降级链来自设置页「视觉模型配置」
        // （vision_config/backends，和 SettingVisionPage 同一份存储），
        // 之前从没加载过，backends 一直为空、他什么都看不到。
        chain.backends = loadVisionBackends()
        chain.debugLog = { msg -> dbg("VISION", msg) }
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
        val json = prefs.getString("backends", null)
        if (json == null) {
            // 设置页从没保存过：默认占位（百炼 qwen-vl-max 空 key）不落盘，
            // 这里读不到就是没配，调试通知说清，别让她以为配了
            dbg("VISION", "config none saved (vision_config/backends empty)")
            return emptyList()
        }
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
            }.also { loaded ->
                dbg(
                    "VISION",
                    "config total=" + array.length() + " usable=" + loaded.size +
                        " models=" + loaded.joinToString(",") { it.model }
                )
            }
        }.onFailure {
            dbg("VISION", "config parse failed: " + (it.message ?: it.javaClass.simpleName))
        }.getOrDefault(emptyList())
    }

    /**
     * 画面观察/陪伴事件进通话上下文：只进系统层、不补 user 触发消息
     * （不让他以为是她说的），他可自然开口也可回「·」不说话。
     * 忙时（在想/在说/有排队输入）先攒着，采集循环里空闲了再带。
     */
    private fun handleVisionNote(note: String, displayText: String) {
        // listener 可能在 VisionChain 的 IO 线程回调，统一切回服务主线程串行处理。
        // 捕获当通 callId：挂断后迟到的描述不能串进下一通电话。
        val noteCallId = callRecordId
        serviceScope.launch {
            if (noteCallId == null || callRecordId != noteCallId || !isInCall()) return@launch
            _uiState.update { it.copy(lastFrameDescription = displayText) }
            pendingVisionNote = note
            dbg("VISION", note.take(80))
            maybeTriggerVisionReply()
        }
    }

    private fun maybeTriggerVisionReply() {
        val note = pendingVisionNote ?: return
        if (!callAnswered || !isInCall()) return
        // 摄像头已关：关之前攒下的观察不再触发，他这会儿看不到画面
        if (_uiState.value.videoMode == VideoMode.Off) {
            pendingVisionNote = null
            return
        }
        // 接听首句/上一轮画面回复还没结束时不抢先触发第二轮
        if (incomingGreetingJob?.isActive == true) return
        if (visionReplyJob?.isActive == true) return
        if (usePaiVoice && (paiVoicePlaying ||
                paiVoiceServerMode == "thinking" ||
                paiVoiceServerMode == "speaking")
        ) return
        // 他说话/思考/TTS 还在播时只攒着，不触发打断
        if (_uiState.value.status != VoiceCallStatus.Listening) return
        if (pendingQueue.isNotEmpty()) return
        if (voiceManager?.state?.value?.isSpeaking == true) return
        if (voiceManager?.state?.value?.isThinking == true) return
        if (customTtsState?.isSpeaking?.value == true) return
        val now = System.currentTimeMillis()
        if (now - lastVisionTriggerAtMs < 15_000) return
        if (usePaiVoice && paiVoiceClient == null) return
        pendingVisionNote = null
        lastVisionTriggerAtMs = now
        if (usePaiVoice) {
            // 后端没有系统事件协议：画面描述走静默 text 带入（同接听首句做法），
            // 回显抑制、不记字幕、不成对写回，只留他的回复。
            // 只在聆听态发（上面已判），不打断他说话。
            suppressPaiVoiceGreetingEcho = true
            pendingCallReplyShowInChat = false
            paiVoiceClient?.sendText(
                "[后台静默带入 · 视频通话画面，她看不见这一段] " + note +
                    "。你们正在视频通话，这是你从她的摄像头画面里看到的，" +
                    "不是她说的话，她没有在等你回复。心里有数即可，" +
                    "想开口就简短自然地说，不想开口只回一个「·」。"
            )
            dbg("VISION", "note sent to PaiVoice backend")
            return
        }
        generation++
        ttsSentLength = 0
        lastAssistantText = ""
        // 画面触发也占思考态：不占的话状态还是聆听，查岗/下一帧观察/
        // 她的话会和这一轮并发，回复叠在一起念
        voiceManager?.setThinking(true)
        _uiState.update { it.copy(status = VoiceCallStatus.Processing) }
        val visionGeneration = generation
        val visionCallId = callRecordId
        val job = chatService.triggerVoiceCallContextReply(
            conversationId = conversationId,
            contextNote = note,
            callId = callRecordId ?: "",
            videoObservation = true,
        )
        visionReplyJob = job
        job.invokeOnCompletion {
            if (visionReplyJob === job) visionReplyJob = null
            // 他回「·」沉默时监控不会切状态，这里兜底回聆听；
            // 已开口朗读（Speaking）或她已插话（generation 变了）不碰
            if (callRecordId == visionCallId && generation == visionGeneration &&
                _uiState.value.status == VoiceCallStatus.Processing
            ) {
                voiceManager?.setThinking(false)
                _uiState.update { it.copy(status = VoiceCallStatus.Listening) }
            }
        }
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
                    paiVoiceServerMode = mode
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
                    resetCallIdleCheck()
                }

                override fun onReplyText(rawText: String, generationId: Long) {
                    // 后端模型模仿通话标识时去掉，不进字幕/写回/TTS 后续处理
                    val text = me.rerere.rikkahub.voice.stripVoiceCallMarkers(rawText)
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
                    // 多句分条下发时累积拼接，写回窗口不只剩最后一句；
                    // 前缀续写（流式）则整段替换
                    val pending = pendingCallReplyText
                    pendingCallReplyText = when {
                        pending.isNullOrBlank() -> text
                        text.startsWith(pending) -> text
                        pending.startsWith(text) -> pending
                        else -> pending + text
                    }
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
                    paiVoicePlaying = playing
                    _uiState.update {
                        it.copy(
                            status = when {
                                playing -> VoiceCallStatus.Speaking
                                // 句间播放空窗：后端还在想/说就保持原状态，
                                // 不能误报聆听让画面/查岗静默 text 打断生成
                                paiVoiceServerMode == "thinking" ->
                                    VoiceCallStatus.Processing
                                paiVoiceServerMode == "speaking" -> it.status
                                it.status == VoiceCallStatus.Speaking ->
                                    VoiceCallStatus.Listening
                                else -> it.status
                            }
                        )
                    }
                }

                override fun onLevel(rms: Float) {
                    // 同本地路径：电平节流到 10 次/秒，避免 50 次/秒重组
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastPaiLevelAt < 100L) return
                    lastPaiLevelAt = nowMs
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
        val replyShowInChat = pendingCallReplyShowInChat
        pendingCallReplyShowInChat = false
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
                annotations = listOf(
                    UIMessageAnnotation.VoiceCall(
                        callRecordId ?: "",
                        showInChat = replyShowInChat,
                    )
                ),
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
            val ringingDecision = msg.annotations.any {
                it is UIMessageAnnotation.VoiceCall && it.ringingDecision
            }
            val text = when {
                ringingDecision -> "[响铃时你在聊天框里说的话] $rawText"
                msg.isVoiceCallMessage -> when (msg.role) {
                    MessageRole.USER -> "[通话中·她说的话] $rawText"
                    MessageRole.ASSISTANT -> "[通话中·你说的话] $rawText"
                    else -> rawText
                }
                else -> rawText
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
        // 她开口回话了：查岗计时重置
        resetCallIdleCheck()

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
    
    private suspend fun drainPendingQueue() {
        if (_uiState.value.status != VoiceCallStatus.Listening &&
            voiceManager?.state?.value?.isListening != true
        ) return
        val pending = pendingQueue.poll() ?: return
        ttsSentLength = 0
        lastAssistantText = ""
        Log.d(TAG, "处理排队的用户输入: $pending")
        processUserInput(pending)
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
                // 按 id 追踪本通每条回复的朗读进度：问候后紧跟她说话/
                // 通话条/主动消息，问候也不会被「只看最后一条」漏念。
                // 只扫还没念完的那条起：以前每次流式更新都把本通所有回复
                // 全量 filter+拼文本，通话越久单次开销越大（O(n^2)），
                // 说几句后就开始卡。已念完的旧消息不再碰。
                val allMessages = conv.currentMessages
                val startIdx = lastAssistantMessageId?.let { id ->
                    allMessages.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                } ?: 0
                val callMessages = allMessages.subList(startIdx, allMessages.size).filter { msg ->
                    // 响铃决策句只在聊天框：不进字幕、不朗读
                    msg.role == MessageRole.ASSISTANT && msg.annotations.any {
                        it is UIMessageAnnotation.VoiceCall &&
                            it.callId == callRecordId && !it.ringingDecision
                    }
                }
                for (message in callMessages) {
                    val text = message.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("") { it.text }
                    if (text.isBlank()) continue
                    val alreadySpoken = spokenTextById[message.id].orEmpty()
                    if (text == alreadySpoken) continue
                    // 流式文本偶尔非纯追加（标签被剥/重写）：只念共同
                    // 前缀之后的新部分，整段重念会把说过的话再念一遍
                    val common = text.commonPrefixWith(alreadySpoken).length
                    val delta = text.substring(common)
                    spokenTextById[message.id] = text
                    lastAssistantMessageId = message.id
                    lastAssistantText = text
                    handleAssistantResponse(text, delta, message.id)
                }
            }
        }
    }

    private suspend fun handleAssistantResponse(
        fullText: String,
        newText: String,
        messageId: Uuid? = null,
    ) {
        dbg("ASSISTANT", "handleResponse len=" + fullText.length + " delta=" + newText.length)
        if (newText.isEmpty()) return
        ttsSentLength = fullText.length

        // 更新对话记录：同一条消息更新同一行（问候后紧跟新回复是
        // 不同 messageId，另起一行，不靠前缀/时间猜）
        val lastAssistant = dialogueLines.lastOrNull { it.speaker == "assistant" }
        if (lastAssistant != null && messageId != null &&
            messageId == lastDialogueAssistantMessageId
        ) {
            val idx = dialogueLines.lastIndexOf(lastAssistant)
            dialogueLines[idx] = lastAssistant.copy(text = fullText)
        } else {
            dialogueLines.add(
                DialogueLine(
                    speaker = "assistant",
                    text = fullText,
                    timestamp = System.currentTimeMillis()
                )
            )
            lastDialogueAssistantMessageId = messageId
        }
        updateDialogueUI()

        voiceManager?.setThinking(false)
        dbg("SPEAK", "speakStreaming len=" + newText.length + " text=" + newText.take(60))
        voiceManager?.speakStreaming(newText, generation)

        // 检查是否有排队的用户输入
        if (_uiState.value.status == VoiceCallStatus.Listening) {
            drainPendingQueue()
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
                        // 无帧/链禁用每 3 秒一轮，只 15 秒报一次，
                        // 免得同标题节流把 describe 结果通知挤掉
                        val dbgNow = System.currentTimeMillis()
                        if (dbgNow - lastVisionNoFrameDbgAtMs >= 15_000) {
                            if (jpeg == null) {
                                lastVisionNoFrameDbgAtMs = dbgNow
                                dbg("VISION", "no frame (preview frames=" + previewFrameCount + ")")
                            } else if (chain == null || !chain.isEnabled) {
                                lastVisionNoFrameDbgAtMs = dbgNow
                                dbg("VISION", "frame ok but vision chain disabled")
                            }
                        }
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
        
        // FGS 类型按实际权限拼：Android 14+ 没授摄像头就带 camera 类型
        // 会抛 SecurityException，纯语音通话不该因此起不来。
        var fgsType = 0
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (_uiState.value.videoMode != VideoMode.Off &&
            checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (fgsType == 0) {
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        ServiceCompat.startForeground(this, 1, notification, fgsType)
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
            // 记下这一通的 callId：post 执行前校验没换通话，
            // 防旧信号挂掉刚接通的新电话
            val expectedCallId = instance.callRecordId
            pendingEndedBy = "assistant"
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (instance.callRecordId != expectedCallId || !isInCall()) {
                    return@post
                }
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
         * 她通话中从聊天框/QQ/微信打字进来（ChatService.sendMessage
         * 自动带通话标识那条）：也算回话，重置一分钟查岗计时。
         */
        fun onUserInputDuringCall(conversationId: String) {
            val instance = liveInstance ?: return
            if (!instance.callAnswered) return
            if (_activeConversationId.value != conversationId) return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (instance.callAnswered &&
                    _activeConversationId.value == conversationId
                ) {
                    instance.resetCallIdleCheck()
                }
            }
        }
        
        /**
         * 停止通话服务
         */
        fun stopService(context: Context) {
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
    }
}