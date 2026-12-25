/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.data.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.DEVICE_EVENT_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.context.GlobalContext

private const val TAG = "DeviceEventAiTrigger"

/**
 * 激进模式常驻前台服务（楠楠 2026-12-24 纠正：动向取消只限打电话期间，
 * 激进模式恢复）：
 * - 监听亮屏/锁屏、轮询应用切换/回桌面，并接收实时记录
 *   （软件开关/聊天打字/系统通知，见 RealtimeInjection 监听者）；
 * - 动向实时触发他思考：防抖收集 + 最小间隔限流，注入只带简化
 *   动向流程（一句话量级，不带原文），细节他自己调 realtime_query；
 * - 打电话期间（响铃或接通）动向直接丢弃、不排队、不抢通话生成，
 *   通话结束后新的动向恢复正常触发；通话内改一分钟没回话查岗
 *   （见 VoiceCallService）。
 * - AI 思考复用 ProactiveMessageTriggerService，连当前窗口上下文。
 */
class DeviceEventAiTriggerService : Service() {

    companion object {
        const val NOTIFICATION_ID = 20005
        private const val POLL_INTERVAL_MS = 3000L
        // 默认防抖延迟（毫秒），仅在读取设置失败/值非法时兜底使用
        private const val DEFAULT_DEBOUNCE_DELAY_MS = 30_000L

        fun startIfEnabled(context: Context) {
            try {
                CoroutineScope(Dispatchers.IO).launch {
                    val settingsStore = GlobalContext.get().get<SettingsStore>()
                    val settings = settingsStore.settingsFlowRaw.first()
                    // 激进模式独立开关：不依赖、也不误关主动消息
                    if (settings.proactiveMessageSetting.aggressiveModeEnabled) {
                        try {
                            context.startForegroundService(
                                Intent(context, DeviceEventAiTriggerService::class.java)
                            )
                            Log.d(TAG, "startIfEnabled: started foreground service")
                        } catch (e: Exception) {
                            Log.e(TAG, "startIfEnabled: startForegroundService failed", e)
                        }
                    } else {
                        Log.d(TAG, "startIfEnabled: aggressive mode off, skip")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "startIfEnabled: failed", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, DeviceEventAiTriggerService::class.java))
                Log.d(TAG, "stop: service stopped")
            } catch (e: Exception) {
                Log.e(TAG, "stop: failed", e)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenReceiver: BroadcastReceiver? = null
    private var appPollJob: Job? = null
    private var debounceJob: Job? = null

    // 事件收集缓冲区（防抖期间累积）
    private val eventBuffer = mutableListOf<DeviceEvent>()
    // 实时记录缓冲区（软件开关/聊天打字/通知）：触发时只拼简化动向，
    // 原文不进注入，细节他自己调 realtime_query 查
    private val recordBuffer = mutableListOf<me.rerere.rikkahub.realtime.RealtimeInjection.Record>()
    private val eventBufferMutex = Mutex()

    // 上次轮询时记录的前台包名，用于检测切换
    private var lastForegroundPackage: String? = null
    private var lastPollTimeMs: Long = 0L

    // 上次 AI 思考时间，用于限流
    private var lastAiTriggerTimeMs: Long = 0L

    private data class DeviceEvent(
        val type: String,        // screen_on, screen_off, app_switch, home
        val packageName: String, // 相关包名
        val appName: String,     // 应用名
        val timestamp: Long
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            // 实时记录（聊天/打字/通知/软件开关）也实时触发激进思考；
            // 通话中直接丢弃不排队，免得挂断后旧动向迟到触发
            me.rerere.rikkahub.realtime.RealtimeInjection.setRecordListener { record ->
                if (me.rerere.rikkahub.voice.ActiveCallContext.isInCall()) {
                    return@setRecordListener
                }
                serviceScope.launch {
                    addRecord(record)
                    scheduleDebounce(getDebounceDelayMs())
                }
            }
            // 注册亮屏/锁屏广播
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val eventType = when (intent?.action) {
                        Intent.ACTION_SCREEN_ON -> "screen_on"
                        Intent.ACTION_SCREEN_OFF -> "screen_off"
                        else -> null
                    } ?: return
                    val now = System.currentTimeMillis()
                    serviceScope.launch {
                        addEvent(DeviceEvent(eventType, "", "", now))
                        scheduleDebounce(getDebounceDelayMs())
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiver = receiver
            Log.d(TAG, "Screen on/off receiver registered")

            // 启动应用切换轮询
            startAppPolling()
        } catch (e: Exception) {
            Log.e(TAG, "onCreate: failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForegroundCompat()
        } catch (e: Exception) {
            Log.e(TAG, "onStartCommand: startForeground failed", e)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        me.rerere.rikkahub.realtime.RealtimeInjection.setRecordListener(null)
        try {
            screenReceiver?.let {
                runCatching { unregisterReceiver(it) }
            }
            screenReceiver = null
        } catch (e: Exception) {
            Log.w(TAG, "onDestroy: error during unregister", e)
        }
        appPollJob?.cancel()
        appPollJob = null
        debounceJob?.cancel()
        debounceJob = null
        runCatching { serviceScope.cancel() }
    }

    /**
     * 每 3 秒轮询 UsageStatsManager，检测应用切换和回桌面
     */
    private fun startAppPolling() {
        appPollJob = serviceScope.launch {
            lastPollTimeMs = System.currentTimeMillis()
            while (true) {
                try {
                    val now = System.currentTimeMillis()
                    val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                    if (usm != null) {
                        val events = usm.queryEvents(lastPollTimeMs - 5000, now)
                        val event = UsageEvents.Event()
                        var detectedForeground: String? = null
                        var detectedAppName: String = ""

                        while (events.hasNextEvent()) {
                            events.getNextEvent(event)
                            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                                detectedForeground = event.packageName
                                detectedAppName = getAppName(event.packageName)
                            }
                        }

                        // 检测到前台应用变化
                        if (detectedForeground != null && detectedForeground != lastForegroundPackage) {
                            val isHome = isLauncherPackage(detectedForeground)
                            val eventType = if (isHome) "home" else "app_switch"

                            // 跳过本应用自身的切换（避免AI思考时切屏导致循环）
                            if (detectedForeground != packageName) {
                                addEvent(DeviceEvent(
                                    type = eventType,
                                    packageName = detectedForeground,
                                    appName = detectedAppName,
                                    timestamp = now
                                ))
                                scheduleDebounce(getDebounceDelayMs())
                            }
                            lastForegroundPackage = detectedForeground
                        }
                    }
                    lastPollTimeMs = now
                } catch (e: Exception) {
                    Log.w(TAG, "App poll error", e)
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun getAppName(pkg: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            pkg
        }
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolveInfo = packageManager.resolveActivity(intent, 0)
            resolveInfo?.activityInfo?.packageName == pkg
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun addEvent(event: DeviceEvent) {
        // 打电话期间动向不推不排队：直接丢弃，不打断通话
        if (me.rerere.rikkahub.voice.ActiveCallContext.isInCall()) return
        eventBufferMutex.withLock {
            val last = eventBuffer.lastOrNull()
            if (last == null || last.type != event.type ||
                last.packageName != event.packageName
            ) {
                eventBuffer.add(event)
                while (eventBuffer.size > 12) eventBuffer.removeAt(0)
            }
        }
        Log.d(TAG, "Event added: ${event.type} ${event.appName}")
    }

    private suspend fun addRecord(
        record: me.rerere.rikkahub.realtime.RealtimeInjection.Record
    ) {
        if (me.rerere.rikkahub.voice.ActiveCallContext.isInCall()) return
        eventBufferMutex.withLock {
            recordBuffer.add(record)
            // 只留最近的变化拼简化流程，旧的靠 realtime_query 查
            while (recordBuffer.size > 30) recordBuffer.removeAt(0)
        }
    }

    /**
     * 防抖：收到事件后等待指定时长，期间新事件会重置计时器
     * 防抖结束后检查限流，满足条件则触发 AI 思考
     */
    private fun scheduleDebounce(delayMs: Long) {
        debounceJob?.cancel()
        debounceJob = serviceScope.launch {
            delay(delayMs)
            triggerAiThinking()
        }
    }

    /**
     * 从设置读取用户配置的防抖秒数，转换成毫秒。
     * 读取失败或值非法（<=0）时兜底用 DEFAULT_DEBOUNCE_DELAY_MS，避免因为一次设置读取异常
     * 导致激进模式完全不触发。
     */
    private suspend fun getDebounceDelayMs(): Long {
        return try {
            val settingsStore = GlobalContext.get().get<SettingsStore>()
            val settings = settingsStore.settingsFlowRaw.first()
            val seconds = settings.proactiveMessageSetting.aggressiveDebounceSeconds
            if (seconds > 0) seconds * 1000L else DEFAULT_DEBOUNCE_DELAY_MS
        } catch (e: Exception) {
            Log.e(TAG, "getDebounceDelayMs failed, fallback to default ${DEFAULT_DEBOUNCE_DELAY_MS}ms", e)
            DEFAULT_DEBOUNCE_DELAY_MS
        }
    }

    private suspend fun triggerAiThinking() {
        try {
            // 防抖期间开始打电话了：这一批动向作废不排队，
            // 通话中只走一分钟没回话查岗，不抢通话生成
            if (me.rerere.rikkahub.voice.ActiveCallContext.isInCall()) {
                eventBufferMutex.withLock {
                    eventBuffer.clear()
                    recordBuffer.clear()
                }
                return
            }
            val settingsStore = GlobalContext.get().get<SettingsStore>()
            val settings = settingsStore.settingsFlowRaw.first()
            val proactiveSetting = settings.proactiveMessageSetting

            // 检查是否仍启用（激进模式可独立工作，不依赖主动消息开关）
            if (!proactiveSetting.aggressiveModeEnabled) {
                Log.d(TAG, "Aggressive mode disabled, skip")
                return
            }

            // 限流检查
            val minIntervalMs = proactiveSetting.aggressiveMinIntervalSeconds * 1000L
            val now = System.currentTimeMillis()
            if (now - lastAiTriggerTimeMs < minIntervalMs) {
                // 限流防连环触发：这一批先攒着，间隔到了合并成一句
                // 简化流程再触发，不逐条刷、也不变成定时查岗
                val remainingMs = minIntervalMs - (now - lastAiTriggerTimeMs)
                Log.d(TAG, "Rate limited, waits ${remainingMs / 1000}s")
                scheduleDebounce(remainingMs.coerceAtLeast(1_000L))
                return
            }

            val (events, records) = eventBufferMutex.withLock {
                val e = eventBuffer.toList()
                val r = recordBuffer.toList()
                eventBuffer.clear()
                recordBuffer.clear()
                e to r
            }

            if (events.isEmpty() && records.isEmpty()) {
                Log.d(TAG, "No events to process")
                return
            }

            lastAiTriggerTimeMs = now
            Log.d(TAG, "Triggering AI thinking: ${events.size} events, ${records.size} records")

            // 简化动向流程：一句话量级，不带聊天原文/通知正文；
            // 实时记录的动向更细（带窗口备注），有它就用它，
            // 设备事件（亮屏/锁屏/回桌面）作补充
            val eventContext = buildEventContext(events, records)
            if (eventContext.isBlank()) return

            // 复用 ProactiveMessageTriggerService 的 AI 思考逻辑
            val triggerIntent = Intent(this@DeviceEventAiTriggerService, ProactiveMessageTriggerService::class.java).apply {
                putExtra(ProactiveMessageTriggerService.EXTRA_FORCE_TRIGGER, true)
                putExtra(ProactiveMessageTriggerService.EXTRA_DEVICE_EVENT_CONTEXT, eventContext)
            }
            startForegroundService(triggerIntent)

        } catch (e: Exception) {
            Log.e(TAG, "triggerAiThinking failed", e)
        }
    }

    /**
     * 激进注入的简化动向：实时记录拼成一句话流程（不带原文），
     * 亮屏/锁屏这类记录里没有的设备事件补在前面。整段精简，
     * 细节由他自己调 realtime_query 查。
     */
    private fun buildEventContext(
        events: List<DeviceEvent>,
        records: List<me.rerere.rikkahub.realtime.RealtimeInjection.Record>,
    ): String {
        val movement = me.rerere.rikkahub.realtime.RealtimeInjection
            .movementSummary(records)
        val devicePhrase = events.lastOrNull { it.type == "screen_off" || it.type == "screen_on" }
            ?.let { if (it.type == "screen_off") "她刚锁屏了。" else "她刚亮屏了。" }
            .orEmpty()
        if (movement.isNotBlank()) return (devicePhrase + movement).take(160)
        val event = events.lastOrNull() ?: return ""
        return when (event.type) {
            "screen_off" -> "她刚锁屏了。"
            "screen_on" -> "她刚亮屏了。"
            "home" -> "她刚回到了系统桌面。"
            "app_switch" ->
                if (event.appName.isNotBlank()) {
                    "她刚打开了${event.appName.take(24)}。"
                } else {
                    ""
                }
            else -> ""
        }
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val launchPendingIntent = PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, DEVICE_EVENT_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle("激进模式运行中")
            .setContentText("手机动向实时触发他思考（打电话期间不推）")
            .setContentIntent(launchPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}