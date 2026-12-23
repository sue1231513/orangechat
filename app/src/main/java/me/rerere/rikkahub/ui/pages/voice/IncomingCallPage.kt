package me.rerere.rikkahub.ui.pages.voice

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.components.ui.UIAvatar

private val ColorBgTop = Color(0xFF3A3A42)
private val ColorBgBottom = Color(0xFF17171C)
private val ColorAccept = Color(0xFF4ED93E)
private val ColorDecline = Color(0xFFF6534E)

/** Eli 主动来电响铃时长：超时未接，他取消。 */
const val INCOMING_CALL_TIMEOUT_MS = 30_000L

@Composable
fun IncomingCallPage(
    conversationId: String,
    assistantName: String,
    assistantAvatar: Avatar? = null,
    reason: String = "",
    video: Boolean = false,
    onStartCall: () -> Unit,
    onDecline: () -> Unit,
    onTimeout: () -> Unit = onDecline,
) {
    val context = LocalContext.current
    // 按这次来电记状态：页面被复用给下一通来电时不能带着上一通的 handled
    var handled by remember(conversationId, reason, video) { mutableStateOf(false) }
    var cancelled by remember(conversationId, reason, video) { mutableStateOf(false) }

    fun act(action: () -> Unit) {
        if (handled) return
        handled = true
        runCatching { getVibrator(context)?.cancel() }
        action()
    }

    LaunchedEffect(conversationId, reason, video) {
        // 来电页已露面：撤掉后台全屏通知，别接完还挂着
        runCatching {
            context.getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(9101)
        }
        val vibrator = getVibrator(context)
        // 震动失败（无权限/无马达）不能把来电页带崩
        runCatching {
            if (vibratorHasAmplitudeControl(vibrator)) {
                vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(longArrayOf(0, 800, 800), 0)
            }
        }
        // 犹豫超时：他取消，先显示「对方已取消」，再触发他的回复
        delay(INCOMING_CALL_TIMEOUT_MS)
        if (!handled) {
            handled = true
            cancelled = true
            runCatching { getVibrator(context)?.cancel() }
            delay(1600)
            onTimeout()
        }
    }
    DisposableEffect(conversationId, reason, video) {
        onDispose { runCatching { getVibrator(context)?.cancel() } }
    }

    BackHandler { act(onDecline) }

    val transition = rememberInfiniteTransition(label = "incoming_pulse")
    val pulse by transition.animateFloat(
        initialValue = 0.97f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(animation = tween(1400), repeatMode = RepeatMode.Reverse),
        label = "pulse"
    )
    val displayName = assistantName.ifBlank { "Eli" }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(ColorBgTop, ColorBgBottom)))
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.size(70.dp))

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                // 她上传的助手头像，圆形居中
                Box(
                    modifier = Modifier.scale(if (cancelled) 1f else pulse),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier.size(168.dp).clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.06f))
                    )
                    Box(
                        modifier = Modifier.size(140.dp).clip(CircleShape)
                            .border(2.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        UIAvatar(
                            name = displayName,
                            value = assistantAvatar ?: Avatar.Dummy,
                            modifier = Modifier.size(140.dp).clip(CircleShape)
                        )
                    }
                }
                Spacer(modifier = Modifier.size(26.dp))
                Text(displayName, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.size(10.dp))
                // 不显示「正在给你打电话」，显示他自己写的这次想说的话/原因
                Text(
                    // 他没写原因时也要让人知道这是语音还是视频来电
                    text = when {
                        cancelled -> "对方已取消"
                        reason.isNotBlank() -> reason.trim()
                        video -> "视频通话来电"
                        else -> "语音通话来电"
                    },
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 16.sp,
                    // 他写的原因再长也不能把接听/挂断顶出屏幕
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }

            if (cancelled) {
                Spacer(modifier = Modifier.size(150.dp))
            } else {
                Row(
                    // 按钮改小、两者距离拉远：贴向左右两边，不挤在中间
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .padding(bottom = 56.dp)
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                ) {
                    // 参考图：左红大圆挂断（白色听筒横放）、右绿大圆接听（白色听筒斜放）
                    IncomingCallButton("挂断", { act(onDecline) }, ColorDecline, iconRotation = 135f)
                    IncomingCallButton("接听", { act(onStartCall) }, ColorAccept, iconRotation = 0f)
                }
            }
        }
    }
}

@Composable
private fun IncomingCallButton(
    label: String,
    onClick: () -> Unit,
    backgroundColor: Color,
    iconRotation: Float,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(onClick = onClick, shape = CircleShape, color = backgroundColor, modifier = Modifier.size(72.dp)) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    PhoneHandsetIcon,
                    label,
                    tint = Color.White,
                    modifier = Modifier.size(36.dp).rotate(iconRotation)
                )
            }
        }
        Spacer(modifier = Modifier.size(8.dp))
        Text(label, color = Color.White, fontSize = 15.sp)
    }
}

/** 参考图同款白色实心听筒（斜放为接听，旋转 135° 横放为挂断）。 */
private val PhoneHandsetIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "PhoneHandset",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(6.62f, 10.79f)
            curveToRelative(1.44f, 2.83f, 3.76f, 5.14f, 6.59f, 6.59f)
            lineToRelative(2.2f, -2.2f)
            curveToRelative(0.27f, -0.27f, 0.67f, -0.36f, 1.02f, -0.24f)
            curveToRelative(1.12f, 0.37f, 2.33f, 0.57f, 3.57f, 0.57f)
            curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
            verticalLineTo(20f)
            curveToRelative(0f, 0.55f, -0.45f, 1f, -1f, 1f)
            curveToRelative(-9.39f, 0f, -17f, -7.61f, -17f, -17f)
            curveToRelative(0f, -0.55f, 0.45f, -1f, 1f, -1f)
            horizontalLineToRelative(3.5f)
            curveToRelative(0.55f, 0f, 1f, 0.45f, 1f, 1f)
            curveToRelative(0f, 1.25f, 0.2f, 2.45f, 0.57f, 3.57f)
            curveToRelative(0.11f, 0.35f, 0.03f, 0.74f, -0.25f, 1.02f)
            lineToRelative(-2.2f, 2.2f)
            close()
        }
    }.build()
}

private fun getVibrator(context: Context): Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
    manager?.defaultVibrator
} else {
    @Suppress("DEPRECATION")
    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
}

private fun vibratorHasAmplitudeControl(vibrator: Vibrator?): Boolean =
    vibrator != null && vibrator.hasAmplitudeControl()
