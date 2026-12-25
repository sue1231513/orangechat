/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.service

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.service.MemoryBankService
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.isVoiceCallHidden
import me.rerere.ai.ui.isVoiceCallMessage
import me.rerere.ai.ui.voiceCallSummaryContextText
import me.rerere.ai.ui.withVoiceCallContextMarker
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.SystemTools
import me.rerere.rikkahub.data.ai.tools.ToolNaming
import me.rerere.rikkahub.data.ai.tools.createAnswerVoiceCallTool
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.plugin.loader.PluginLoader
import me.rerere.rikkahub.plugin.provider.PluginToolProvider
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.VoiceMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.xinchao.XinchaoInjector
import me.rerere.rikkahub.xinchao.XinchaoUplink
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckTitleModelSettings,
}

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        VoiceMessageTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val localTools: LocalTools,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val pluginToolProvider: PluginToolProvider,
    private val pluginLoader: PluginLoader,
    private val workspaceRepository: WorkspaceRepository,
    private val memoryBankService: MemoryBankService,
    private val folderRepository: FolderRepository,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()

    private val _sessionsVersion = MutableStateFlow(0L)

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> _isForeground.value = true
            Lifecycle.Event.ON_STOP -> _isForeground.value = false
            else -> {}
        }
    }

    // 标记 lifecycleObserver 是否已真正 addObserver 成功。
    // 用于规避 init 的 post 任务还没执行就被 cleanup() 的竞态:
    // 若 addObserver 是异步派发到主线程, cleanup 可能在它之前执行 removeObserver,
    // 此时 observer 实际没挂上(后续 ON_START/ON_STOP 回调丢失, 前后台状态失效)。
    private val observerAdded = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    // 真正执行 addObserver 的 Runnable, 保存引用供 cleanup 精确取消 pending 的 post,
    // 避免用 removeCallbacksAndMessages(null) 误删同 handler 上其它任务。
    private val addObserverRunnable = Runnable {
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
            observerAdded.set(true)
            Log.i(TAG, "Lifecycle observer added")
        } catch (e: Exception) {
            // 例如 ProcessLifecycleOwner 尚未就绪等异常边界, 记日志不崩
            Log.e(TAG, "Failed to add lifecycle observer", e)
        }
    }

    // 必须在 init 之前声明：Kotlin 按文本顺序初始化属性与 init 块，
    // init 里调用 debugNotify/register，声明在类底部时 init 执行到
    // 这里字段还是 null，synchronized(null) 直接 NPE，ChatService
    // 构造失败连带 ChatVM 创建崩溃（#195 启动崩溃根因）
    private val debugNotifyLastAt = mutableMapOf<String, Long>()
    private val silentTriggerMutex = kotlinx.coroutines.sync.Mutex()

    init {
        // 添加生命周期观察者。ProcessLifecycleOwner.get().lifecycle.addObserver
        // 强制要求主线程调用。正常情况下 ChatService 由 RikkaHubApp.onCreate 的
        // 预热调用在主线程构造, 这里直接执行即可。这里加线程判断 + 派发, 是给
        // "万一未来又出现一个在后台线程首次访问 ChatService 的新入口"兜底:
        // 不让它直接崩, 而是把 addObserver 派发到主线程异步执行。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            addObserverRunnable.run()
        } else {
            Log.w(TAG, "ChatService constructed off main thread; dispatching addObserver to main thread")
            mainHandler.post(addObserverRunnable)
        }
    }

    init {
      runCatching {
        // 先挂回调再注册监听：反过来中间到达的信号只能排队，
        // 明明有落盘窗口也触发不了回复，要等她打开窗口补触发
        XinchaoInjector.onSignalForChat = { signalText ->
            debugNotify("callback FIRED")
            val convId = XinchaoInjector.activeConversationId()
            if (convId != null) {
                debugNotify("triggerXinchaoReply for conv=" + convId.toString().take(8))
                triggerXinchaoReply(convId, signalText)
                true
            } else {
                debugNotify("convId NULL")
                false
            }
        }
        XinchaoInjector.register()
        debugNotify("init: register ok")
      }.onFailure { Log.e(TAG, "xinchao register failed, chat still usable", it) }
    }

    fun cleanup() = runCatching {
        // 同样在主线程操作 observer, 与 addObserver 的执行线程保持一致,
        // 规避"post 中的 add 还没执行, 这里先 remove"导致 observer 实际没挂上的竞态。
        val removeObserverRunnable = Runnable {
            try {
                if (observerAdded.get()) {
                    ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
                    observerAdded.set(false)
                    Log.i(TAG, "Lifecycle observer removed")
                } else {
                    // observer 还没成功 add, 说明 init 的 post 任务可能尚未执行;
                    // 精确取消 pending 的 add, 避免它在 cleanup 之后才跑导致 observer 残留挂载。
                    // 注: Handler.removeCallbacks 返回 void, 无法据返回值判断是否真有任务被取消,
                    // 这里只是尽力取消, 取消不到也无害(任务里会因 observerAdded 仍为 false 而照常 add)。
                    mainHandler.removeCallbacks(addObserverRunnable)
                    Log.i(TAG, "Cancelled pending lifecycle observer add (cleanup before add)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove lifecycle observer", e)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeObserverRunnable.run()
        } else {
            mainHandler.post(removeObserverRunnable)
            Unit
        }
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
    }

    // ---- Session 管理 ----

    internal fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) }
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        val session = sessions[conversationId] ?: return MutableStateFlow(null)
        return session.processingStatus
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid) {
        // 打开窗口就是当前窗口：心潮信号触发回复找这个窗口，
        // 不能只靠她发过消息才记（重启后没发消息信号就只排队不触发）
        XinchaoInjector.setLastActiveConversationId(conversationId)
        getOrCreateSession(conversationId) // 确保 session 存在
        // 总是从数据库重新加载最新数据，确保能显示主动消息等新内容
        val conversation = conversationRepo.getConversationById(conversationId)
        if (conversation != null) {
            updateConversation(conversationId, conversation)
            // 只有当前选中助手与该对话的助手不一致时才写 DataStore，
            // 避免每次打开/切换对话都无条件写入 SELECT_ASSISTANT 触发 settingsFlow 全量重组
            val currentSettings = settingsStore.settingsFlow.value
            if (currentSettings.assistantId != conversation.assistantId) {
                settingsStore.updateAssistant(conversation.assistantId)
            }
        } else {
            // 新建对话, 并添加预设消息
            val currentSettings = settingsStore.settingsFlowRaw.first()
            val assistant = currentSettings.getCurrentAssistant()
            val newConversation = Conversation.ofId(
                id = conversationId,
                assistantId = assistant.id,
                newConversation = true
            ).updateCurrentMessages(assistant.presetMessages)
            updateConversation(conversationId, newConversation)
        }
        // 之前因找不到窗口排队的较新心潮信号，窗口打开了就补触发回复
        XinchaoInjector.drainFreshPendingSignalText()?.let { signalText ->
            debugNotify("drain pending signal -> trigger")
            triggerXinchaoReply(conversationId, signalText)
        }
    }

    // ---- 发送消息 ----

    fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        // 通话消息带 VoiceCall 标记：原文进同一窗口/记忆/工具链，聊天框隐藏
        annotations: List<UIMessageAnnotation> = emptyList(),
    ) {
        // 通话中从聊天框打字/QQ微信进来：也是通话期间的话，自动带通话标识
        // （聊天框照常显示，回复带标签、通话监控朗读，进上下文有标识）
        val annotations = annotations.ifEmpty {
            me.rerere.rikkahub.voice.ActiveCallContext
                .currentCallId(conversationId.toString())
                ?.let {
                    listOf(
                        UIMessageAnnotation.VoiceCall(it, showInChat = true)
                    )
                } ?: emptyList()
        }
        // Track last active conversation for Xinchao signal injection
        XinchaoInjector.setLastActiveConversationId(conversationId)

        // 通话中她从聊天框打字进来也算回话：重置一分钟查岗计时
        if (annotations.isNotEmpty()) {
            me.rerere.rikkahub.service.VoiceCallService
                .onUserInputDuringCall(conversationId.toString())
        }


        if (content.isEmptyInputMessage()) return

        val session = getOrCreateSession(conversationId)
        session.getJob()?.cancel()

        val job = appScope.launch {
            try {
                val settings = settingsStore.settingsFlow.first()

                // 用户发送消息时重置主动消息计时器（异步执行，不阻塞发消息主流程）
                try {
                    val proactiveSetting = settings.proactiveMessageSetting
                    if (proactiveSetting.enabled) {
                        me.rerere.rikkahub.data.service.ProactiveMessageService.resetTimer(context, proactiveSetting)
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ChatService", "Failed to reset proactive timer", e)
                }

                // 读取最新状态 -> 追加用户消息 -> 落库，整体加锁。
                // 防止跟同一时刻可能在跑的标题生成/建议生成/语音通话挂断反馈互相覆盖对方刚写入的消息。
                val (assistant, processedContent) = session.saveMutex.withLock {
                    val latestConversation = session.state.value
                    val assistant = settings.getAssistantById(latestConversation.assistantId)
                        ?: settings.getCurrentAssistant()
                    val processedContent = preprocessUserInputParts(content, assistant)

                    val newConversation = latestConversation.copy(
                        messageNodes = latestConversation.messageNodes + UIMessage(
                            role = MessageRole.USER,
                            parts = processedContent,
                            annotations = annotations,
                        ).toMessageNode(),
                    )
                    saveConversation(conversationId, newConversation)
                    assistant to processedContent
                }

                // 触发 message_sent 事件钩子
                // 关键: 这里用 appScope.launch 提交独立协程, 而不是直接 await callEvent。
                // 原因: callEvent 内部对订阅插件的 handler 在单线程 pluginDispatcher 上串行执行,
                // supabase_memory 等插件会同步 fetch 网络请求 (最长 15s 超时)。若直接 await,
                // 用户点发送后会卡在这里直到所有插件 handler 跑完才继续走 sendMessage 后续逻辑。
                // 改为 fire-and-forget 提交到 AppScope (SupervisorJob) 上, 不挂在当前 sendMessage
                // 的 job 下 —— 这样用户连续发消息触发 session.getJob()?.cancel() 取消上一条消息 job 时,
                // 不会把这次插件同步也连累取消掉 (Supabase 记录保持完整)。
                runCatching {
                    val eventData = JsonObject(
                        mapOf(
                            "assistant_id" to JsonPrimitive(assistant.id.toString()),
                            "conversation_id" to JsonPrimitive(conversationId.toString()),
                            "message" to JsonPrimitive(processedContent.mapNotNull { part ->
                                if (part is UIMessagePart.Text) part.text else null
                            }.joinToString("\n")),
                            "role" to JsonPrimitive("user"),
                            "timestamp" to JsonPrimitive(System.currentTimeMillis())
                        )
                    )
                    appScope.launch {
                        try {
                            pluginLoader.callEvent("message_sent", eventData)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to trigger message_sent event", e)
                        }
                    }
                }.onFailure { e ->
                    Log.w(TAG, "Failed to trigger message_sent event", e)
                }

                // 保存用户消息到外置记忆库（fire-and-forget，不阻塞后续生成流程）
                try {
                    val settingsRaw = settingsStore.settingsFlowRaw.first()
                    val externalMemoryConfigs = settingsRaw.externalMemories.filter {
                        it.enabled && it.id in assistant.externalMemoryIds && it.autoSaveMessages
                    }
                    if (externalMemoryConfigs.isNotEmpty()) {
                        val messageText = processedContent.mapNotNull { part ->
                            if (part is UIMessagePart.Text) part.text else null
                        }.joinToString("\n")
                        externalMemoryConfigs.forEach { config ->
                            appScope.launch {
                                runCatching {
                                    val service = me.rerere.rikkahub.data.service.ExternalMemoryService(config)
                                    service.saveMessage(
                                        assistantId = assistant.id.toString(),
                                        conversationId = conversationId.toString(),
                                        role = "user",
                                        content = messageText,
                                    )
                                }.onFailure {
                                    Log.w(TAG, "Failed to save user message to external memory ${config.name}", it)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to save user message to external memory", e)
                }

                if (answer) {
                    handleMessageComplete(conversationId, responseAnnotations = annotations)
                    // 普通聊天不做一分钟查岗（查岗只限打电话期间，
                    // 见 VoiceCallService）；动向实时触发走激进模式。
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                e.printStackTrace()
                Log.e(TAG, "sendMessage failed, conversationId=$conversationId", e)
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
    }

    // ---- 添加主动消息 ----

    /**
     * 通话字幕写回当前窗口（PaiVoice 路径）：一轮的用户话+回复成对追加，不触发新生成。
     * 消息带 VoiceCall 标记，聊天框隐藏；同时补发和打字聊天一样的记忆钩子
     * （插件 message_sent/message_received -> Supabase/Serein 原文、外置记忆库），
     * 不让通话原文脱离记忆库。本地语音路径走 sendMessage，钩子本来就有。
     */
    fun appendVoiceCallMessages(conversationId: Uuid, messages: List<UIMessage>) {
        if (messages.isEmpty()) return
        launchWithConversationReference(conversationId) {
            try {
                appendMessagesUnderLock(conversationId, messages)
                fireMemoryHooksForVoiceCall(conversationId, messages)
            } catch (e: Exception) {
                Log.e(TAG, "appendVoiceCallMessages failed, conversationId=$conversationId", e)
            }
        }
    }

    private suspend fun fireMemoryHooksForVoiceCall(conversationId: Uuid, messages: List<UIMessage>) {
        val settings = settingsStore.settingsFlow.first()
        val conversation = conversationRepo.getConversationById(conversationId)
            ?: getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(conversation.assistantId)
            ?: settings.getCurrentAssistant()
        val settingsRaw = settingsStore.settingsFlowRaw.first()
        val externalMemoryConfigs = settingsRaw.externalMemories.filter {
            it.enabled && it.id in assistant.externalMemoryIds && it.autoSaveMessages
        }
        messages.forEach { msg ->
            val text = msg.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }.trim()
            if (text.isBlank()) return@forEach
            val role = when (msg.role) {
                MessageRole.USER -> "user"
                MessageRole.ASSISTANT -> "assistant"
                else -> return@forEach
            }
            // 插件钩子（supabase_memory 等在这里把原文存进记忆库）
            runCatching {
                val eventData = JsonObject(
                    mapOf(
                        "assistant_id" to JsonPrimitive(assistant.id.toString()),
                        "conversation_id" to JsonPrimitive(conversationId.toString()),
                        "message" to JsonPrimitive(text),
                        "role" to JsonPrimitive(role),
                        "timestamp" to JsonPrimitive(System.currentTimeMillis())
                    )
                )
                appScope.launch {
                    try {
                        pluginLoader.callEvent(
                            if (role == "user") "message_sent" else "message_received",
                            eventData
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "voice call memory hook failed", e)
                    }
                }
            }
            externalMemoryConfigs.forEach { config ->
                appScope.launch {
                    runCatching {
                        me.rerere.rikkahub.data.service.ExternalMemoryService(config).saveMessage(
                            assistantId = assistant.id.toString(),
                            conversationId = conversationId.toString(),
                            role = role,
                            content = text,
                        )
                    }.onFailure {
                        Log.w(TAG, "Failed to save voice call message to external memory ${config.name}", it)
                    }
                }
            }
        }
    }

    /**
     * 挂断后在聊天框留一条通话条（像微信）：谁挂的都显示。
     * text 如「语音通话 03:24」「视频通话 对方已拒绝」；这条本身也进上下文，
     * AI 知道刚打过电话、打了多久。
     */
    fun appendVoiceCallSummary(
        conversationId: Uuid,
        text: String,
        durationSeconds: Long = 0,
        video: Boolean = false,
        incoming: Boolean = false,
        endedBy: String = "user",
        delayMs: Long = 0,
        // 她挂断/拒接/取消时为 true：通话条落盘后紧接着触发他一轮聊天回复，
        // 让他明确知道电话已经结束，而不是只把灰字条塞进上下文等她下一句。
        notifyReply: Boolean = false,
        // true = 接通过后挂断；false = 响铃阶段拒接/取消/超时。
        callAnswered: Boolean = false,
    ) {
        val eventAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        // 挂断当下就记下事实：灰字条有 500ms 延迟、她立刻打字时历史里还没有它，
        // 靠 ActiveCallContext 把「对方已挂断 + 灰字原文」直达下一轮系统层。
        me.rerere.rikkahub.voice.ActiveCallContext.recordEnded(
            conversationId = conversationId.toString(),
            summaryText = text,
            durationSeconds = durationSeconds,
            video = video,
            incoming = incoming,
            endedBy = endedBy,
            answered = callAnswered,
        )
        val message = UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(text)),
            annotations = listOf(
                UIMessageAnnotation.VoiceCallSummary(
                    durationSeconds = durationSeconds,
                    video = video,
                    incoming = incoming,
                    endedBy = endedBy,
                    answered = callAnswered,
                )
            ),
        )
        launchWithConversationReference(conversationId) {
            try {
                if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
                appendMessagesUnderLock(conversationId, listOf(message))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "appendVoiceCallSummary failed, conversationId=$conversationId", e)
            }
            // 通话条写失败也不能吞掉挂断回复：事件细节会另外静默带进生成。
            if (notifyReply) {
                generateVoiceCallEndedReply(
                    conversationId = conversationId,
                    answered = callAnswered,
                    durationSeconds = durationSeconds,
                    video = video,
                    incoming = incoming,
                    endedBy = endedBy,
                    eventAt = eventAt,
                    summaryText = text,
                )
            }
        }
    }

    data class VoiceCallAnswerDecision(val accept: Boolean, val message: String = "")

    /**
     * 从一轮生成的 chunk 里提取本轮新回复正文。
     *
     * 历史最后一条是 ASSISTANT 时（他刚打来电话、或上一句就是他说的），
     * handleMessageChunk 会把新回复合并进那条旧消息，chunk 条数不变，
     * drop(input.size) 就什么都取不到——接通后他明明生成了回复，
     * 通话界面和聊天框却都没有（问候被吞的根源）。这里按旧正文
     * 前缀取新增后缀；条数变多时照旧取新增消息。通话上下文标识
     * 模型模仿写出来时一并去掉，绝不进字幕/朗读/聊天框。
     */
    private fun extractNewAssistantText(
        input: List<UIMessage>,
        chunkMessages: List<UIMessage>,
    ): String {
        fun textOf(messages: List<UIMessage>): String = messages
            .filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("") { it.text }
        val raw = when {
            chunkMessages.size > input.size -> textOf(chunkMessages.drop(input.size))
            input.lastOrNull()?.role == MessageRole.ASSISTANT &&
                chunkMessages.lastOrNull()?.role == MessageRole.ASSISTANT -> {
                val baseline = textOf(listOf(input.last()))
                val current = textOf(listOf(chunkMessages.last()))
                when {
                    baseline.isBlank() -> current
                    current.startsWith(baseline) -> current.removePrefix(baseline)
                    current == baseline -> ""
                    else -> current
                }
            }
            else -> ""
        }
        return me.rerere.rikkahub.voice.stripVoiceCallMarkers(raw).trim()
    }

    /**
     * 楠楠突然打来电话：触发他一次真实回复，连接当前窗口上下文。
     * 他先自然说一句话，再调用 answer_voice_call 工具发出接/拒信号；
     * 后台只认工具信号，不靠解析文字猜。接通时这句话是通话第一句，
     * 拒接时先显示「对方已拒绝」，再把这句话留给她。
     * 模型出错/没调工具时默认接听，不把电话卡死。
     */
    suspend fun decideVoiceCallAnswer(conversationId: Uuid, video: Boolean): VoiceCallAnswerDecision {
        // 与心潮等静默触发串行（见 silentTriggerMutex）：响铃也算通话中，
        // 心潮信号不能和接听决策并行生成。调用方有 60 秒超时兜底默认
        // 接听，排队等一轮静默生成不会把电话卡死；挂断会取消决策协程，
        // 等锁/持锁都会随取消释放。
        return silentTriggerMutex.withLock {
        try {
            val session = getOrCreateSession(conversationId)
            session.getJob()?.let { if (it.isActive) it.join() }
            val settings = settingsStore.settingsFlow.first()
            val conversation = conversationRepo.getConversationById(conversationId)
                ?: getConversationFlow(conversationId).value
            val assistant = settings.getAssistantById(conversation.assistantId)
                ?: settings.getCurrentAssistant()
            val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                ?: return VoiceCallAnswerDecision(true)
            // 完整连接当前窗口上下文（GenerationHandler 按助手上下文长度截取），
            // 只剥 Reasoning 避免签名问题；心潮信号照常带入这一轮。
            // 响铃决策轮不塞动向（通话期间动向取消推送）。
            // 决策轮只带最近 40 条：全历史+外置记忆召回太慢，响铃 25 秒超时
            // 就会默认接听且没话说（拒绝不了/接通没声的根源之一）。
            val history = conversation.currentMessages.takeLast(40)
                .map { m -> m.copy(parts = m.parts.filterNot { it is UIMessagePart.Reasoning }) }
            val now = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            val event = buildString {
                append(XinchaoInjector.consumePendingSignals())
                appendLine()
                append(
                    "[来电 · 后台静默带入，她看不见这一段] 现在是 $now。" +
                        "她突然给你打来${if (video) "视频" else "语音"}电话，正在响铃等你接。" +
                        "接不接由你自己决定：想接就接，不想接、没心情、想让她等一会儿，也可以不接。" +
                        "先结合你们刚才聊的上下文，自然地对她说一两句短话，然后立刻调用 answer_voice_call 工具：" +
                        "你这句话会显示在聊天框里，不会显示在通话界面，也不会被念出来，" +
                        "是打字聊天，禁止携带情绪标签，只写正文。" +
                        "接听传 accept=true；接通后后台会另外告诉你已经接通、" +
                        "让你在通话界面先开口说话，那句是新的一句，不要把聊天框这句当通话首句。" +
                        "不接传 accept=false，她会先看到「对方已拒绝」，再在聊天框看到你刚留的话。" +
                        "不要 markdown、thinking、代码、JSON，也不要提系统事件或工具。"
                )
            }
            // 事件走 extraSystemPrompt 进顶层系统层：尾部 SYSTEM 中转常丢，
            // 他就不知道来电（灰字条同理已改顶层）。
            val messages = history
            var toolDecision: Boolean? = null
            var replyText = ""
            // 走正常生成管线（记忆/外置记忆召回都在 GenerationHandler 里），
            // 这一轮只给接听工具；他调完工具就停，不让工具结果再触发第二轮回复。
            // 响铃决策不能卡在工具审批上，本轮本地关掉强制确认。
            generationHandler.generateText(
                settings = settings.copy(
                    forceConfirmToolCalls = false,
                    autoApproveAllTools = true,
                    // 决策轮不做外置记忆召回（最长等 8 秒），响铃等不起
                    externalMemories = emptyList(),
                ),
                // 模型没勾 TOOL 能力时 provider 会把工具整表丢掉，他就永远
                // 发不出接/拒信号；这一轮强制补上能力标记。
                model = model.copy(
                    abilities = (model.abilities + ModelAbility.TOOL).distinct()
                ),
                messages = messages,
                assistant = assistant.copy(
                    allowSkipReply = false,
                    // 响铃决策要快：关思考、限长，只说一两句+调工具
                    reasoningLevel = ReasoningLevel.OFF,
                    streamOutput = true,
                    maxTokens = 512,
                ),
                memories = if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                // 只给接听工具：记忆/write_files 等内部工具会抢占这一轮，
                // 他先调了别的工具就发不出接/拒信号（onlyProvidedTools）。
                tools = listOf(
                    createAnswerVoiceCallTool { decision ->
                        if (toolDecision == null) toolDecision = decision
                    }
                ),
                // 只生成一轮：工具执行完就结束，不让工具结果再触发第二句回复
                maxSteps = 1,
                conversationId = conversationId.toString(),
                onlyProvidedTools = true,
                extraSystemPrompt = event,
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) {
                    replyText = extractNewAssistantText(messages, chunk.messages)
                }
            }

            // 兜底：个别模型不调工具只回文字/JSON 时才解析文字，正常路径只认工具信号。
            val jsonMessage = "\"message\"\\s*:\\s*\"([^\"]*)\"".toRegex()
                .find(replyText)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val accept = toolDecision ?: when {
                replyText.contains("\"accept\"\\s*:\\s*false".toRegex()) -> false
                replyText.contains("\"accept\"\\s*:\\s*true".toRegex()) -> true
                else -> true
            }
            // 响铃决策句进聊天框：硬剥情绪标签/通话标识再返回，
            // 落盘和显示都是干净正文（提示词已禁，兜底防模型模仿历史标签）
            val message = me.rerere.rikkahub.voice.stripEmotionTags(
                me.rerere.rikkahub.voice.stripVoiceCallMarkers(
                    if (replyText.startsWith("{")) jsonMessage else replyText
                )
            )
                .removeSuffix("[JUMP]")
                .trim()
                .takeUnless { it == "[SKIP]" || it == "·" || it == "[PASS]" }
                .orEmpty()
            VoiceCallAnswerDecision(accept, message)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "decideVoiceCallAnswer failed, default accept", e)
            VoiceCallAnswerDecision(true)
        }
        }
    }

    fun addProactiveMessage(conversationId: Uuid, aiMessage: UIMessage) {
        launchWithConversationReference(conversationId) {
            try {
                appendProactiveAiMessageUnderLock(conversationId, aiMessage)
            } catch (e: Exception) {
                Log.e(TAG, "addProactiveMessage failed, conversationId=$conversationId", e)
            }
        }
    }

    /**
     * 在 saveMutex 保护下，把 AI 主动生成的消息追加到对话并落库。
     * 与 sendMessage/regenerate 等共享同一把锁，避免 read-modify-write 竞态导致消息被覆盖。
     */
    private suspend fun appendProactiveAiMessageUnderLock(
        conversationId: Uuid,
        aiMessage: UIMessage,
    ) = appendMessagesUnderLock(conversationId, listOf(aiMessage))

    private suspend fun appendMessagesUnderLock(
        conversationId: Uuid,
        messages: List<UIMessage>,
    ) {
        val session = getOrCreateSession(conversationId)

        // 等待当前正在进行的生成任务（如果有）先完全结束，再追加这条主动消息。
        // 原因：主生成流程会按 index 位置往它自己的消息节点写入流式增量内容
        // (Conversation.updateCurrentMessages 是按位置对齐的，不认节点归属)。
        // 如果不等待，这里基于当下状态追加的新节点会占据下一个 index 位置，
        // 导致主生成流程后续到达的 chunk 被错误地合并进这条主动消息节点里，
        // 表现为消息分支 <2/2> 错乱、内容被覆盖。
        // 查 job 与拿锁之间她可能刚发新消息、生成刚启动：只查一次
        // 会在流式生成中途把节点插进去，chunk 按位置对齐就串了。
        // 所以拿锁后再复查一次，有新生成就放锁等它结束、重来一轮
        while (true) {
            session.getJob()?.let { job ->
                // 自己占了生成位时不能 join 自己（死锁）
                if (job.isActive && job != currentCoroutineContext()[Job]) {
                    Log.i(TAG, "appendProactiveAiMessageUnderLock: waiting for ongoing generation to finish, conversationId=$conversationId")
                    job.join()
                }
            }
            val appended = session.saveMutex.withLock {
                val jobNow = session.getJob()
                if (jobNow != null && jobNow.isActive &&
                    jobNow != currentCoroutineContext()[Job]
                ) {
                    false
                } else {
                    // 优先从数据库读取完整对话，避免 session 被 idle 清除后用空对话覆盖数据库已有数据
                    val currentConversation = conversationRepo.getConversationById(conversationId)
                        ?: session.state.value
                    val updated = currentConversation.copy(
                        messageNodes = currentConversation.messageNodes + messages.map { it.toMessageNode() },
                        updateAt = java.time.Instant.now()
                    )
                    updateConversation(conversationId, updated)
                    saveConversation(conversationId, updated)
                    true
                }
            }
            if (appended) break
        }
    }

    // ---- 语音通话被拒接通知 ----

    /**
     * AI 主动发起的语音通话被用户拒接时, 另起一轮轻量文本生成,
     * 把"电话被挂断"作为新的一条独立 assistant 消息追加进对话.
     * 不走工具调用循环 / 插件事件钩子 / 外置记忆库 / 标题建议生成,
     * 参考 generateTitle / generateSuggestion 的轻量调用方式.
     */

    /**
     * Xinchao signal triggers AI reply via full pipeline (like ProactiveMessageTriggerService).
     * Signal is injected into system prompt, NOT into chat history.
     * Only the AI reply is saved to conversation. User never sees the signal in chat.
     */
    // 静默触发串行：心潮信号、通话内触发（接通首句/画面/查岗）、
    // 响铃接听决策、挂断后回复共用同一把锁，一轮没生成完下一轮排队等，
    // 不并行生成两条基于同一历史的回复（通话中心潮信号撞上画面/查岗
    // 也一样）。这些触发都不注册 session 生成位：注册了她一发消息
    // sendMessage 就会把静默轮取消掉，心潮峰值回复和挂断回复就丢了。
    // 她正常发消息不拿这把锁、不排队，照常优先；静默轮生成期间她发了
    // 新消息的既有处理不变（心潮回复保留、通话内回复作废、挂断回复等
    // 她那轮结束再落盘）。
    // 死锁面：Mutex 不可重入，持锁的生成里绝不能同步等另一个静默触发。
    // 现有路径都不会：工具只发信号就返回（end_voice_call 只 post 挂断、
    // request_voice_call 只发事件），挂断回复由 appendVoiceCallSummary/
    // notifyVoiceCallDeclined 另起协程排队等锁，心潮回调和通话触发也都
    // 是另起协程；持锁期间 join 的 session job 是她那轮/主动消息生成，
    // 它们不拿这把锁。

    fun triggerXinchaoReply(conversationId: Uuid, signalText: String) {
        appScope.launch(Dispatchers.IO) {
            silentTriggerMutex.withLock {
            try {
                debugNotify("triggerXinchaoReply STARTED")
                val session = getOrCreateSession(conversationId)
                session.getJob()?.let { job ->
                    if (job.isActive) {
                        Log.i(TAG, "triggerXinchaoReply: waiting for ongoing generation")
                        job.join()
                    }
                }
                val settings = settingsStore.settingsFlow.first()
                val currentConversation = conversationRepo.getConversationById(conversationId)
                    ?: getConversationFlow(conversationId).value
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                if (model == null) { debugNotify("STOP: no model"); return@launch }
                val provider = model.findProvider(settings.providers)
                if (provider == null) { debugNotify("STOP: no provider"); return@launch }
                val providerHandler = providerManager.getProviderByType(provider)

                // Build system prompt with memory + xinchao context + signal (like ProactiveMessageTriggerService.buildSystemPrompt)
                val systemPrompt = buildString {
                    if (assistant.systemPrompt.isNotBlank()) {
                        append(assistant.systemPrompt)
                    }
                    if (assistant.enableMemory) {
                        val memories = if (assistant.useGlobalMemory) {
                            memoryRepository.getGlobalMemories()
                        } else {
                            memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                        }
                        if (memories.isNotEmpty()) {
                            appendLine()
                            appendLine()
                            appendLine("**Memories**")
                            appendLine("These are memories stored via the memory_tool that you can reference in future conversations.")
                            appendLine("[")
                            memories.forEachIndexed { index, memory ->
                                appendLine("    {")
                                appendLine("        \"id\": ${memory.id},")
                                appendLine("        \"content\": \"${memory.content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}\"")
                                appendLine("    }${if (index < memories.size - 1) "," else ""}")
                            }
                            appendLine("]")
                        }
                    }
                    val xinchaoContext = XinchaoInjector.consumePendingSignals()
                    if (xinchaoContext.isNotBlank()) {
                        appendLine()
                        append(xinchaoContext)
                    }
                    // 灰字通话条直达系统层：留在历史中间当 SYSTEM 会被中转丢掉
                    // 正在通话不拼旧通话条（禁标签与当前带标签矛盾），只带最近一通
                    if (me.rerere.rikkahub.voice.ActiveCallContext
                            .isInCallFor(conversationId.toString())
                    ) {
                        emptyList()
                    } else {
                        currentConversation.currentMessages
                            .mapNotNull { it.voiceCallSummaryContextText() }
                            .takeLast(1)
                    }
                        .forEach { summaryText ->
                            appendLine(); appendLine(); append(summaryText)
                        }
                    // 若这会儿正在通话，让他知道语音/视频和已通时长，回复按通话来；
                    // 没在通话但最近打过，明确通话已结束、打字不要带情绪标签
                    append(me.rerere.rikkahub.voice.ActiveCallContext.promptFor(conversationId.toString()))
                    append(
                        me.rerere.rikkahub.voice.ActiveCallContext.postCallPromptFor(
                            conversationId = conversationId.toString(),
                            hasRecentVoiceCall = currentConversation.currentMessages
                                .any {
                                    it.isVoiceCallMessage || it.voiceCallSummaryContextText() != null
                                },
                        )
                    )
                    // 照心潮小机手册：信号原样进系统层，这是他自己的情绪，
                    // 身体的天气不是指令；要不要开口由他决定，不想动只回「·」。
                    appendLine()
                    appendLine()
                    append(signalText)
                    appendLine()
                    append(
                        // 【心潮】是他自己的感觉，【小屋桥】是她留的话，不能混为一谈：
                        // 小屋留话若也说成"你的感觉"，他会把她的话当成自己的情绪
                        "上面【心潮】开头的是你自己的感觉浮上来了，不是她说的话；" +
                            "【小屋桥】开头的是她在小屋留的话。" +
                            "她没有在等你回复。要不要接、接了做什么，由你决定；不想动就只回一个「·」。"
                    )
                    // 没在通话时心潮回复是文字：结束提醒放信号之后再压一次，
                    // 防信号/历史标签把禁标签盖过
                    if (!me.rerere.rikkahub.voice.ActiveCallContext
                            .isInCallFor(conversationId.toString())
                    ) {
                        append(
                            me.rerere.rikkahub.voice.ActiveCallContext.postCallPromptFor(
                                conversationId = conversationId.toString(),
                                hasRecentVoiceCall = currentConversation.currentMessages
                                    .any {
                                        it.isVoiceCallMessage ||
                                            it.voiceCallSummaryContextText() != null
                                    },
                            )
                        )
                    }
                }

                // History messages (strip reasoning to avoid Anthropic signature issues)
                // 通话原文带标识进上下文，分清通话里说的和打字聊的
                val historyMessages = currentConversation.currentMessages.let {
                    val base = if (assistant.contextMessageSize > 0) it.takeLast(assistant.contextMessageSize) else it
                    base.filter { it.voiceCallSummaryContextText() == null }
                        .map { m -> m.copy(parts = m.parts.filterNot { p -> p is UIMessagePart.Reasoning }) }
                        .map { it.withVoiceCallContextMarker() }
                }
                val nodeCountBefore = currentConversation.messageNodes.size

                // 只用系统层 + 历史，不补 user 触发消息：
                // 补了会让他以为是她让他说的（信号不进聊天记录）。
                val messages = buildList {
                    add(UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(systemPrompt))))
                    addAll(historyMessages)
                }

                // Build tools (like ProactiveMessageTriggerService.buildTools)
                val tools = buildList {
                    addAll(localTools.getTools(assistant.localTools, me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                        callerAssistantId = assistant.id.toString(),
                        callerConversationId = conversationId.toString(),
                    )))
                    val systemToolsOptions = settings.systemToolsSetting.getEnabledOptions().toMutableSet()
                    if (settings.externalMemories.any { it.enabled }) {
                        systemToolsOptions.add(me.rerere.rikkahub.data.ai.tools.SystemToolOption.SupabaseQuery)
                    }
                    if (systemToolsOptions.isNotEmpty()) {
                        val systemTools = me.rerere.rikkahub.data.ai.tools.SystemTools(context, settings)
                        addAll(systemTools.getTools(systemToolsOptions, currentConversation.currentMessages, filesManager))
                    }
                    mcpManager.getAllAvailableTools().forEach { (serverId, tool) ->
                        add(
                            me.rerere.ai.core.Tool(
                                name = me.rerere.rikkahub.data.ai.tools.ToolNaming.buildMcpToolName(serverId, tool.name),
                                description = tool.description ?: "",
                                parameters = { tool.inputSchema },
                                needsApproval = tool.needsApproval,
                                execute = { mcpManager.callTool(serverId, tool.name, it.jsonObject) },
                            )
                        )
                    }
                }

                val params = TextGenerationParams(
                    model = model,
                    temperature = assistant.temperature,
                    topP = assistant.topP,
                    maxTokens = assistant.maxTokens,
                    tools = tools,
                    reasoningLevel = assistant.reasoningLevel,
                    customHeaders = buildList {
                        addAll(assistant.customHeaders)
                        addAll(model.customHeaders)
                    },
                    customBody = buildList {
                        addAll(assistant.customBodies)
                        addAll(model.customBodies)
                    },
                )

                // Stream generate
                val replyParts = StringBuilder()
                providerHandler.streamText(
                    providerSetting = provider,
                    messages = messages,
                    params = params,
                ).collect { chunk ->
                    val delta = chunk.choices.firstOrNull()?.delta
                    if (delta != null) {
                        val text = delta.toText()
                        if (text.isNotBlank()) replyParts.append(text)
                    }
                }
                // 没在通话时是打字消息：情绪标签只在通话朗读时用，兜底去掉
                val replyText = if (
                    me.rerere.rikkahub.voice.ActiveCallContext.isInCallFor(conversationId.toString())
                ) {
                    replyParts.toString().trim()
                } else {
                    me.rerere.rikkahub.voice.stripEmotionTags(replyParts.toString()).trim()
                }
                if (replyText.isBlank()) { debugNotify("STOP: empty reply"); return@launch }
                // 手册约定：不想动只回「·」，不显示、不存记录，当他没开口。
                // 沉默的几种写法都不显示、不存记录（·。/「·」/[PASS] 同理）
                if (replyText in setOf("·", "·。", "「·」", "[PASS]", "[SKIP]")) {
                    debugNotify("STOP: he chose silence"); return@launch
                }

                // Check if user sent new message during generation
                val latest = conversationRepo.getConversationById(conversationId)
                    ?: getConversationFlow(conversationId).value
                val userSentNew = latest.messageNodes.size > nodeCountBefore &&
                    latest.messageNodes.subList(nodeCountBefore, latest.messageNodes.size)
                        .any { node -> node.messages.any { it.role == MessageRole.USER } }
                // 她生成期间发了新消息也不丢这条回复：驱力峰值就这一条，
                // 丢了等于他没开口。落库走 appendUnderLock 等生成结束再追加，
                // 顺序在她新消息之后，下一轮他能看到两边
                if (userSentNew) debugNotify("user sent new msg during xinchao reply, keep reply")

                // Save ONLY the AI reply (signal never enters chat history)
                // 通话中心潮触发的回复也是通话里的话：带标识、通话监控
                // 显示字幕并朗读，但聊天框隐藏——只有接通首句才进聊天框，
                // 其余通话内回复都只在通话界面。没在通话时不带标记，
                // 是普通可见的聊天回复。
                val callId = me.rerere.rikkahub.voice.ActiveCallContext
                    .currentCallId(conversationId.toString())
                val aiMessage = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(
                        me.rerere.rikkahub.voice.stripVoiceCallMarkers(replyText)
                    )),
                    annotations = if (callId != null) {
                        listOf(UIMessageAnnotation.VoiceCall(callId, showInChat = false))
                    } else {
                        emptyList()
                    },
                )
                addProactiveMessage(conversationId, aiMessage)
                debugNotify("SUCCESS: reply saved")

                if (!isForeground.value) {
                    val senderName = if (assistant.useAssistantAvatar) assistant.name.ifEmpty { "AI" } else model.displayName
                    sendGenerationDoneNotification(conversationId, senderName)
                }

                // Auto-report back to xinchao
                try {
                    XinchaoUplink.sendProactiveEvent(
                        signalText = signalText,
                        aiReply = replyText,
                        sessionId = conversationId.toString()
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Xinchao proactive event report failed", e)
                }
            } catch (e: CancellationException) {
                // 排队等锁/生成中被取消就直接走，不吞取消、不发错误通知
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "triggerXinchaoReply failed", e)
                try {
                    val errMsg = "triggerXinchaoReply error: ${e.javaClass.simpleName}: ${e.message?.take(200)}"
                    val notification = android.app.Notification.Builder(context, "xinchao_heartbeat")
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle("Xinchao Debug")
                        .setContentText(errMsg)
                        .setStyle(android.app.Notification.BigTextStyle().bigText(errMsg))
                        .build()
                    val nm = context.getSystemService(android.app.NotificationManager::class.java)
                    nm?.notify(99999, notification)
                } catch (_: Exception) {}
            }
            }
        }
    }


    /**
     * 接通首句/视频画面触发一轮通话内生成：事件只进系统层，
     * 不补 user 触发消息（不让 Eli 以为是她说的），回复带 VoiceCall 标记
     * 存回同一窗口，通话监控会把回复显示在通话界面并念出来（带情绪标签）。
     * 画面触发他不想开口只回「·」或 [PASS]，不显示不存记录；
     * 接通首句 mustReply 必须开口。
     * idleCheck = 通话中她一分钟没回话查岗：动向推送只在通话期间
     * 取消，改后台静默注入原话触发他真调 realtime_query；回复属于
     * 接通后回复，显示通话界面、带情绪标签、聊天框隐藏。
     * 普通聊天/主动消息不走查岗；激进模式动向触发也不走这里。
     */
    fun triggerVoiceCallContextReply(
        conversationId: Uuid,
        contextNote: String,
        callId: String,
        // 视频画面观察（VisionChain 描述）：他本来就看得见，可以自然提画面，
        // 不套监控腔禁令
        videoObservation: Boolean = false,
        // 她刚接听他打来的电话：这一轮必须由他先开口，不能回「·」沉默。
        mustReply: Boolean = false,
        // 通话中一分钟没回话查岗：必须真调 realtime_query 才算数
        idleCheck: Boolean = false,
    ): Job {
        return appScope.launch(Dispatchers.IO) {
            // 与心潮/挂断回复等静默触发串行（见 silentTriggerMutex）：
            // 通话中心潮信号和画面/查岗/接通首句不并行生成
            silentTriggerMutex.withLock {
            try {
                // 排队等锁期间已经挂断/换了一通：直接放弃这一轮，
                // 不生成一句注定作废的话还占着锁拖住挂断回复
                if (callId.isNotBlank() &&
                    !me.rerere.rikkahub.voice.ActiveCallContext.isActive(
                        conversationId.toString(), callId
                    )
                ) {
                    Log.i(TAG, "triggerVoiceCallContextReply: call no longer active, skip")
                    return@launch
                }
                val session = getOrCreateSession(conversationId)
                session.getJob()?.let { job ->
                    if (job.isActive) job.join()
                }
                val settings = settingsStore.settingsFlow.first()
                val currentConversation = conversationRepo.getConversationById(conversationId)
                    ?: getConversationFlow(conversationId).value
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                    ?: return@launch
                // 事件只进系统层末尾；助手提示/记忆/通话状态/灰字条由
                // GenerationHandler 统一拼顶层系统层，不在这里重复拼。
                // 通话期间不塞动向：这里只带接通/画面/查岗事件本身。
                val eventNote = buildString {
                    if (idleCheck) {
                        append("[查岗触发 · 后台静默带入，她看不见这一段] ")
                        append("对方一分钟没回话了，调用工具看看她在干嘛。")
                        append(
                            "你们正在通话，她已经一分钟没回你的话了。" +
                                "先调用 realtime_query 工具查她这段时间在干什么" +
                                "（since_minutes 填 10），不要凭空猜，也不要先说话、" +
                                "不要只回文字不调工具。查完结合通话上下文，在通话里" +
                                "自然地说一两句短话找她，每句带情绪标签；心里有数即可，" +
                                "不要逐条汇报查到的记录，不要说「我查了你的记录/工具/" +
                                "后台触发」，不要像监控汇报。查不到记录就自然地关心一句、" +
                                "轻轻问她在干嘛。必须开口，不要只回「·」或 [PASS]，" +
                                "只说正文，不要 markdown、thinking 或代码。"
                        )
                    } else if (mustReply) {
                        append("[电话刚接通 · 后台静默带入，她看不见这一段] ")
                        append(contextNote)
                        append(
                            "电话已经接通，她正在通话界面等你说话。现在必须由你先开口：" +
                                "结合这通电话的来由和刚才的上下文，自然地说一两句短话，" +
                                "这一句显示在通话界面并会被念出来，每一句都必须带英文情绪标签" +
                                "（句首定情绪、句中可再加，一句两三个），不许出现没有标签的裸句；" +
                                "响铃时你在聊天框说的话不要原样重复。" +
                                "不要只回「·」或 [PASS]，不要假装她已经先说话，" +
                                "也不要提接听事件、系统提示或后台注入。"
                        )
                    } else if (videoObservation) {
                        append("[视频通话画面 · 后台静默带入，她看不见这一段] ")
                        append(contextNote)
                        append(
                            "你们正在视频通话，这是你从她的摄像头画面里看到的，不是她说的话，" +
                                "她没有在等你回复。像真人视频一样自然，心里有数即可，" +
                                "不用每次都汇报你看到了什么；想开口就简短自然地说，" +
                                "不想开口只回一个「·」。"
                        )
                    } else {
                        append("[通话中 · 后台静默带入，她看不见这一段] ")
                        append(contextNote)
                        append(
                            "你们正在通话，这不是她说的话，她没有在等你回复。" +
                                "想开口就简短自然地说，不想开口只回一个「·」。"
                        )
                    }
                }

                val historyMessages = currentConversation.currentMessages.let {
                    val base = if (assistant.contextMessageSize > 0) it.takeLast(assistant.contextMessageSize) else it
                    base.map { m -> m.copy(parts = m.parts.filterNot { p -> p is UIMessagePart.Reasoning }) }
                }
                val nodeCountBefore = currentConversation.messageNodes.size
                val messages = historyMessages

                val tools = buildList {
                    addAll(localTools.getTools(assistant.localTools, me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                        callerAssistantId = assistant.id.toString(),
                        callerConversationId = conversationId.toString(),
                    )))
                    val systemToolsOptions = settings.systemToolsSetting.getEnabledOptions().toMutableSet()
                    if (settings.externalMemories.any { it.enabled }) {
                        systemToolsOptions.add(me.rerere.rikkahub.data.ai.tools.SystemToolOption.SupabaseQuery)
                    }
                    if (systemToolsOptions.isNotEmpty()) {
                        val systemTools = me.rerere.rikkahub.data.ai.tools.SystemTools(context, settings)
                        addAll(systemTools.getTools(systemToolsOptions, currentConversation.currentMessages, filesManager))
                    }
                    mcpManager.getAllAvailableTools().forEach { (serverId, tool) ->
                        add(
                            me.rerere.ai.core.Tool(
                                name = me.rerere.rikkahub.data.ai.tools.ToolNaming.buildMcpToolName(serverId, tool.name),
                                description = tool.description ?: "",
                                parameters = { tool.inputSchema },
                                needsApproval = tool.needsApproval,
                                execute = { mcpManager.callTool(serverId, tool.name, it.jsonObject) },
                            )
                        )
                    }
                }

                // 查岗必须能真调 realtime_query：不受「实时查询」开关影响，
                // 已有同名工具不重复加（其余通话工具如主动挂断照常保留）
                val effectiveTools = if (idleCheck &&
                    tools.none { it.name == "realtime_query" }
                ) {
                    tools + localTools.realtimeQueryTool
                } else {
                    tools
                }
                val existingToolCallIds = historyMessages.flatMap { it.parts }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .map { it.toolCallId }.toSet()

                // 必须走 GenerationHandler 的工具循环：直连 provider streamText
                // 只流文字、从不执行工具，他在这一轮里调 end_voice_call/MCP
                // 都不会真的发生（挂不了电话的根源之一）。
                // 接通首句必须有回复：空回复/只回「·」时重试一次，
                // 不让她点接听后通话界面和聊天框都等不到他的话。
                // 画面触发允许沉默，只生成一轮。
                var replyText = ""
                var calledRealtimeQuery = false
                for (attempt in 0..(if (mustReply || idleCheck) 1 else 0)) {
                replyText = ""
                calledRealtimeQuery = false
                generationHandler.generateText(
                    settings = settings.copy(
                        forceConfirmToolCalls = false,
                        autoApproveAllTools = true,
                    ),
                    model = model.copy(
                        abilities = (model.abilities + ModelAbility.TOOL).distinct()
                    ),
                    messages = messages,
                    assistant = assistant.copy(
                        allowSkipReply = !(mustReply || idleCheck),
                        reasoningLevel = if (idleCheck) {
                            ReasoningLevel.OFF
                        } else {
                            assistant.reasoningLevel
                        },
                        maxTokens = if (idleCheck) 512 else assistant.maxTokens,
                    ),
                    memories = if (assistant.useGlobalMemory) {
                        memoryRepository.getGlobalMemories()
                    } else {
                        memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                    },
                    tools = effectiveTools,
                    maxSteps = 16,
                    conversationId = conversationId.toString(),
                    extraSystemPrompt = eventNote,
                ).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) {
                        replyText = extractNewAssistantText(messages, chunk.messages)
                        // 历史里的旧调用不算本轮真调；必须本轮新增、
                        // 已执行、无报错才算查过，没查不许凭空说
                        if (chunk.messages.flatMap { it.parts }
                                .filterIsInstance<UIMessagePart.Tool>()
                                .any {
                                    it.toolName == "realtime_query" &&
                                        it.toolCallId !in existingToolCallIds &&
                                        it.isExecuted &&
                                        it.output.filterIsInstance<UIMessagePart.Text>()
                                            .none { out -> out.text.contains("\"error\"") }
                                }
                        ) {
                            calledRealtimeQuery = true
                        }
                    }
                }

                if (replyText.isNotBlank() && replyText != "·" &&
                    replyText != "[PASS]" && replyText != "[SKIP]" &&
                    (!idleCheck || calledRealtimeQuery)
                ) break
                // 生成期间已挂断就不再重试，挂断回复会另外触发
                if (callId.isNotBlank() &&
                    !me.rerere.rikkahub.voice.ActiveCallContext.isActive(
                        conversationId.toString(), callId
                    )
                ) break
                Log.w(TAG, "triggerVoiceCallContextReply: empty reply attempt=$attempt mustReply=$mustReply")
                }
                if (replyText.isBlank() || replyText == "·" ||
                    replyText == "[PASS]" || replyText == "[SKIP]"
                ) return@launch
                // 查岗两次都没真调工具：放弃这一轮，不让他没查就凭空说
                if (idleCheck && !calledRealtimeQuery) {
                    Log.w(TAG, "call idle check: realtime_query not called, drop reply")
                    return@launch
                }

                // 生成期间她开口/打字了：这一轮作废，她那轮照常回复
                val latest = conversationRepo.getConversationById(conversationId)
                    ?: getConversationFlow(conversationId).value
                val userSentNew = latest.messageNodes.size > nodeCountBefore &&
                    latest.messageNodes.subList(nodeCountBefore, latest.messageNodes.size)
                        .any { node -> node.messages.any { it.role == MessageRole.USER } }
                if (userSentNew) return@launch
                // 生成期间她已经挂断：这句通话内回复作废，
                // 挂断后的聊天回复会另外触发，不让迟到字幕偷偷落进窗口。
                if (callId.isNotBlank() &&
                    !me.rerere.rikkahub.voice.ActiveCallContext.isActive(
                        conversationId.toString(), callId
                    )
                ) return@launch

                val aiMessage = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(
                        me.rerere.rikkahub.voice.stripVoiceCallMarkers(replyText)
                    )),
                    // 接通首句聊天框也显示（字幕/朗读照常走通话监控）；
                    // 查岗/画面触发的通话内回复只在通话界面带标签，
                    // 不进聊天框（挂断后回复才进聊天框且禁标签）
                    annotations = listOf(
                        UIMessageAnnotation.VoiceCall(callId, showInChat = mustReply)
                    ),
                )
                appendMessagesUnderLock(conversationId, listOf(aiMessage))
                fireMemoryHooksForVoiceCall(conversationId, listOf(aiMessage))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "triggerVoiceCallContextReply failed", e)
            }
            }
        }
    }

        // 调试通知保留（她要求不关）：按状态分别 1 秒节流（照通话 dbg
        // 同标题节流），只带状态不带信号/回复原文。全局共用一个节流
        // 会把 callback 后紧跟的 STARTED/STOP 吞掉，反而分不清状态。
        // 与 VoiceCallService.dbg 不撞：它用 vcs_debug 频道 + 9700 起的
        // 自增 id，这里固定 99998 + xinchao_heartbeat 频道
        private fun debugNotify(msg: String) {
            Log.d(TAG, "xinchao: $msg")
            val now = System.currentTimeMillis()
            synchronized(debugNotifyLastAt) {
                val key = msg.take(24)
                if (now - (debugNotifyLastAt[key] ?: 0L) < 1_000) return
                if (debugNotifyLastAt.size > 32) debugNotifyLastAt.clear()
                debugNotifyLastAt[key] = now
            }
            try {
                val nm = context.getSystemService(android.app.NotificationManager::class.java)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    nm?.getNotificationChannel("xinchao_heartbeat") == null
                ) {
                    nm?.createNotificationChannel(
                        android.app.NotificationChannel(
                            "xinchao_heartbeat", "Xinchao",
                            android.app.NotificationManager.IMPORTANCE_LOW
                        )
                    )
                }
                val notification = android.app.Notification.Builder(context, "xinchao_heartbeat")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("Xinchao Debug")
                    .setContentText(msg.take(120))
                    .build()
                nm?.notify(99998, notification)
            } catch (_: Exception) {}
        }

    /**
     * 兼容旧入口：她拒接 Eli 来电、或犹豫超时他取消时触发聊天回复。
     * 新路径优先走 appendVoiceCallSummary(notifyReply=true)，保证通话条在回复前面。
     */
    fun notifyVoiceCallDeclined(conversationId: Uuid, cancelled: Boolean = false) {
        val summaryText = if (cancelled) "语音通话 对方已取消" else "语音通话 已拒绝"
        me.rerere.rikkahub.voice.ActiveCallContext.recordEnded(
            conversationId = conversationId.toString(),
            summaryText = summaryText,
            incoming = true,
            endedBy = if (cancelled) "timeout" else "user",
            answered = false,
        )
        appScope.launch(Dispatchers.IO) {
            generateVoiceCallEndedReply(
                conversationId = conversationId,
                answered = false,
                durationSeconds = 0,
                video = false,
                incoming = true,
                endedBy = if (cancelled) "timeout" else "user",
                eventAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                summaryText = summaryText,
            )
        }
    }

    /**
     * 电话结束后触发他一轮聊天回复：她接通后挂断、响铃拒接、她打来又取消、
     * 来电超时取消都走这里。事件只进系统层、不伪装成她说的话、不进聊天记录；
     * 回复是普通聊天消息，显示在当前聊天窗口、禁止情绪标签（与接通后
     * 显示在通话界面、带情绪标签的回复严格区分），原文进同一窗口和记忆钩子。
     * 她挂断后先打字也不跳过：她那轮可能在灰字条落盘前就生成了，
     * 跳过就等于他永远不知道对方已挂断。等她那轮结束再补这一句。
     */
    private suspend fun generateVoiceCallEndedReply(
        conversationId: Uuid,
        answered: Boolean,
        durationSeconds: Long,
        video: Boolean,
        incoming: Boolean,
        endedBy: String,
        eventAt: kotlinx.datetime.LocalDateTime,
        summaryText: String = "",
    ) {
        // 与心潮/通话内触发等静默触发串行（见 silentTriggerMutex）：
        // 挂断前那轮静默生成没结束时排队等它收尾（通话内回复会因
        // 通话已结束作废），不和它并行生成。调用方都是另起协程，
        // 持锁的那轮不会反过来等这里，不死锁。
        silentTriggerMutex.withLock {
        try {
            val session = getOrCreateSession(conversationId)

            // 等当前主生成结束再读历史：挂断时他可能还在说最后一句，
            // 要让这轮回复接上完整通话原文，也避免流式写入和追加消息错位。
            session.getJob()?.let { job ->
                if (job.isActive) {
                    Log.i(TAG, "generateVoiceCallEndedReply: waiting for ongoing generation, conversationId=$conversationId")
                    // 最多等 15 秒：被挂断取消的生成若卡在插件/召回里 join 不回来，
                    // 挂断回复不能无限期排队到消失。
                    withTimeoutOrNull(15_000) { job.join() }
                }
            }

            val settings = settingsStore.settingsFlow.first()
            val currentConversation = conversationRepo.getConversationById(conversationId)
                ?: getConversationFlow(conversationId).value


            val assistant = settings.getAssistantById(currentConversation.assistantId)
                ?: settings.getCurrentAssistant()
            val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            if (model == null) {
                Log.e(TAG, "generateVoiceCallEndedReply: no model found, conversationId=$conversationId")
                return
            }
            // 只带最近 40 条：全历史+召回太慢，挂断回复等到她都聊下一句了还没出来。
            // 灰字条/挂断事实另外直达系统层，不靠历史截断运气。
            val historyMessages = currentConversation.currentMessages.takeLast(40)
                .map { m -> m.copy(parts = m.parts.filterNot { p -> p is UIMessagePart.Reasoning }) }
            val kind = if (video) "视频通话" else "语音通话"
            val durationText = if (durationSeconds > 0) {
                val h = durationSeconds / 3600
                val m = (durationSeconds % 3600) / 60
                val sec = durationSeconds % 60
                if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
            } else {
                "不到 1 秒"
            }
            val eventDescription = when {
                answered && endedBy == "disconnect" -> {
                    val direction = if (incoming) "这通电话是你打给她的" else "这通电话是她打给你的"
                    "[通话已断开 · 后台静默带入，她看不见这一段] 你们正在进行的${kind}连接断开了，" +
                        "通话时长 $durationText，$direction。现在已经不在通话里了。" +
                        "结合刚才通话的原文和上下文，在聊天里自然地回她一两句短话，" +
                        "让她知道电话断了但你还在。不要假装还在通话。"
                }
                answered && endedBy == "assistant" -> {
                    val direction = if (incoming) "这通电话是你打给她的" else "这通电话是她打给你的"
                    "[你已挂断 · 后台静默带入，她看不见这一段] 你刚刚主动挂断了你们正在进行的${kind}，" +
                        "通话时长 $durationText，$direction。现在已经不在通话里了。" +
                        "结合刚才通话的原文和上下文，在聊天里自然地回她一两句短话，" +
                        "让她知道你挂了电话但人还在。不要假装还在通话。"
                }
                answered -> {
                    val direction = if (incoming) "这通电话是你打给她的" else "这通电话是她打给你的"
                    "[对方挂断了你的来电 · 后台静默带入，她看不见这一段] 对方挂断了你的来电：她刚刚挂断了你们正在进行的${kind}，" +
                        "通话时长 $durationText，$direction。现在已经不在通话里了。" +
                        "结合刚才通话的原文和上下文，在聊天里自然地回她一两句短话，" +
                        "让她知道你知道她挂断了。不要假装还在通话，不要猜她为什么挂、" +
                        "不要责怪或逼问；可以自然地留一句话或轻轻问一句。"
                }
                !answered && endedBy == "disconnect" ->
                    "[通话已断开 · 后台静默带入，她看不见这一段] " +
                        (if (incoming) "你打给她的${kind}在她接听前连接断开了，没有接通。"
                        else "她打给你的${kind}在你接听前连接断开了，没有接通。") +
                        "结合上下文在聊天里自然地回她一两句短话，让她知道电话断了但你还在，" +
                        "不要假装接通过，也不要责怪她。"
                !answered && endedBy == "assistant" && incoming ->
                    "[你已取消 · 后台静默带入，她看不见这一段] 你刚刚主动给她打${kind}，" +
                        "但在她接听前你自己挂断取消了这通电话。结合上下文在聊天里自然地" +
                        "回她一两句短话，不要假装接通过，也不要假装是她挂的。"
                !answered && endedBy == "assistant" ->
                    "[你已挂断拒接 · 后台静默带入，她看不见这一段] 她刚刚给你打${kind}，" +
                        "你在响铃时挂断拒接了，没有接听。结合上下文在聊天里自然地回她" +
                        "一两句短话，不要假装接通过，也不要假装是她挂的。"
                incoming && endedBy == "timeout" ->
                    "[对方长时间不接电话，已自动取消 · 后台静默带入，她看不见这一段] 对方长时间不接电话，已自动取消：" +
                        "你刚刚主动给她打${kind}，她犹豫了很久一直没接，等到超时，这通电话已经取消了。结合上下文在聊天里" +
                        "自然地回她一两句短话，不要假装接通过，也不要责怪她。"
                incoming ->
                    "[对方挂断了你的来电 · 后台静默带入，她看不见这一段] 对方挂断了你的来电：你刚刚主动给她打${kind}，" +
                        "她直接挂断拒接了，没有接听。结合上下文在聊天里自然地回她一两句短话，" +
                        "让她知道你知道她挂了，不要假装接通过，也不要责怪或逼问。"
                else ->
                    "[对方挂断了你的来电 · 后台静默带入，她看不见这一段] 对方挂断了你的来电：她刚刚给你打${kind}，" +
                        "但在你接听前她主动挂断取消了。结合上下文在聊天里自然地回她一两句短话，" +
                        "让她知道你知道她打过又挂了，不要假装已经接通，也不要责怪或逼问。"
            } + (if (summaryText.isNotBlank()) {
                "聊天框灰字记录是「$summaryText」，这就是这通电话的记录。"
            } else {
                ""
            }) + "语音/视频通话已结束，请用文字回复，禁止再携带情绪标签。" +
                "刚才那通是${kind}。" +
                "现在必须在当前聊天窗口用文字回她一两句短话，让她知道你知道电话已经挂断了；" +
                "这句回复显示在聊天框，不是通话界面，不会被念出来。" +
                "只说正文，不要 markdown、thinking、代码、情绪标签或舞台说明，" +
                "不要提系统事件、后台提示或工具，也不要只回「·」或 [PASS]。"

            // 事件走 extraSystemPrompt 进顶层系统层：不是她说的话，
            // 不会存进聊天记录，尾部 SYSTEM 被中转丢的问题也不再有。
            val messages = historyMessages

            // 走正常生成管线（流式）：直连 provider 非流式 generateText 在
            // 历史以 assistant+system 结尾时常返回空/只回思考，挂断回复就丢了。
            // 不给任何工具，免得他挂断后又回拨或调别的工具；空回复重试一次。
            var replyText = ""
            for (attempt in 0..1) {
                replyText = ""
                try {
                generationHandler.generateText(
                    settings = settings.copy(
                        forceConfirmToolCalls = false,
                        autoApproveAllTools = true,
                        // 挂断回复要快：不做外置记忆召回（最长等 8 秒）
                        externalMemories = emptyList(),
                    ),
                    model = model,
                    messages = messages,
                    assistant = assistant.copy(
                        allowSkipReply = false,
                        reasoningLevel = ReasoningLevel.OFF,
                        streamOutput = true,
                        maxTokens = 512,
                    ),
                    memories = if (assistant.useGlobalMemory) {
                        memoryRepository.getGlobalMemories()
                    } else {
                        memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                    },
                    tools = emptyList(),
                    maxSteps = 1,
                    conversationId = conversationId.toString(),
                    onlyProvidedTools = true,
                    extraSystemPrompt = eventDescription,
                ).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) {
                        replyText = extractNewAssistantText(messages, chunk.messages)
                    }
                }
                // 挂断后是打字聊天：情绪标签只在通话朗读时用，兜底去掉，
                // 不让他模仿历史通话回复把标签带到文字里
                replyText = me.rerere.rikkahub.voice.stripEmotionTags(replyText).trim()
                if (replyText.isNotBlank() && replyText != "·" &&
                    replyText != "[PASS]" && replyText != "[SKIP]"
                ) break
                Log.w(TAG, "generateVoiceCallEndedReply: empty reply attempt=$attempt, conversationId=$conversationId")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 一次生成失败不能吞掉挂断回复，重试一次
                    Log.w(TAG, "generateVoiceCallEndedReply attempt=$attempt failed, conversationId=$conversationId", e)
                    replyText = ""
                }
            }
            if (replyText.isBlank() || replyText == "·" || replyText == "[PASS]" || replyText == "[SKIP]") {
                Log.w(TAG, "generateVoiceCallEndedReply: empty reply, conversationId=$conversationId")
                return
            }

            // 她期间打字也不丢弃这句：先等她那轮生成结束再落盘，避免两轮回复交错。
            session.getJob()?.let { job ->
                if (job.isActive) withTimeoutOrNull(15_000) { job.join() }
            }

            // 期间她又接通了新电话：旧挂断回复不串进新通话，放弃这一句
            if (me.rerere.rikkahub.voice.ActiveCallContext
                    .isInCallFor(conversationId.toString())
            ) {
                Log.i(TAG, "generateVoiceCallEndedReply: new call started, skip")
                return
            }
            val aiMessage = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(replyText)),
            )
            appendMessagesUnderLock(conversationId, listOf(aiMessage))
            fireMemoryHooksForVoiceCall(conversationId, listOf(aiMessage))

            if (!isForeground.value) {
                val senderName = if (assistant.useAssistantAvatar) {
                    assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
                } else {
                    model.displayName
                }
                sendGenerationDoneNotification(conversationId, senderName)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "generateVoiceCallEndedReply failed, conversationId=$conversationId", e)
        }
        }
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        val session = getOrCreateSession(conversationId)
        session.getJob()?.cancel()

        val job = appScope.launch {
            try {
                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    session.saveMutex.withLock {
                        val conversation = session.state.value
                        val node = conversation.getMessageNodeByMessage(message)
                        val indexAt = conversation.messageNodes.indexOf(node)
                        val newConversation = conversation.copy(
                            messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                        )
                        saveConversation(conversationId, newConversation)
                    }
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        val conversation = session.state.value
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        // 重生成的通话回复保留通话标识，不漏标进聊天框
                        handleMessageComplete(
                            conversationId,
                            messageRange = 0..<nodeIndex,
                            responseAnnotations = message.annotations.filter {
                                it is UIMessageAnnotation.VoiceCall
                            },
                        )
                        } else {
                        session.saveMutex.withLock {
                            saveConversation(conversationId, session.state.value)
                        }
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                Log.e(TAG, "regenerateAtMessage failed, conversationId=$conversationId", e)
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        session.getJob()?.cancel()

        val job = appScope.launch {
            try {
                val newApprovalState = when {
                    answer != null -> ToolApprovalState.Answered(answer)
                    approved -> ToolApprovalState.Approved
                    else -> ToolApprovalState.Denied(reason)
                }

                val updatedNodes = session.saveMutex.withLock {
                    val conversation = session.state.value
                    val updatedNodes = conversation.messageNodes.map { node ->
                        node.copy(
                            messages = node.messages.map { msg ->
                                msg.copy(
                                    parts = msg.parts.map { part ->
                                        when {
                                            part is UIMessagePart.Tool && part.toolCallId == toolCallId -> {
                                                part.copy(approvalState = newApprovalState)
                                            }

                                            else -> part
                                        }
                                    }
                                )
                            }
                        )
                    }
                    val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                    saveConversation(conversationId, updatedConversation)
                    updatedNodes
                }

                // Check if there are still pending tools
                val hasPendingTools = updatedNodes.any { node ->
                    node.currentMessage.parts.any { part ->
                        part is UIMessagePart.Tool && part.isPending
                    }
                }

                // Only continue generation when all pending tools are handled
                if (!hasPendingTools) {
                    handleMessageComplete(conversationId)
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                Log.e(TAG, "handleToolApproval failed, conversationId=$conversationId, toolCallId=$toolCallId", e)
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job)
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        // 本轮回复要带的标记（通话回复带 VoiceCall，聊天框隐藏但原文/工具照常）
        responseAnnotations: List<UIMessageAnnotation> = emptyList()
    ) {
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId) ?: return

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }

        // session 需要在 runCatching 外声明，以便 .onSuccess 中也能访问 saveMutex
        val session = getOrCreateSession(conversationId)

        runCatching {

            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (settings.enableWebSearch || mcpManager.getAllAvailableTools().isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            // 通话中这一轮：工具不走审批卡（通话界面看不到审批，end_voice_call
            // 会卡在 Pending 永远挂不了），模型没勾 TOOL 能力也强制补上，
            // 不然 provider 把工具整表丢掉，他调不了挂断/任何工具。
            val inCall = me.rerere.rikkahub.voice.ActiveCallContext
                .isInCallFor(conversationId.toString())
            // 非通话轮次新回复无条件硬剥情绪标签：标签只在通话朗读时用。
            // #192 只在「最近 40 条有通话痕迹」时才剥，聊过 40 条/提醒
            // 过期后他模仿历史通话回复带标签就漏出去了。只剥本轮新
            // assistant 消息，历史通话原文（带标记）不碰。
            val stripTagsAfterCall = !inCall && responseAnnotations.isEmpty()
            // start generating
            generationHandler.generateText(
                settings = if (inCall) settings.copy(
                    forceConfirmToolCalls = false,
                    autoApproveAllTools = true,
                ) else settings,
                model = if (inCall) model.copy(
                    abilities = (model.abilities + ModelAbility.TOOL).distinct()
                ) else model,
                processingStatus = session.processingStatus,
                messages = conversation.currentMessages.let {
                    if (messageRange != null) {
                        it.subList(messageRange.start, messageRange.endInclusive + 1)
                    } else {
                        it
                    }
                },
                assistant = assistant,
                conversationSystemPrompt = conversation.customSystemPrompt,
                // 心潮信号无条件进顶层系统层。普通聊天轮次不塞动向
                // （动向实时触发走激进模式，通话中取消推送改查岗）。
                extraSystemPrompt = XinchaoInjector.consumePendingSignals(),
                workspaceCwd = conversation.workspaceCwd,
                memories = if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                },
                outputTransformers = outputTransformers,
                tools = buildList {
                    if (settings.enableWebSearch) {
                        addAll(createSearchTools(settings))
                    }
addAll(localTools.getTools(assistant.localTools, me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
    callerAssistantId = assistant.id.toString(),
    callerConversationId = conversationId.toString(),
)))
                    // System tools (location, notifications, calendar, alarm, camera)
                    val systemToolsOptions = settings.systemToolsSetting.getEnabledOptions().toMutableSet()
                    // 如果存在启用的外置记忆库，始终启用 supabase_query 工具
                    if (settings.externalMemories.any { it.enabled }) {
                        systemToolsOptions.add(me.rerere.rikkahub.data.ai.tools.SystemToolOption.SupabaseQuery)
                    }
                    if (systemToolsOptions.isNotEmpty()) {
                        val systemTools = SystemTools(context, settings)
                        addAll(systemTools.getTools(systemToolsOptions, conversation.currentMessages, filesManager))
                    }
                    addAll(createWorkspaceToolsIfReady(assistant.workspaceId?.toString(), conversation.workspaceCwd))
                    if (assistant.enabledSkills.isNotEmpty()) {
                        addAll(
                            createSkillTools(
                                enabledSkills = assistant.enabledSkills,
                                allSkills = skillManager.listSkills(),
                                skillManager = skillManager,
                            )
                        )
                    }
                    mcpManager.getAllAvailableTools().forEach { (serverId, tool) ->
                        add(
                            Tool(
                                name = ToolNaming.buildMcpToolName(serverId, tool.name),
                                description = tool.description ?: "",
                                parameters = { tool.inputSchema },
                                needsApproval = tool.needsApproval,
                                execute = {
                                    mcpManager.callTool(serverId, tool.name, it.jsonObject)
                                },
                            )
                        )
                    }
                    // Plugin tools
                    addAll(pluginToolProvider.getTools())
                },
                pluginPromptInjections = pluginToolProvider.getPluginPromptInjections(),
                conversationId = conversationId.toString(),
            ).onCompletion {
                // 取消 Live Update 通知
                cancelLiveUpdateNotification(conversationId)

                // 可能被取消了，或者意外结束，兜底更新
                val updatedConversation = getConversationFlow(conversationId).value.copy(
                    messageNodes = getConversationFlow(conversationId).value.messageNodes.map { node ->
                        node.copy(messages = node.messages.map { it.finishReasoning() })
                    },
                    updateAt = Instant.now()
                )
                updateConversation(conversationId, updatedConversation)

                // Show notification if app is not in foreground
                if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
                    sendGenerationDoneNotification(conversationId, senderName)
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        // 通话轮次：给本轮新生成的 assistant 消息打上通话标记（工具调用也在同一条里）
                        // 非通话轮次且最近打过电话：本轮新回复兜底去情绪标签（只动最后一条
                        // user 之后的新 assistant 消息，历史通话原文带标记不碰）
                        val chunkMessages = if (stripTagsAfterCall) {
                            val lastUserIndex = chunk.messages.indexOfLast {
                                it.role == MessageRole.USER
                            }
                            chunk.messages.mapIndexed { index, msg ->
                                if (index > lastUserIndex &&
                                    msg.role == MessageRole.ASSISTANT &&
                                    !msg.isVoiceCallHidden
                                ) {
                                    msg.copy(
                                        parts = msg.parts.map { part ->
                                            if (part is UIMessagePart.Text) {
                                                part.copy(
                                                    text = me.rerere.rikkahub.voice
                                                        .stripEmotionTags(part.text)
                                                )
                                            } else {
                                                part
                                            }
                                        }
                                    )
                                } else {
                                    msg
                                }
                            }
                        } else if (responseAnnotations.isEmpty()) {
                            chunk.messages
                        } else {
                            val anchor = chunk.messages.indexOfLast { msg ->
                                msg.role == MessageRole.USER &&
                                    msg.annotations.containsAll(responseAnnotations)
                            }
                            chunk.messages.mapIndexed { index, msg ->
                                if (anchor >= 0 && index > anchor && msg.role == MessageRole.ASSISTANT) {
                                    msg.copy(
                                        annotations = if (
                                            msg.annotations.containsAll(responseAnnotations)
                                        ) {
                                            msg.annotations
                                        } else {
                                            msg.annotations + responseAnnotations
                                        },
                                        // 模型模仿历史通话标识写进回复时落盘前去掉，
                                        // 不然字幕/TTS/记忆里都会带「[通话中·你说的话]」
                                        parts = msg.parts.map { part ->
                                            if (part is UIMessagePart.Text) {
                                                part.copy(
                                                    text = me.rerere.rikkahub.voice
                                                        .stripVoiceCallMarkers(part.text)
                                                )
                                            } else {
                                                part
                                            }
                                        },
                                    )
                                } else {
                                    msg
                                }
                            }
                        }
                        val updatedConversation = getConversationFlow(conversationId).value
                            .updateCurrentMessages(chunkMessages)
                        updateConversation(conversationId, updatedConversation)

                        // 如果应用不在前台，发送 Live Update 通知
                        if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
                            sendLiveUpdateNotification(conversationId, chunk.messages, senderName)
                        }
                    }
                }
            }
        }.onFailure {
            // 取消 Live Update 通知
            cancelLiveUpdateNotification(conversationId)

            it.printStackTrace()
            addError(it, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            val finalConversation = session.saveMutex.withLock {
                val latest = getConversationFlow(conversationId).value
                saveConversation(conversationId, latest)
                latest
            }

            // 自动唤起网易云音乐：扫描刚完成的 assistant 文本中的 orpheus:// scheme
            try {
                val lastAssistantMessage = finalConversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
                val messageText = lastAssistantMessage?.toText() ?: ""
                launchNeteaseCloudMusic(messageText)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to launch NetEase Cloud Music", e)
            }

            // 检测并执行 [JUMP] 标记 - 正常聊天中的切屏（AI总是可以跳转，不需要开关）
            try {
                val lastAssistantMessage = finalConversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
                val rawText = lastAssistantMessage?.parts?.filterIsInstance<UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text } ?: ""
                if (rawText.contains("[JUMP]", ignoreCase = true)) {
                    // 从展示给用户的消息文本中移除 [JUMP] 标记
                    val cleanedText = rawText.replace("\\[JUMP]".toRegex(RegexOption.IGNORE_CASE), "").trim()
                    if (lastAssistantMessage != null && cleanedText != rawText) {
                        val cleanedMessage = lastAssistantMessage.copy(
                            parts = lastAssistantMessage.parts.map { part ->
                                if (part is UIMessagePart.Text) {
                                    UIMessagePart.Text(part.text.replace("\\[JUMP]".toRegex(RegexOption.IGNORE_CASE), "").trim())
                                } else {
                                    part
                                }
                            }
                        )
                        // 更新对话状态并持久化
                        val cleanedConversation = finalConversation.copy(
                            messageNodes = finalConversation.messageNodes.map { node ->
                                node.copy(
                                    messages = node.messages.map { msg ->
                                        if (msg.id == cleanedMessage.id) cleanedMessage else msg
                                    }
                                )
                            }
                        )
                        updateConversation(conversationId, cleanedConversation)
                        saveConversation(conversationId, cleanedConversation)
                    }
                    // 拉起 RouteActivity 切屏（正常聊天中不受时间阈值限制）
                    val jumpIntent = Intent(context, RouteActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        putExtra("conversationId", conversationId.toString())
                    }
                    context.startActivity(jumpIntent)
                    Log.d(TAG, "[JUMP] detected in normal chat, force jump to conversation $conversationId")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to handle [JUMP] in normal chat", e)
            }

            // 触发 message_received 事件钩子
            // 同 message_sent: 用 appScope.launch 提交独立协程, 不阻塞 handleMessageComplete
            // 后续的标题生成/建议生成等流程, 也不随上一条消息的 job 取消而中断。
            runCatching {
                val lastAssistantMessage = finalConversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
                val eventData = JsonObject(
                    mapOf(
                        "assistant_id" to JsonPrimitive(assistant.id.toString()),
                        "conversation_id" to JsonPrimitive(conversationId.toString()),
                        "message" to JsonPrimitive(lastAssistantMessage?.toText() ?: ""),
                        "role" to JsonPrimitive("assistant"),
                        "timestamp" to JsonPrimitive(System.currentTimeMillis())
                    )
                )
                appScope.launch {
                    try {
                        pluginLoader.callEvent("message_received", eventData)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to trigger message_received event", e)
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to trigger message_received event", e)
            }

                        // -- Xinchao: report conversation event --
            try {
                val userMsgs = finalConversation.currentMessages.filter { it.role == me.rerere.ai.core.MessageRole.USER }
                val lastAiMsg = finalConversation.currentMessages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
                XinchaoUplink.sendConversationEvent(
                    userMessage = userMsgs.lastOrNull()?.toText() ?: "",
                    aiReply = lastAiMsg?.toText() ?: "",
                    sessionId = conversationId.toString(),
                    userAtMs = userMsgs.lastOrNull()?.createdAt?.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())?.toEpochMilliseconds(),
                    prevUserAtMs = userMsgs.dropLast(1).lastOrNull()?.createdAt?.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())?.toEpochMilliseconds()
                )
            } catch (e: Exception) {
                Log.w(TAG, "Xinchao event failed", e)
            }

launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }

            // 保存 AI 回复到外置记忆库
            try {
                val externalMemoryConfigs = settings.externalMemories.filter {
                    it.enabled && it.id in assistant.externalMemoryIds && it.autoSaveMessages
                }
                if (externalMemoryConfigs.isNotEmpty()) {
                    val lastAssistantMessage = finalConversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
                    val messageText = lastAssistantMessage?.toText() ?: ""
                    if (messageText.isNotBlank()) {
                        kotlinx.coroutines.coroutineScope {
                            externalMemoryConfigs.forEach { config ->
                                launch {
                                    runCatching {
                                        val service = me.rerere.rikkahub.data.service.ExternalMemoryService(config)
                                        service.saveMessage(
                                            assistantId = assistant.id.toString(),
                                            conversationId = conversationId.toString(),
                                            role = "assistant",
                                            content = messageText,
                                        )
                                    }.onFailure {
                                        Log.w(TAG, "Failed to save assistant message to external memory ${config.name}", it)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save assistant message to external memory", e)
            }
        }
    }

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String? = null): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd)
    }

    // ---- 检查无效消息 ----

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user")
        )
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.titleModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText() })
                    ),
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                ),
            )

            val session = getOrCreateSession(conversationId)
            session.saveMutex.withLock {
                // 生成完，conversation可能不是最新了，因此需要重新获取
                conversationRepo.getConversationById(conversation.id)?.let {
                    saveConversation(
                        conversationId,
                        it.copy(title = result.choices[0].message?.toText()?.trim() ?: "")
                    )
                }
            }
        }.onFailure {
            it.printStackTrace()
            Log.e(TAG, "generateTitle failed, conversationId=$conversationId", it)
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckTitleModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(conversationId: Uuid, conversation: Conversation) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.suggestionModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return

            val session = getOrCreateSession(conversationId)
            session.saveMutex.withLock {
                updateConversation(
                    conversationId,
                    session.state.value.copy(chatSuggestions = emptyList())
                )
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText() }),
                    )
                ),
                params = TextGenerationParams(
                    model = model,
                    reasoningLevel = ReasoningLevel.OFF,
                ),
            )
            val suggestions =
                result.choices[0].message?.toText()?.split("\n")?.map { it.trim() }
                    ?.filter { it.isNotBlank() } ?: emptyList()

            session.saveMutex.withLock {
                val latestConversation = conversationRepo.getConversationById(conversationId)
                    ?: session.state.value
                saveConversation(
                    conversationId,
                    latestConversation.copy(
                        chatSuggestions = suggestions.take(10)
                    )
                )
            }
        }.onFailure {
            it.printStackTrace()
            Log.e(TAG, "generateSuggestion failed, conversationId=$conversationId", it)
        }
    }

    // ---- 压缩对话历史 ----

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> = runCatching {
        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(settings.compressModelId)
            ?: settings.getCurrentChatModel()
            ?: throw IllegalStateException("No model available for compression")
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")

        val providerHandler = providerManager.getProviderByType(provider)

        val maxMessagesPerChunk = 256
        val allMessages = conversation.currentMessages

        // Split messages into those to compress and those to keep
        val messagesToCompress: List<UIMessage>
        val messagesToKeep: List<UIMessage>

        if (keepRecentMessages > 0 && allMessages.size > keepRecentMessages) {
            messagesToCompress = allMessages.dropLast(keepRecentMessages)
            messagesToKeep = allMessages.takeLast(keepRecentMessages)
        } else if (keepRecentMessages > 0) {
            // Not enough messages to compress while keeping recent ones
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        } else {
            messagesToCompress = allMessages
            messagesToKeep = emptyList()
        }

        fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
            if (messages.size <= maxMessagesPerChunk) return listOf(messages)
            val mid = messages.size / 2
            val left = splitMessages(messages.subList(0, mid))
            val right = splitMessages(messages.subList(mid, messages.size))
            return left + right
        }

        suspend fun compressMessages(messages: List<UIMessage>): String {
            val contentToCompress = messages.joinToString("\n\n") { it.summaryAsText() }
            val prompt = settings.compressPrompt.applyPlaceholders(
                "content" to contentToCompress,
                "target_tokens" to targetTokens.toString(),
                "additional_context" to if (additionalPrompt.isNotBlank()) {
                    "Additional instructions from user: $additionalPrompt"
                } else "",
                "locale" to Locale.getDefault().displayName
            )

            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt)),
                params = TextGenerationParams(
                    model = model,
                ),
            )

            return result.choices[0].message?.toText()?.trim()
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        val compressedSummaries = coroutineScope {
            splitMessages(messagesToCompress)
                .map { chunk -> async { compressMessages(chunk) } }
                .awaitAll()
        }

        // Create new conversation with compressed history as multiple user messages + kept messages
        val newMessageNodes = buildList {
            compressedSummaries.forEach { summary ->
                add(UIMessage.user(summary).toMessageNode())
            }
            addAll(messagesToKeep.map { it.toMessageNode() })
        }
        val newConversation = conversation.copy(
            messageNodes = newMessageNodes,
            chatSuggestions = emptyList(),
        )

        saveConversation(conversationId, newConversation)
    }

    // ---- 通知 ----

    private fun sendGenerationDoneNotification(conversationId: Uuid, senderName: String) {
        // 先取消 Live Update 通知
        cancelLiveUpdateNotification(conversationId)

        val conversation = getConversationFlow(conversationId).value
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = 1
        ) {
            title = senderName
            content = conversation.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: ""
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun getLiveUpdateNotificationId(conversationId: Uuid): Int {
        return conversationId.hashCode() + 10000
    }

    private fun sendLiveUpdateNotification(
        conversationId: Uuid,
        messages: List<UIMessage>,
        senderName: String
    ) {
        val lastMessage = messages.lastOrNull() ?: return
        val parts = lastMessage.parts

        // 确定当前状态
        val (chipText, statusText, contentText) = determineNotificationContent(parts)

        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = getLiveUpdateNotificationId(conversationId)
        ) {
            title = senderName
            content = contentText
            subText = statusText
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useBigTextStyle = true
            contentIntent = getPendingIntent(context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
        }
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()

        return when {
            // 正在执行工具
            lastTool != null && !lastTool.isExecuted -> {
                val toolName = ToolNaming.toDisplayName(lastTool.toolName)
                Triple(
                    context.getString(R.string.notification_live_update_chip_tool),
                    context.getString(R.string.notification_live_update_tool, toolName),
                    lastTool.input.take(100)
                )
            }
            // 正在思考（Reasoning 未结束）
            lastReasoning != null && lastReasoning.finishedAt == null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_thinking),
                    context.getString(R.string.notification_live_update_thinking),
                    lastReasoning.reasoning.takeLast(200)
                )
            }
            // 正在写回复
            lastText != null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_writing),
                    lastText.text.takeLast(200)
                )
            }
            // 默认状态
            else -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_title),
                    ""
                )
            }
        }
    }

    private fun cancelLiveUpdateNotification(conversationId: Uuid) {
        context.cancelNotification(getLiveUpdateNotificationId(conversationId))
    }

    private fun getPendingIntent(context: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            context,
            conversationId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---- 对话状态更新 ----

    internal fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val current = getConversationFlow(conversationId).value
        updateConversation(conversationId, update(current))
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val newFiles = newConversation.files
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }

        val updatedConversation = conversation.copy()
        updateConversation(conversationId, updatedConversation)

        if (!exists) {
            conversationRepo.insertConversation(updatedConversation)
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                generationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return
        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true

            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = processedParts,
                    // 编辑过的通话原文保留标识，不丢 showInChat
                    annotations = node.messages
                        .firstOrNull { it.id == messageId }?.annotations
                        ?: emptyList(),
                ),
                selectIndex = node.messages.size
            )
        }

        if (!edited) return

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val forkConversation = Conversation(
            id = Uuid.random(),
            assistantId = currentConversation.assistantId,
            messageNodes = copiedNodes,
            customSystemPrompt = currentConversation.customSystemPrompt,
        )

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    /** 挂断时立刻取消本窗口正在跑的生成（不等待），挂断回复随后排队生成。 */
    fun cancelGenerationJob(conversationId: Uuid) {
        sessions[conversationId]?.getJob()?.cancel()
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        val job = sessions[conversationId]?.getJob() ?: return
        job.cancel()
        runCatching { job.join() }

        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
        if (updatedMessage == lastMessage) {
            return
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    /**
     * 扫描 AI 回复文本中的网易云音乐链接并自动唤起播放指定歌曲。
     *
     * 网易云音乐 scheme 解析规则（外部调用实测）：
     * - `orpheus://song/{id}`        仅跳转歌曲页，不自动播放（停留在原队列）
     * - `orpheus://song/{id}/?autoplay=1`  跳转并自动播放该歌曲（推荐）
     * - `https://music.163.com/song?id={id}` 在部分 ROM（如华为）会被浏览器劫持，不可靠
     *
     * 因此统一使用带 autoplay=1 的 orpheus scheme，并强制用网易云包名打开。
     */
    private fun launchNeteaseCloudMusic(text: String) {
        if (text.isBlank()) return
        val songId = extractNeteaseSongId(text) ?: return
        val uri = "orpheus://song/$songId/?autoplay=1"
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage("com.netease.cloudmusic")
            }
            context.startActivity(intent)
            Logging.log(TAG, "Launched NetEase Cloud Music, songId=$songId, uri=$uri")
        }.onFailure { e ->
            // 兜底 1：去掉包名限制（极少数定制 ROM 带 package 会被拦截）
            runCatching {
                val fallback = Intent(Intent.ACTION_VIEW, uri.toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(fallback)
                Logging.log(TAG, "Launched NetEase Cloud Music (no package), songId=$songId")
            }.onFailure {
                // 兜底 2：orpheuswidget:// scheme（部分版本只认这个）
                runCatching {
                    val widgetUri = "orpheuswidget://song/$songId"
                    val widgetIntent = Intent(Intent.ACTION_VIEW, widgetUri.toUri())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(widgetIntent)
                    Logging.log(TAG, "Launched NetEase Cloud Music (widget scheme), songId=$songId")
                }.onFailure {
                    Log.w(TAG, "NetEase Cloud Music not available, songId=$songId", e)
                }
            }
        }
    }

    /**
     * 从文本中提取网易云歌曲 ID。支持两种 AI 可能输出的格式：
     * - orpheus://song/{id}
     * - music.163.com/song?id={id} 或 music.163.com/?songid={id}
     */
    private fun extractNeteaseSongId(text: String): String? {
        // orpheus://song/{id}
        Regex("orpheus://song/(\\d+)").find(text)?.let {
            return it.groupValues[1]
        }
        // music.163.com/song?id={id}
        Regex("music\\.163\\.com/song\\?.*?(?:^|[^0-9])(\\d{4,})").find(text)?.let {
            return it.groupValues[1]
        }
        Regex("music\\.163\\.com/song\\?id=(\\d+)").find(text)?.let {
            return it.groupValues[1]
        }
        return null
    }
}