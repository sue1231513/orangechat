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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
        private const val CLICK_THRESHOLD_PX = 16f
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

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateDurationText()
            handler.postDelayed(this, 500)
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
                        bubbleView?.visibility = if (pageVisible) View.GONE else View.VISIBLE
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
        updateDurationText()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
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
            x = prefs.getInt("x", screenWidth() - dp(150))
            y = prefs.getInt("y", screenHeight() / 3)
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

    /** 拖动 + 点击：位移小视为点击回通话界面，拖动松手贴边并记住位置。 */
    private fun setupTouchListener(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (abs(dx) > CLICK_THRESHOLD_PX || abs(dy) > CLICK_THRESHOLD_PX) {
                        isDragging = true
                    }
                    params.x = initialX + dx.toInt()
                    params.y = initialY + dy.toInt()
                    runCatching { windowManager.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        openCallPage()
                    } else {
                        snapToEdge(view, params)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToEdge(view: View, params: WindowManager.LayoutParams) {
        val width = view.width.takeIf { it > 0 } ?: dp(140)
        val targetX = if (params.x + width / 2 < screenWidth() / 2) {
            dp(12)
        } else {
            screenWidth() - width - dp(12)
        }
        val animator = android.animation.ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 200
            addUpdateListener {
                params.x = it.animatedValue as Int
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    savePosition(params)
                }
            })
        }
        animator.start()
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
