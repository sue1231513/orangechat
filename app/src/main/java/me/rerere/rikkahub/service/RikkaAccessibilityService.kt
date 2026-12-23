/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.os.HandlerThread
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

private const val TAG = "RikkaAccService"
private const val GESTURE_TIMEOUT_MS = 5_000L
private const val LOG_RING_SIZE = 50

data class ActionLogEntry(
    val type: String,
    val paramsSummary: String,
    val success: Boolean,
    val timestampMs: Long,
)

class RikkaAccessibilityService : AccessibilityService() {

    private val gestureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RikkaAcc-Gesture").apply { isDaemon = true }
    }
    private val gestureHandlerThread = HandlerThread("RikkaAcc-Callback").apply { start() }
    private val gestureHandler = Handler(gestureHandlerThread.looper)

    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val _lastActions = MutableStateFlow<List<ActionLogEntry>>(emptyList())
    val lastActions = _lastActions.asStateFlow()

    // Serialise overlapping gesture-dispatch callers. Each caller takes a ticket; the
    // shared current-counter advances when a caller's `finally` runs. Both fields are
    // INSTANCE-scoped (was a companion-static AtomicInteger pair previously) so a
    // service-process restart resets them — without this, an aborted caller leaving its
    // ticket unconsumed would deadlock every subsequent caller in the next bind cycle.
    private val serializeGate = AtomicInteger(0)
    private val gateCurrent = AtomicInteger(0)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _running.value = true
        Log.i(TAG, "AccessibilityService connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        _running.value = false
        _lastActions.value = emptyList()
        Log.i(TAG, "AccessibilityService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        _running.value = false
        gestureHandlerThread.quitSafely()
        gestureExecutor.shutdownNow()
        super.onDestroy()
    }

    // 实时注入：上次前台包名与窗口标题、聊天文字快照（去重用）
    private var lastForegroundPkg: String? = null
    private var lastWindowTitle: String = ""
    private var lastSnapshotAtMs: Long = 0
    private val seenTexts = LinkedHashSet<String>()

    // 输入法轨迹不记：打字先攒着，停顿 1.5 秒后只记最终文本（拼音过程被覆盖掉）
    private val typingHandler = Handler(Looper.getMainLooper())
    private var pendingTyped: Triple<String, String, String>? = null // app, title, text
    private val flushTyped = Runnable {
        pendingTyped?.let { (app, title, text) ->
            // 纯拼音轨迹（全小写字母+空格且没上屏）不记
            if (!text.matches(Regex("[a-zA-Z ]+"))) {
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                    app, title, "她打字：$text"
                )
            }
        }
        pendingTyped = null
    }
    private fun queueTyped(app: String, title: String, text: String) {
        pendingTyped = Triple(app, title, text)
        typingHandler.removeCallbacks(flushTyped)
        typingHandler.postDelayed(flushTyped, 1500)
    }

    private fun isLauncherPkg(pkg: String): Boolean {
        if (pkg == "com.android.systemui") return true
        return try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.queryIntentActivities(home, 0).any { it.activityInfo.packageName == pkg }
        } catch (_: Exception) { false }
    }

    private fun isNoisyPkg(pkg: String, label: String): Boolean {
        val all = (pkg + label).lowercase()
        return listOf("加速器", "vpn", "proxy", "accelerat", "网络加速").any { all.contains(it) }
    }

    // 原有无障碍入口：工作流前台触发 + 实时注入记录，两条都保留
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                me.rerere.rikkahub.workflow.trigger.AppForegroundDispatcher.onForegroundChange(pkg)
            }
        }
        recordRealtime(event)
    }

    /**
     * 实时信息注入记录（被动线）：
     * - 软件开关：前台变化记一条；回桌面只记「系统桌面」，不列图标。
     * - 聊天内容：只取当前软件当前窗口（带窗口标题即备注名）；打字只留停顿后的最终文本；
     *   快照只读活动窗口且包名须与当前软件一致，不读其他窗口/悬浮层。
     *   微信（com.tencent.mm）特别处理：切进来立刻快照、之后更勤快照。
     * - 切回橘瓣：不留存橘瓣内容，清掉待落盘的打字与快照去重状态，
     *   并让注入侧丢弃切回前的聊天快照留存（记录文件保留供 realtime_query 查）。
     * - 加速器/VPN 类不记。密码框不记。
     */
    private fun recordRealtime(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) {
            // 切回橘瓣：橘瓣自己的内容一概不记；上个软件攒着没落盘的打字直接丢弃，
            // 不许在她已经回来之后才 flush 成一条「聊天记录」
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                lastForegroundPkg != null && lastForegroundPkg != packageName
            ) {
                typingHandler.removeCallbacks(flushTyped)
                pendingTyped = null
                seenTexts.clear()
                lastWindowTitle = ""
                lastForegroundPkg = packageName
                me.rerere.rikkahub.realtime.RealtimeInjection.onReturnToOrangeChat()
            }
            return
        }
        val appLabel = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { pkg }
        if (isNoisyPkg(pkg, appLabel)) return
        val isWeChat = pkg == "com.tencent.mm"
        if (isLauncherPkg(pkg)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != lastForegroundPkg) {
                typingHandler.removeCallbacks(flushTyped); flushTyped.run()
                lastForegroundPkg = pkg
                lastWindowTitle = ""
                seenTexts.clear()
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.APP_SWITCH,
                    "系统桌面", "", "回到了系统桌面"
                )
            }
            return // 桌面图标文字一概不记
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val title = event.text?.joinToString(" ")?.trim().orEmpty()
                if (pkg != lastForegroundPkg) {
                    typingHandler.removeCallbacks(flushTyped); flushTyped.run()
                    val from = lastForegroundPkg
                    lastForegroundPkg = pkg
                    // 换了软件，备注名只认新窗口的标题，不把上个软件的标题带过来
                    lastWindowTitle = title
                    seenTexts.clear()
                    me.rerere.rikkahub.realtime.RealtimeInjection.record(
                        me.rerere.rikkahub.realtime.RealtimeInjection.Category.APP_SWITCH,
                        appLabel, lastWindowTitle,
                        if (from == null || from == packageName) "打开了$appLabel" else "切换到了$appLabel"
                    )
                } else if (title.isNotBlank() && title != lastWindowTitle) {
                    // 同一软件换了聊天窗口（备注名变了）：旧窗口待落盘的打字先落盘，
                    // 快照去重按新窗口重来，记录只带当前窗口的备注名
                    typingHandler.removeCallbacks(flushTyped); flushTyped.run()
                    lastWindowTitle = title
                    seenTexts.clear()
                }
                if (isWeChat) snapshotTexts(appLabel, pkg, force = true)
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // 只记当前前台软件的打字，后台软件的事件不算当前窗口内容
                if (pkg != lastForegroundPkg || event.isPassword) return
                val typed = event.text?.joinToString("")?.trim().orEmpty()
                if (typed.length >= 2) queueTyped(appLabel, lastWindowTitle, typed)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != lastForegroundPkg) return // 只取当前软件当前窗口
                // event.text 里也可能带新消息文字（微信常用）
                event.text?.forEach { cs ->
                    val t = cs?.toString()?.trim().orEmpty()
                    if (t.length in 2..200 && seenTexts.add(t)) {
                        me.rerere.rikkahub.realtime.RealtimeInjection.record(
                            me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                            appLabel, lastWindowTitle, t
                        )
                    }
                }
                snapshotTexts(appLabel, pkg, force = false, throttleMs = if (isWeChat) 800 else 2000)
            }
        }
    }

    private fun snapshotTexts(appLabel: String, pkg: String, force: Boolean, throttleMs: Long = 2000) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSnapshotAtMs < throttleMs) return
        // 只读当前软件的活动窗口：不再扫所有窗口，免得把橘瓣/悬浮层/别的软件的文字
        // 当成当前聊天窗口内容记下来
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return
        lastSnapshotAtMs = now
        val texts = mutableListOf<String>()
        collectTexts(root, texts, depth = 0)
        for (t in texts) {
            if (t.length in 2..200 && seenTexts.add(t)) {
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                    appLabel, lastWindowTitle, t
                )
            }
        }
        while (seenTexts.size > 500) seenTexts.remove(seenTexts.first())
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 20 || out.size > 200) return
        if (!node.isPassword) {
            node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                node.hintText?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectTexts(it, out, depth + 1) }
        }
    }

    override fun onInterrupt() {
        // Required override; no-op.
    }

    fun appendLog(entry: ActionLogEntry) {
        val current = _lastActions.value
        val next = (current + entry).takeLast(LOG_RING_SIZE)
        _lastActions.value = next
    }

    /**
     * Dispatches a gesture and suspends until it completes / cancels / times out (5s).
     * Serializes through a single-thread executor so concurrent calls queue behind each other
     * (the OS rejects overlapping dispatchGesture calls).
     */
    suspend fun dispatchGestureAsync(gesture: GestureDescription): Boolean {
        val gate = serializeGate.incrementAndGet()
        try {
            // Wait for our turn in the queue (serializes overlapping callers). The
            // ensureActive() inside the spin lets `stopGeneration` actually break us out
            // of a wait — without it, a caller stuck waiting for a never-arriving prior
            // gate would ignore cancellation and burn power until the service died.
            while (gateCurrent.get() != gate - 1) {
                currentCoroutineContext().ensureActive()
                kotlinx.coroutines.delay(10)
            }
            val ok = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(d: GestureDescription) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val dispatched = dispatchGesture(gesture, callback, gestureHandler)
                    if (!dispatched && cont.isActive) cont.resume(false)
                }
            } ?: false
            return ok
        } finally {
            gateCurrent.set(gate)
        }
    }

    fun buildTapPath(x: Float, y: Float): Path = Path().apply { moveTo(x, y) }

    fun buildSwipePath(sx: Float, sy: Float, ex: Float, ey: Float): Path = Path().apply {
        moveTo(sx, sy)
        lineTo(ex, ey)
    }

    /**
     * Walk the active window's node tree depth-first. `filter` decides whether to emit a node;
     * traversal stops once `cap` nodes have been emitted. Returns (emitted, totalSeen, truncated).
     */
    fun traverseTree(
        root: AccessibilityNodeInfo,
        filter: (AccessibilityNodeInfo, depth: Int) -> Boolean,
        cap: Int,
        emit: (AccessibilityNodeInfo, depth: Int, traversalIndex: Int) -> Unit,
    ): Triple<Int, Int, Boolean> {
        var emitted = 0
        var seen = 0
        var truncated = false
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (truncated) return
            seen++
            if (filter(n, depth)) {
                emit(n, depth, seen)
                emitted++
                if (emitted >= cap) {
                    truncated = true
                    return
                }
            }
            for (i in 0 until n.childCount) {
                if (truncated) return
                val child = n.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return Triple(emitted, seen, truncated)
    }

    /**
     * Walks up the parent chain looking for a clickable node. Returns the original if it's
     * already clickable, or the nearest clickable ancestor, or null if none exists.
     */
    fun resolveClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (cur.isClickable) return cur
            cur = cur.parent
        }
        return null
    }

    /**
     * Captures a screenshot of the given display. Suspends until callback fires; returns
     * ScreenshotOutcome.Success(softwareBitmap) or Failure(reason). The success bitmap is a
     * software bitmap (ARGB_8888) — caller MUST call bitmap.recycle() when done to free
     * native memory. Returns Failure("api_too_low") on Android < 11 (API 30).
     */
    suspend fun captureScreenshot(displayId: Int): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Failure("api_too_low")
        }
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(
                displayId,
                gestureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            val bmp = try {
                                Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                    ?.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                result.hardwareBuffer.close()
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    if (bmp != null) ScreenshotOutcome.Success(bmp)
                                    else ScreenshotOutcome.Failure("bitmap_decode_failed")
                                )
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resume(ScreenshotOutcome.Failure("exception:${t.message}"))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "rate_limited"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "no_access"
                            ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal_error"
                            else -> "error_code_$errorCode"
                        }
                        if (cont.isActive) cont.resume(ScreenshotOutcome.Failure(reason))
                    }
                }
            )
        }
    }

    sealed class ScreenshotOutcome {
        data class Success(val bitmap: Bitmap) : ScreenshotOutcome()
        data class Failure(val reason: String) : ScreenshotOutcome()
    }

    companion object {
        @Volatile
        var instance: RikkaAccessibilityService? = null
            private set
    }
}
