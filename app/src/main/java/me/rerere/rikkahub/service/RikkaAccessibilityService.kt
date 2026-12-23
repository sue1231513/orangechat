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
import android.graphics.Rect
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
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
private const val WECHAT_PKG = "com.tencent.mm"
// 微信截图识字节流：至少间隔 5 秒截一次（系统对无障碍截图本身也有频率限制）
private const val OCR_MIN_INTERVAL_MS = 5_000L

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
        // 实时注入侧收尾：待落盘的打字、排队中的截图都不再执行，识字器关掉
        typingHandler.removeCallbacks(flushTyped)
        pendingTyped = null
        cancelPendingOcr()
        synchronized(ocrLock) {
            try { textRecognizer?.close() } catch (_: Throwable) {}
            textRecognizer = null
        }
        ocrExecutor.shutdownNow()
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
            // 纯拼音轨迹（全小写字母+空格且没上屏）不记；带大写的英文最终文本照记
            if (!text.matches(Regex("[a-z ]+"))) {
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                    app, title, "她打字：$text"
                )
            }
        }
        pendingTyped = null
    }
    private fun queueTyped(app: String, title: String, text: String) {
        // 换了软件/窗口还攒着上一处的打字：先把上一处落盘，别被新文本覆盖丢掉
        val pending = pendingTyped
        if (pending != null && (pending.first != app || pending.second != title)) {
            typingHandler.removeCallbacks(flushTyped)
            flushTyped.run()
        }
        pendingTyped = Triple(app, title, text)
        typingHandler.removeCallbacks(flushTyped)
        typingHandler.postDelayed(flushTyped, 1500)
    }

    private fun appLabelOf(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    // 输入法包名集合（缓存 30 秒）：键盘窗口的事件不算切软件，
    // 但有些输入法以自己的包名发打字事件，要认出来归到当前前台应用
    private var cachedImePkgs: Set<String> = emptySet()
    private var cachedImeAtMs: Long = 0
    private fun isInputMethodPkg(pkg: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedImeAtMs > 30_000) {
            cachedImeAtMs = now
            cachedImePkgs = try {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.enabledInputMethodList?.map { it.packageName }?.toSet().orEmpty()
            } catch (_: Exception) { emptySet() }
        }
        return pkg in cachedImePkgs
    }

    // 当前输入焦点是不是密码框（输入法包名来的打字事件靠这个挡密码）
    private fun focusedIsPassword(): Boolean = try {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true
    } catch (_: Exception) { false }

    // 窗口标题（备注名）还没拿到时，从活动窗口补一次；标题就是应用名时不算备注
    private fun fillWindowTitleIfBlank(pkg: String, appLabel: String) {
        if (lastWindowTitle.isNotBlank()) return
        try {
            val root = rootInActiveWindow ?: return
            if (root.packageName?.toString() != pkg) return
            val title = root.window?.title?.toString()?.trim().orEmpty()
            if (title.isNotBlank() && title != appLabel) lastWindowTitle = title
        } catch (_: Exception) {}
    }

    // 前台跟踪漏了时认领前台：旧窗口的去重/标题/排队截图一律不带过来
    private fun adoptForeground(pkg: String) {
        typingHandler.removeCallbacks(flushTyped)
        flushTyped.run()
        lastForegroundPkg = pkg
        lastWindowTitle = ""
        seenTexts.clear()
        cancelPendingOcr()
    }

    // ---- 微信截图识字 ----
    // 微信聊天文字无障碍节点不一定读得到，补一条：只在微信窗口时截图，
    // ML Kit 中文识字（离线、模型随包），认出的行按聊天类记录、带窗口标题备注。
    // 节流至少 5 秒、与无障碍快照共用去重集合、任何失败都静默。
    private val ocrHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RikkaAcc-Ocr").apply { isDaemon = true }
    }
    private val ocrLock = Any()
    private var textRecognizer: TextRecognizer? = null
    private var lastOcrAtMs: Long = 0
    @Volatile private var ocrInFlight = false
    private var pendingOcr: Runnable? = null
    private var pendingOcrAppLabel: String = ""

    private fun cancelPendingOcr() {
        pendingOcr?.let { ocrHandler.removeCallbacks(it) }
        pendingOcr = null
    }

    /** 微信窗口有动静时调用：到节流时间就截，没到就排队等（静态页面也别错过）。 */
    private fun maybeOcrWeChat(appLabel: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return // takeScreenshot 需 API 30+
        if (lastForegroundPkg != WECHAT_PKG || ocrInFlight) return
        val waitMs = OCR_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastOcrAtMs)
        if (waitMs > 0) {
            pendingOcrAppLabel = appLabel
            if (pendingOcr == null) {
                val runnable = Runnable {
                    pendingOcr = null
                    maybeOcrWeChat(pendingOcrAppLabel)
                }
                pendingOcr = runnable
                ocrHandler.postDelayed(runnable, waitMs)
            }
            return
        }
        startOcrWeChat(appLabel)
    }

    private fun startOcrWeChat(appLabel: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (lastForegroundPkg != WECHAT_PKG || ocrInFlight) return
        fillWindowTitleIfBlank(WECHAT_PKG, appLabel)
        // 截图那一刻的窗口标题先定格，识字是异步的，回来时窗口可能已经换了
        val title = lastWindowTitle
        val cropBottomRatio = imeCropBottomRatio()
        ocrInFlight = true
        lastOcrAtMs = System.currentTimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ocrExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var bitmap: Bitmap? = null
                        try {
                            // HardwareBuffer 不能直接喂识字，先转成普通 Bitmap 再关 buffer
                            bitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (_: Throwable) {
                            bitmap = null
                        } finally {
                            try { result.hardwareBuffer.close() } catch (_: Throwable) {}
                        }
                        val bmp = bitmap
                        if (bmp == null) {
                            ocrInFlight = false
                            return
                        }
                        recognizeWeChatBitmap(appLabel, title, cropAboveKeyboard(bmp, cropBottomRatio))
                    }

                    override fun onFailure(errorCode: Int) {
                        // 截图太频繁被系统限流等情况：静默，等下个节流周期
                        ocrInFlight = false
                    }
                }
            )
        } catch (_: Throwable) {
            ocrInFlight = false
        }
    }

    // 键盘开着时，键盘+输入栏那截不识字（按键和候选词全是噪声），只留上面聊天区。
    // 返回裁剪下边界占屏高比例；键盘没开返回 null（整屏识字）。
    private fun imeCropBottomRatio(): Float? = try {
        val displayHeight = resources.displayMetrics.heightPixels
        if (displayHeight <= 0) null else {
            val bounds = Rect()
            val imeWindow = windows?.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            }
            imeWindow?.getBoundsInScreen(bounds)
            val ratio = if (imeWindow != null && bounds.top > 0) {
                bounds.top.toFloat() / displayHeight
            } else null
            // 输入栏在键盘正上方，再往上让出一截；比例离谱就当没键盘
            ratio?.minus(0.07f)?.takeIf { it in 0.3f..0.95f }
        }
    } catch (_: Exception) { null }

    private fun cropAboveKeyboard(bitmap: Bitmap, cropBottomRatio: Float?): Bitmap {
        if (cropBottomRatio == null) return bitmap
        return try {
            val cropHeight = (bitmap.height * cropBottomRatio).toInt()
                .coerceIn(1, bitmap.height)
            if (cropHeight >= bitmap.height) return bitmap
            val cropped = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, cropHeight)
            if (cropped !== bitmap) bitmap.recycle()
            cropped
        } catch (_: Throwable) {
            bitmap
        }
    }

    private fun recognizeWeChatBitmap(appLabel: String, title: String, bitmap: Bitmap) {
        try {
            val recognizer = synchronized(ocrLock) {
                textRecognizer ?: TextRecognition
                    .getClient(ChineseTextRecognizerOptions.Builder().build())
                    .also { textRecognizer = it }
            }
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { visionText ->
                    recordOcrLines(
                        appLabel, title,
                        visionText.textBlocks.flatMap { it.lines }.map { it.text }
                    )
                }
                .addOnFailureListener {
                    // 识字失败静默，不打扰任何人
                }
                .addOnCompleteListener {
                    // 成功失败都回收 Bitmap 并释放节流闸门
                    if (!bitmap.isRecycled) bitmap.recycle()
                    ocrInFlight = false
                }
        } catch (_: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            ocrInFlight = false
        }
    }

    // 识字结果落盘：只记还停留在同一个微信窗口时的行，带窗口标题备注；
    // 与无障碍快照共用 seenTexts 去重，同一句话两条路都读到也只记一次
    private fun recordOcrLines(appLabel: String, title: String, lines: List<String>) {
        if (lastForegroundPkg != WECHAT_PKG || lastWindowTitle != title) return
        var recorded = 0
        for (raw in lines) {
            if (recorded >= 40) break // 单次截图最多记 40 行，防刷屏
            val text = raw.trim().replace(Regex("\\s+"), " ")
            if (text.length !in 2..200) continue
            if (text == title || text == appLabel) continue
            if (isOcrNoise(text)) continue
            if (seenTexts.add(text)) {
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                    appLabel, title, text
                )
                recorded++
            }
        }
        while (seenTexts.size > 500) seenTexts.remove(seenTexts.first())
    }

    private fun isOcrNoise(text: String): Boolean {
        // 微信固定界面文案，不是聊天内容
        if (text in setOf("微信", "通讯录", "发现", "发送", "按住说话", "按住 说话")) return true
        // 纯时间/日期/数字（状态栏时钟、消息时间戳、电量）
        if (text.matches(Regex("[0-9:：./\\- ]+"))) return true
        // 键盘按键行（没裁掉时兜底）
        val compact = text.lowercase().replace(" ", "")
        if (compact.length >= 4 &&
            listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").any { it.contains(compact) }
        ) return true
        return false
    }

    // 桌面包名缓存：内容变化事件很频繁，不能每次都查 PackageManager
    private var cachedLauncherPkgs: Set<String> = emptySet()
    private var cachedLauncherAtMs: Long = 0
    private fun isLauncherPkg(pkg: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedLauncherAtMs > 60_000) {
            cachedLauncherAtMs = now
            cachedLauncherPkgs = try {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                packageManager.queryIntentActivities(home, 0)
                    .map { it.activityInfo.packageName }.toSet()
            } catch (_: Exception) { emptySet() }
        }
        return pkg in cachedLauncherPkgs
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
     * - 聊天内容：只取当前软件当前窗口（带窗口标题即备注名）；打字只留停顿后的最终文本，
     *   输入法以自己包名发的打字事件也归到当前前台应用，不被包名过滤掉；
     *   快照只读活动窗口且包名须与当前软件一致，不读其他窗口/悬浮层。
     *   微信（com.tencent.mm）特别处理：切进来立刻快照、之后更勤快照，
     *   并节流截图识字补无障碍读不到的聊天文字（见 maybeOcrWeChat）。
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
                cancelPendingOcr()
                me.rerere.rikkahub.realtime.RealtimeInjection.onReturnToOrangeChat()
            }
            return
        }
        // 键盘窗口的开关/内容变化不算切软件，也不记录；只有打字事件要处理（见下面归属判定）。
        // 不挡这一层的话，键盘一弹出来前台就被记成输入法，微信打字全会被包名过滤掉。
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && isInputMethodPkg(pkg)) return
        // 通知栏/锁屏等系统界面不算切软件：以前误记成「回到了系统桌面」还会清掉窗口状态
        if (pkg == "com.android.systemui") return
        val appLabel = appLabelOf(pkg)
        if (isNoisyPkg(pkg, appLabel)) return
        val isWeChat = pkg == WECHAT_PKG
        if (isLauncherPkg(pkg)) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != lastForegroundPkg) {
                typingHandler.removeCallbacks(flushTyped); flushTyped.run()
                lastForegroundPkg = pkg
                lastWindowTitle = ""
                seenTexts.clear()
                cancelPendingOcr()
                me.rerere.rikkahub.realtime.RealtimeInjection.record(
                    me.rerere.rikkahub.realtime.RealtimeInjection.Category.APP_SWITCH,
                    "系统桌面", "", "回到了系统桌面"
                )
            }
            return // 桌面图标文字一概不记
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val rawTitle = event.text?.joinToString(" ")?.trim().orEmpty()
                val title = if (rawTitle == appLabel) "" else rawTitle
                if (pkg != lastForegroundPkg) {
                    typingHandler.removeCallbacks(flushTyped); flushTyped.run()
                    val from = lastForegroundPkg
                    lastForegroundPkg = pkg
                    // 换了软件，备注名只认新窗口的标题，不把上个软件的标题带过来
                    lastWindowTitle = title
                    seenTexts.clear()
                    cancelPendingOcr()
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
                    cancelPendingOcr()
                    // 只直播不落盘：通话中换页面/换聊天窗口 Eli 当下知道，
                    // 普通聊天注入不带这种细碎动向
                    me.rerere.rikkahub.realtime.RealtimeInjection.emitLive(
                        me.rerere.rikkahub.realtime.RealtimeInjection.Category.APP_SWITCH,
                        appLabel, title,
                        "在${appLabel}打开了「$title」窗口"
                    )
                }
                if (isWeChat) {
                    snapshotTexts(appLabel, pkg, force = true)
                    maybeOcrWeChat(appLabel)
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // 密码框不记：事件本身或源节点标了密码就挡住
                if (event.isPassword || event.source?.isPassword == true) return
                // 最终文本记全：事件文字为空时退到源节点文字；单个字也记
                val typed = event.text?.joinToString("")?.trim().orEmpty()
                    .ifBlank { event.source?.text?.toString()?.trim().orEmpty() }
                if (typed.isEmpty()) return
                // 归属判定，确认微信等前台应用的打字不被过滤：
                // 1) 前台应用自己发的，正常记；
                // 2) 输入法以自己包名发的，记到当前前台应用头上（带它的窗口标题备注），
                //    焦点在密码框时不记（这类事件的源节点不在目标应用里）；
                // 3) 前台跟踪漏了（服务刚连上她已在微信里），以活动窗口包名为准认领前台；
                // 其余后台软件的事件不算当前窗口内容，不记。
                val targetPkg: String
                val targetLabel: String
                when {
                    pkg == lastForegroundPkg -> {
                        targetPkg = pkg
                        targetLabel = appLabel
                    }
                    isInputMethodPkg(pkg) -> {
                        val fg = lastForegroundPkg ?: return
                        if (fg == packageName || isLauncherPkg(fg)) return
                        if (focusedIsPassword()) return
                        targetPkg = fg
                        targetLabel = appLabelOf(fg)
                        if (isNoisyPkg(fg, targetLabel)) return
                    }
                    rootInActiveWindow?.packageName?.toString() == pkg -> {
                        adoptForeground(pkg)
                        targetPkg = pkg
                        targetLabel = appLabel
                    }
                    else -> return
                }
                fillWindowTitleIfBlank(targetPkg, targetLabel)
                // 1.5 秒防抖在 queueTyped 里：停顿后只记最终文本，带窗口标题备注
                queueTyped(targetLabel, lastWindowTitle, typed)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != lastForegroundPkg) {
                    // 前台跟踪漏了时以活动窗口为准认领（比如服务刚连上她已在微信里），
                    // 否则微信内容变化和截图识字永远触发不了；后台软件仍不记
                    if (rootInActiveWindow?.packageName?.toString() == pkg) {
                        adoptForeground(pkg)
                    } else return
                }
                // event.text 里也可能带新消息文字（微信常用）；密码事件的文字不记
                if (!event.isPassword) event.text?.forEach { cs ->
                    val t = cs?.toString()?.trim().orEmpty()
                    if (t.length in 2..200 && seenTexts.add(t)) {
                        me.rerere.rikkahub.realtime.RealtimeInjection.record(
                            me.rerere.rikkahub.realtime.RealtimeInjection.Category.CHAT,
                            appLabel, lastWindowTitle, t
                        )
                    }
                }
                snapshotTexts(appLabel, pkg, force = false, throttleMs = if (isWeChat) 800 else 2000)
                // 微信窗口内容有变化就尝试截图识字（内部节流至少 5 秒）
                if (isWeChat) maybeOcrWeChat(appLabel)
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
        // 密码节点整棵不读（含子节点）；不可见节点（离屏/隐藏的旧内容）不读
        if (node.isPassword || !node.isVisibleToUser) return
        // 输入框里的草稿不进快照（打字走防抖那条记最终文本，草稿删改过程不该留存）；
        // hintText 是占位提示不是内容，也不记
        if (!node.isEditable) {
            node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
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
