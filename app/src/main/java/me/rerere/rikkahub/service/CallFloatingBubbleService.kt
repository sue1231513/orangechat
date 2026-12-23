package me.rerere.rikkahub.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 通话悬浮球：通话接通后挂在屏幕上，显示「通话中 mm:ss」实时走秒。
 *
 * - 可拖动，松手贴边；位置记下来，下次通话还在原处。
 * - 点一下回通话界面（RouteActivity 的 openVoiceCallConversationId，和通话通知同一个入口）。
 * - 在通话界面时自动藏起来（VoiceCallService.callPageVisible），切去别的 app/页面就露出来。
 * - 挂断由 VoiceCallService.dismiss 调 stopService 消失；通话没了（activeConversationId 变空）也自停兜底。
 * - 需要悬浮窗权限（SYSTEM_ALERT_WINDOW，清单里已有）；没授权就不显示，不打扰通话本身。
 */
class CallFloatingBubbleService : Service() {

    companion object {
        private const val TAG = "CallFloatingBubble"
        const val EXTRA_CONVERSATION_ID = "conversation_id"
        const val EXTRA_STARTED_AT_MS = "started_at_ms"
        private const val FOREGROUND_NOTIF_ID = 20004
        private const val CLICK_THRESHOLD_DP = 10
        private const val PREFS = "call_bubble_pos"

        fun show(context: Context, conversationId: String, startedAtMs: Long) {
            val intent = Intent(context, CallFloatingBubbleService::class.java).apply {
                putExtra(EXTRA_CONVERSATION_ID, conversationId)
                putExtra(EXTRA_STARTED_AT_MS, startedAtMs)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "悬浮球启动失败（可能后台限制）", it) }
        }

        fun dismiss(context: Context) {
            runCatching {
                context.stopService(Intent(context, CallFloatingBubbleService::class.java))
            }
        }
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var conversationId: String? = null
    private var startedAtMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var snapAnimator: android.animation.ValueAnimator? = null
    private var layoutUpdateScheduled = false
    private val layoutFrameCallback = Choreographer.FrameCallback {
        layoutUpdateScheduled = false
        val view = bubbleView ?: return@FrameCallback
        val params = layoutParams ?: return@FrameCallback
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateDurationText()
            // 应用内有顶部通话条，悬浮球只在切出应用时露，别两个叠在一起
            updateBubbleVisibility(VoiceCallService.callPageVisible.value)
            handler.postDelayed(this, 500)
        }
    }

    private fun updateBubbleVisibility(pageVisible: Boolean) {
        val view = bubbleView ?: return
        view.visibility = if (pageVisible || isAppInForeground()) {
            View.GONE
        } else {
            View.VISIBLE
        }
    }

    private fun isAppInForeground(): Boolean {
        return try {
            val manager = getSystemService(Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            manager.runningAppProcesses?.any {
                it.pid == android.os.Process.myPid() &&
                    it.importance ==
                    android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            } == true
        } catch (_: Exception) {
            false
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // 通话页可见时藏球；通话结束（active 变空）自停兜底，防挂断路径漏 dismiss
        scope.launch {
            combine(
                VoiceCallService.activeConversationId,
                VoiceCallService.callPageVisible,
            ) { active, pageVisible -> active to pageVisible }
                .collect { (active, pageVisible) ->
                    if (active == null) {
                        stopSelf()
                    } else {
                        updateBubbleVisibility(pageVisible)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "没有悬浮窗权限，通话悬浮球不显示")
            stopSelf()
            return START_NOT_STICKY
        }

        conversationId = intent?.getStringExtra(EXTRA_CONVERSATION_ID)
        startedAtMs = intent?.getLongExtra(EXTRA_STARTED_AT_MS, 0L) ?: 0L
        if (conversationId == null || startedAtMs <= 0L) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (bubbleView == null) showBubble()
        updateBubbleVisibility(VoiceCallService.callPageVisible.value)
        updateDurationText()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        snapAnimator?.cancel()
        snapAnimator = null
        Choreographer.getInstance().removeFrameCallback(layoutFrameCallback)
        layoutUpdateScheduled = false
        handler.removeCallbacks(tickRunnable)
        bubbleView?.let { runCatching { windowManager.removeView(it) } }
        bubbleView = null
        layoutParams = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopSelf()
    }

    private fun startForegroundCompat() {
        val notification = NotificationCompat.Builder(this, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
            .setContentTitle("通话中")
            .setSmallIcon(R.drawable.small_icon)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                FOREGROUND_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(FOREGROUND_NOTIF_ID, notification)
        }
    }

    private fun showBubble() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val textView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(Color.argb(235, 38, 42, 52))
                setStroke(dp(1), Color.argb(90, 255, 255, 255))
            }
            elevation = dp(8).toFloat()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 旋转/换屏后旧位置可能在屏外，先夹回可见范围
            x = prefs.getInt("x", screenWidth() - dp(150))
                .coerceIn(dp(12), (screenWidth() - dp(152)).coerceAtLeast(dp(12)))
            y = prefs.getInt("y", screenHeight() / 3)
                .coerceIn(dp(12), (screenHeight() - dp(72)).coerceAtLeast(dp(12)))
        }

        setupTouchListener(textView, params)

        try {
            windowManager.addView(textView, params)
        } catch (e: Exception) {
            Log.e(TAG, "悬浮球 addView 失败", e)
            stopSelf()
            return
        }
        bubbleView = textView
        layoutParams = params
        // 还在通话页时先藏着，切出去再露
        if (VoiceCallService.callPageVisible.value) textView.visibility = View.GONE
    }

    private fun updateDurationText() {
        val view = bubbleView ?: return
        val seconds = ((System.currentTimeMillis() - startedAtMs) / 1000).coerceAtLeast(0)
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val duration = if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        view.text = "● 通话中 $duration"
    }

    /**
     * 拖动 + 点击：位移小视为点击回通话界面。
     *
     * 丝滑做法：拖动坐标全程用 Float 累积（不逐事件截断成 Int 丢精度），
     * updateViewLayout 合并到 Choreographer 下一帧（跟屏幕刷新同步，一帧最多更新一次，
     * 不被高频触摸事件反复打断）；越界带阻尼回弹感；松手带手指速度惯性滑向近边，
     * x/y 一起用缓出曲线贴边，而不是线性硬滑。
     */
    private fun setupTouchListener(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0f
        var initialY = 0f
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        var velocityTracker: VelocityTracker? = null

        fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 正在贴边动画时按住，立刻停在当前位置接管，不跳
                    snapAnimator?.cancel()
                    snapAnimator = null
                    initialX = params.x.toFloat()
                    initialY = params.y.toFloat()
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    recycleTracker()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    view.animate().scaleX(1.04f).scaleY(1.04f).setDuration(120).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (abs(dx) > dp(CLICK_THRESHOLD_DP) || abs(dy) > dp(CLICK_THRESHOLD_DP)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val width = view.width.takeIf { it > 0 } ?: dp(140)
                        val height = view.height.takeIf { it > 0 } ?: dp(48)
                        params.x = resistOverscroll(
                            initialX + dx, 0f, (screenWidth() - width).toFloat()
                        ).roundToInt()
                        params.y = resistOverscroll(
                            initialY + dy, 0f, (screenHeight() - height).toFloat()
                        ).roundToInt()
                        scheduleLayoutUpdate()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                    val tracker = velocityTracker
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val velocityX =
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) 0f
                        else tracker?.xVelocity ?: 0f
                    val velocityY =
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) 0f
                        else tracker?.yVelocity ?: 0f
                    recycleTracker()
                    if (!isDragging && event.actionMasked == MotionEvent.ACTION_UP) {
                        openCallPage()
                    } else {
                        snapToEdge(view, params, velocityX, velocityY)
                    }
                    isDragging = false
                    true
                }
                else -> false
            }
        }
    }

    /** 越界只跟走一部分，松手贴边时自然弹回，手感不硬。 */
    private fun resistOverscroll(value: Float, min: Float, max: Float): Float {
        val upper = max.coerceAtLeast(min)
        return when {
            value < min -> min + (value - min) * 0.35f
            value > upper -> upper + (value - upper) * 0.35f
            else -> value
        }
    }

    /** 一帧最多真正更新一次窗口位置，拖动跟刷新率走，不抖。 */
    private fun scheduleLayoutUpdate() {
        if (layoutUpdateScheduled) return
        layoutUpdateScheduled = true
        Choreographer.getInstance().postFrameCallback(layoutFrameCallback)
    }

    private fun snapToEdge(
        view: View,
        params: WindowManager.LayoutParams,
        velocityX: Float = 0f,
        velocityY: Float = 0f,
    ) {
        snapAnimator?.cancel()
        val width = view.width.takeIf { it > 0 } ?: dp(140)
        val height = view.height.takeIf { it > 0 } ?: dp(48)
        // 带上甩动惯性判断贴哪边：往哪边甩就贴哪边，不只看松手位置
        val projectedCenterX = params.x + width / 2f + velocityX * 0.12f
        val targetX = if (projectedCenterX < screenWidth() / 2f) {
            dp(12)
        } else {
            screenWidth() - width - dp(12)
        }
        val targetY = (params.y + velocityY * 0.08f).roundToInt()
            .coerceIn(dp(12), (screenHeight() - height - dp(12)).coerceAtLeast(dp(12)))
        val startX = params.x
        val startY = params.y
        val distance = hypot((targetX - startX).toFloat(), (targetY - startY).toFloat())
        if (distance < 1f) {
            params.x = targetX
            params.y = targetY
            scheduleLayoutUpdate()
            savePosition(params)
            return
        }
        var finishedNaturally = false
        snapAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            // 距离越远滑得越久一点，封顶不拖沓；缓出曲线先快后慢贴边
            duration = (180 + distance * 0.35f).roundToInt().coerceIn(180, 380).toLong()
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                val fraction = it.animatedValue as Float
                params.x = (startX + (targetX - startX) * fraction).roundToInt()
                params.y = (startY + (targetY - startY) * fraction).roundToInt()
                scheduleLayoutUpdate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 被新一次按住打断时不存旧目标位置
                    if (finishedNaturally) savePosition(params)
                    if (snapAnimator === (animation as? android.animation.ValueAnimator)) {
                        snapAnimator = null
                    }
                }

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    finishedNaturally = false
                }
            })
        }
        // AnimatorListenerAdapter 的 onAnimationEnd 在 cancel 后也会回调，
        // 用标记区分自然结束：先置 true，cancel 时改回 false。
        finishedNaturally = true
        snapAnimator?.start()
    }

    private fun savePosition(params: WindowManager.LayoutParams) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("x", params.x)
            .putInt("y", params.y)
            .apply()
    }

    private fun openCallPage() {
        val convId = conversationId ?: return
        runCatching {
            val intent = Intent(this, RouteActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra("openVoiceCallConversationId", convId)
            }
            startActivity(intent)
        }.onFailure { Log.e(TAG, "点悬浮球回通话界面失败", it) }
        // 不停服务：回通话页后 callPageVisible 会把球藏起来，再切出去还能露
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            Resources.getSystem().displayMetrics
        ).toInt()

    private fun screenWidth(): Int = Resources.getSystem().displayMetrics.widthPixels
    private fun screenHeight(): Int = Resources.getSystem().displayMetrics.heightPixels
}
