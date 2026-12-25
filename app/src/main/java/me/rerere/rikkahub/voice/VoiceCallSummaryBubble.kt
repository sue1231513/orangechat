package me.rerere.rikkahub.voice

import me.rerere.ai.ui.UIMessageAnnotation

/**
 * 通话条气泡的显示判定（纯逻辑，可单测）。
 *
 * 气泡永远落在发起方那一侧：他发起（incoming=true，她是被叫）在左侧，
 * 图标在前、文字在后；她发起在右侧，文字在前、图标在后。
 * 谁挂断不影响落点。消息本身仍是 SYSTEM + VoiceCallSummary 标注，
 * 进上下文的说法（voiceCallSummaryContextText）完全不走这里。
 */
data class VoiceCallSummaryBubbleSpec(
    /** true=他发起，气泡在左侧（assistant 侧）；false=她发起，右侧（user 侧）。 */
    val initiatorIsAssistant: Boolean,
    val video: Boolean,
    /** 气泡文字：通话时长 MM:SS / 未应答 / 已拒绝 / 已取消 / 对方已取消 / 连接已断开。 */
    val label: String,
)

fun voiceCallSummaryBubbleSpec(
    summary: UIMessageAnnotation.VoiceCallSummary,
): VoiceCallSummaryBubbleSpec {
    val label = when {
        // 接通过（哪怕不到 1 秒）：只显示时长，谁挂都一样
        summary.answered || summary.durationSeconds > 0 ->
            "通话时长 ${formatVoiceCallDuration(summary.durationSeconds)}"
        summary.endedBy == "disconnect" -> "连接已断开"
        // 他打来、她犹豫超时没接：他那边冒「未应答」
        summary.incoming && summary.endedBy == "timeout" -> "未应答"
        // 拒接两种方向都在发起方显示「已拒绝」：
        // 他打来她拒（incoming + user），她打去他拒（!incoming + assistant）
        summary.incoming && summary.endedBy == "user" -> "已拒绝"
        !summary.incoming && summary.endedBy == "assistant" -> "已拒绝"
        // 他响铃阶段自己取消：沿用原通话条 wording「对方已取消」
        summary.incoming && summary.endedBy == "assistant" -> "对方已取消"
        // 她响铃阶段自己取消：沿用「已取消」
        !summary.incoming && summary.endedBy == "user" -> "已取消"
        // 兜底：未知 endedBy 不猜，按原通话条的取消说法
        summary.incoming -> "对方已取消"
        else -> "已取消"
    }
    return VoiceCallSummaryBubbleSpec(
        initiatorIsAssistant = summary.incoming,
        video = summary.video,
        label = label,
    )
}

/** MM:SS；超过 1 小时 h:mm:ss，与原通话条时长格式一致。 */
fun formatVoiceCallDuration(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%02d:%02d".format(m, s)
    }
}

/**
 * 旧版本/标注丢失的通话条只有 SYSTEM 原文（如「语音通话 03:24」），
 * 也要渲染成气泡不再居中灰字。发起方按原文措辞推断：
 * 「对方已拒绝」=她打去他拒（她侧）；「对方已取消」=他打来取消/超时（他侧）；
 * 「已拒绝」=他打来她拒（他侧）；「已取消」=她打去她取消（她侧）；
 * 只有时长的旧条无从判断发起方，默认她侧。不是通话条返回 null。
 */
fun legacyVoiceCallSummaryBubbleSpec(text: String): VoiceCallSummaryBubbleSpec? {
    val trimmed = text.trim()
    val match = Regex(
        "^(语音通话|视频通话)(?:\\s+(\\d+:\\d{2}(?::\\d{2})?|对方已拒绝|对方已取消|已拒绝|已取消|连接已断开))?$"
    ).matchEntire(trimmed) ?: return null
    val video = match.groupValues[1] == "视频通话"
    val tail = match.groupValues[2]
    return when {
        tail.contains(":") -> VoiceCallSummaryBubbleSpec(false, video, "通话时长 $tail")
        tail == "对方已拒绝" -> VoiceCallSummaryBubbleSpec(false, video, "已拒绝")
        tail == "对方已取消" -> VoiceCallSummaryBubbleSpec(true, video, "对方已取消")
        tail == "已拒绝" -> VoiceCallSummaryBubbleSpec(true, video, "已拒绝")
        tail == "连接已断开" -> VoiceCallSummaryBubbleSpec(false, video, "连接已断开")
        else -> VoiceCallSummaryBubbleSpec(false, video, "已取消")
    }
}
