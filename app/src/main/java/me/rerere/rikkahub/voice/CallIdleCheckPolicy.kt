package me.rerere.rikkahub.voice

/**
 * 通话中一分钟没回话查岗的判定（纯逻辑，可单测）。
 *
 * 范围只限打电话期间：普通聊天/主动消息不查岗，激进模式动向
 * 实时触发也不走这里。通话中动向取消推送，她一分钟没回话才
 * 后台静默注入「对方一分钟没回话了，调用工具看看她在干嘛」。
 */
object CallIdleCheckPolicy {

    const val IDLE_MS = 60_000L

    /**
     * 是否该触发查岗：
     * - 必须已接通且未挂断（响铃/挂断后永不触发）；
     * - 距她上次说话/打字（或接通）满一分钟；
     * - 同一段沉默只触发一次，她回话后由调用方重置标记。
     */
    fun shouldTrigger(
        nowMs: Long,
        lastUserInputAtMs: Long,
        answered: Boolean,
        ended: Boolean,
        alreadyTriggeredForThisSilence: Boolean,
    ): Boolean {
        if (!answered || ended || alreadyTriggeredForThisSilence) return false
        if (lastUserInputAtMs <= 0L) return false
        return nowMs - lastUserInputAtMs >= IDLE_MS
    }

    /** 距离可触发还剩多久（毫秒），已到期为 0。 */
    fun remainingMs(nowMs: Long, lastUserInputAtMs: Long): Long {
        if (lastUserInputAtMs <= 0L) return IDLE_MS
        return (IDLE_MS - (nowMs - lastUserInputAtMs)).coerceAtLeast(0L)
    }
}
