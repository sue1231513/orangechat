package me.rerere.rikkahub.ui.pages.voice

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CallEnd01
import me.rerere.rikkahub.data.model.Avatar

private val ColorHangUp = Color(0xFFE5484D)

/**
 * 呼叫等待界面（参考图）：顶部 00:00、助手头像大圆角方块、名字、等待对方接受邀请…
 * 背景由 VoiceCallPage 的深色渐变提供。
 */
@Composable
fun CallingWaitScreen(
    assistantName: String = "",
    assistantAvatar: Avatar? = null,
    onCancel: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(48.dp))
        Text(
            "00:00",
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(Modifier.height(28.dp))

        CallAvatar(
            name = assistantName.ifBlank { "Eli" },
            avatar = assistantAvatar,
            size = 150.dp
        )
        Spacer(Modifier.height(18.dp))
        Text(
            assistantName.ifBlank { "Eli" },
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold
        )

        Spacer(Modifier.weight(1f))
        Text(
            "等待对方接受邀请…",
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 15.sp
        )
        Spacer(Modifier.weight(1f))

        Surface(
            onClick = onCancel,
            shape = CircleShape,
            color = ColorHangUp,
            modifier = Modifier.size(76.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    HugeIcons.CallEnd01,
                    "取消",
                    tint = Color.White,
                    modifier = Modifier.size(30.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "取消",
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 13.sp
        )
        Spacer(Modifier.height(44.dp))
    }
}
