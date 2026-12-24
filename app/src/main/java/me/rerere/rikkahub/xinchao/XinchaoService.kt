package me.rerere.rikkahub.xinchao

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList

class XinchaoService : Service() {
    companion object {
        private const val TAG = "XinchaoService"
        private const val CHANNEL_ID = "xinchao_heartbeat"
        private const val NOTIFICATION_ID = 9527
        val signalListeners = CopyOnWriteArrayList<(XinchaoBridge.BridgeSignal) -> Boolean>()
        private val recentSignals = mutableListOf<XinchaoBridge.BridgeSignal>()
        private const val MAX_RECENT = 10
        fun getRecentSignals(): List<XinchaoBridge.BridgeSignal> { synchronized(recentSignals) { return recentSignals.toList() } }
        fun start(context: Context) {
            try {
                val intent = Intent(context, XinchaoService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
                Log.i(TAG, "Service start requested")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start service, falling back to coroutine mode", e)
                startFallback(context)
            }
        }
        fun stop(context: Context) { context.stopService(Intent(context, XinchaoService::class.java)) }

        // 桥信号统一处理（前台服务与 fallback 共用一份，别复制两遍改漏一处）：
        // 记状态/后端类记录/最近信号，分发给监听者，任一接受才算接受（桥才 ACK）
        // 已分发的 deliveryId：桥注入失败会重试一次，同一条不能重复
        // 记录/重复触发回复；重复到达直接算已接受（照源码 dedupe）
        private val handledDeliveryIds = LinkedHashSet<String>()
        // 旁路记录只做一次：没被接受时桥会重试分发，但不能重复记
        // 后端记录/最近信号（重试的目的是再触发，不是再记一遍）
        private val recordedDeliveryIds = LinkedHashSet<String>()
        // 前台服务桥与 fallback 桥可能同时在跑，同一条信号并发进来时
        // 必须串行处理，否则两边都查不到 dedupe、重复触发两次回复。
        // 监听者只做启动协程/排队，不阻塞，这把锁不会卡住桥
        private val handleLock = Any()

        fun handleSignal(signal: XinchaoBridge.BridgeSignal): Boolean = synchronized(handleLock) {
            if (signal.deliveryId in handledDeliveryIds) return@synchronized true
            val firstTime = recordedDeliveryIds.add(signal.deliveryId)
            while (recordedDeliveryIds.size > 64) recordedDeliveryIds.remove(recordedDeliveryIds.first())
            // 标签/记录都是旁路：任何一处抛异常都不能挡住信号分发到
            // 触发回复的监听者（驱力峰值信号丢了就是他不开口）
            if (firstTime) runCatching {
                XinchaoStatus.signal()
                // 只有他自己的信号（self_signal）自带此刻行：先立刻刷新标签，
                // 再拉一次 context 对齐服务端最新值；小屋留话不改情绪标签
                if (signal.reason == "self_signal") {
                    XinchaoStatus.labelFromSignal(signal.message)
                    XinchaoInjector.refreshLabelAsync()
                }
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.BACKEND,
                    "心潮", signal.reason, signal.message.take(200)
                )
                synchronized(recentSignals) {
                    recentSignals.add(signal)
                    while (recentSignals.size > MAX_RECENT) recentSignals.removeAt(0)
                }
            }.onFailure { Log.w(TAG, "handleSignal side-effect error: ${it.message}") }
            var accepted = false
            for (listener in signalListeners) {
                try { if (listener(signal)) accepted = true }
                catch (e: Exception) { Log.w(TAG, "Signal listener error: ${e.message}") }
            }
            // 只有真被接受才记 dedupe：没被接受时桥重试必须能再次分发，
            // 不能因为记过 id 就假装接受、把信号吞掉
            if (accepted) {
                handledDeliveryIds.add(signal.deliveryId)
                while (handledDeliveryIds.size > 64) handledDeliveryIds.remove(handledDeliveryIds.first())
            }
            Log.i(TAG, "signal ${signal.reason} ${signal.deliveryId.take(8)} accepted=$accepted listeners=${signalListeners.size}")
            accepted
        }

        // Fallback: if service can't start, run heartbeat and bridge in a global coroutine
        private var fallbackJob: Job? = null
        private fun startFallback(context: Context) {
            if (fallbackJob?.isActive == true) return
            fallbackJob = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                Log.i(TAG, "Fallback mode: heartbeat + bridge without foreground service")
                launch {
                    while (isActive) {
                        try { XinchaoUplink.sendHeartbeat() } catch (e: Exception) { Log.w(TAG, "Fallback heartbeat failed: ${e.message}") }
                        delay(XinchaoConfig.HEARTBEAT_INTERVAL_MS)
                    }
                }
                if (XinchaoConfig.bridgeEnabled) {
                    XinchaoBridge { signal -> handleSignal(signal) }.start()
                }
            }
        }
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var bridge: XinchaoBridge? = null
    private var heartbeatJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        try {
            createNotificationChannel()
            startForeground(NOTIFICATION_ID, buildNotification())
            Log.d(TAG, "Foreground started OK")
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}", e)
        }
        startHeartbeat()
        if (XinchaoConfig.bridgeEnabled) startBridge()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { Log.d(TAG, "Service destroyed"); heartbeatJob?.cancel(); bridge?.stop(); serviceScope.cancel(); super.onDestroy() }

    private fun startHeartbeat() {
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                try {
                    XinchaoUplink.sendHeartbeat()
                    Log.d(TAG, "Heartbeat sent")
                } catch (e: Exception) { Log.w(TAG, "Heartbeat failed: ${e.message}") }
                delay(XinchaoConfig.HEARTBEAT_INTERVAL_MS)
            }
        }
    }
    private fun startBridge() {
        bridge = XinchaoBridge { signal ->
            val accepted = handleSignal(signal)
            try { updateNotification() } catch (_: Exception) {}
            accepted
        }
        bridge!!.start()
    }
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Xinchao", NotificationManager.IMPORTANCE_LOW).apply { description = "Xinchao heartbeat"; setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
    // 通知只显示固定文案，信号原文不进通知栏（隐私）
    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID).setContentTitle("橘瓣").setContentText("心潮后台运行中")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true).build()
    }
    private fun updateNotification() { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification()) }
}
