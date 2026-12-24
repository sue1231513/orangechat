package me.rerere.rikkahub.ui.pages.voice

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 参考图同款手绘听筒（斜放为接听，旋转 135° 横放为挂断）。
 * [PhoneHandsetIcon] 实心，只用来电页按钮，保持不变。
 */
private fun PathBuilder.phoneHandsetPath() {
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

internal val PhoneHandsetIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "PhoneHandset",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            phoneHandsetPath()
        }
    }.build()
}
