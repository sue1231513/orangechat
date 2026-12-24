package me.rerere.rikkahub.voice

import me.rerere.ai.ui.UIMessageAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallSummaryBubbleTest {

    private fun spec(
        durationSeconds: Long = 0,
        video: Boolean = false,
        incoming: Boolean = false,
        endedBy: String = "user",
        answered: Boolean = false,
    ) = voiceCallSummaryBubbleSpec(
        UIMessageAnnotation.VoiceCallSummary(
            durationSeconds = durationSeconds,
            video = video,
            incoming = incoming,
            endedBy = endedBy,
            answered = answered,
        )
    )

    @Test
    fun heInitiatedConnectedBubbleOnHisSideWithDuration() {
        // 图1：他发起视频通话，接通后不管谁挂，气泡都在他那边
        val byHer = spec(durationSeconds = 391, video = true, incoming = true, endedBy = "user", answered = true)
        assertTrue(byHer.initiatorIsAssistant)
        assertTrue(byHer.video)
        assertEquals("通话时长 06:31", byHer.label)
        val byHim = spec(durationSeconds = 391, video = true, incoming = true, endedBy = "assistant", answered = true)
        assertTrue(byHim.initiatorIsAssistant)
        assertEquals("通话时长 06:31", byHim.label)
    }

    @Test
    fun sheInitiatedConnectedBubbleOnHerSideWithDuration() {
        // 图4/图5：她发起，语音/视频都在她那边
        val voice = spec(durationSeconds = 76, video = false, incoming = false, endedBy = "assistant", answered = true)
        assertFalse(voice.initiatorIsAssistant)
        assertFalse(voice.video)
        assertEquals("通话时长 01:16", voice.label)
        val video = spec(durationSeconds = 52, video = true, incoming = false, endedBy = "user", answered = true)
        assertFalse(video.initiatorIsAssistant)
        assertTrue(video.video)
        assertEquals("通话时长 00:52", video.label)
    }

    @Test
    fun answeredUnderOneSecondStillShowsDuration() {
        val s = spec(durationSeconds = 0, incoming = true, endedBy = "user", answered = true)
        assertEquals("通话时长 00:00", s.label)
    }

    @Test
    fun durationOverOneHourUsesHourFormat() {
        assertEquals("1:02:03", formatVoiceCallDuration(3723))
        assertEquals("00:00", formatVoiceCallDuration(0))
        assertEquals("59:59", formatVoiceCallDuration(3599))
    }

    @Test
    fun hesitantTimeoutShowsUnansweredOnHisSide() {
        // 图2：他打来她犹豫超时，他那边「未应答」
        val s = spec(video = true, incoming = true, endedBy = "timeout")
        assertTrue(s.initiatorIsAssistant)
        assertEquals("未应答", s.label)
    }

    @Test
    fun rejectedEitherDirectionShowsOnInitiatorSide() {
        // 图3：他打来她拒绝 -> 他那边已拒绝
        val sheRejects = spec(video = true, incoming = true, endedBy = "user")
        assertTrue(sheRejects.initiatorIsAssistant)
        assertEquals("已拒绝", sheRejects.label)
        // 她打去他拒绝 -> 她那边已拒绝
        val heRejects = spec(video = false, incoming = false, endedBy = "assistant")
        assertFalse(heRejects.initiatorIsAssistant)
        assertEquals("已拒绝", heRejects.label)
    }

    @Test
    fun ringingCancelsKeepExistingWordingOnInitiatorSide() {
        val sheCancels = spec(incoming = false, endedBy = "user")
        assertFalse(sheCancels.initiatorIsAssistant)
        assertEquals("已取消", sheCancels.label)
        val heCancels = spec(incoming = true, endedBy = "assistant")
        assertTrue(heCancels.initiatorIsAssistant)
        assertEquals("对方已取消", heCancels.label)
    }

    @Test
    fun disconnectShowsOnInitiatorSide() {
        val his = spec(video = true, incoming = true, endedBy = "disconnect")
        assertTrue(his.initiatorIsAssistant)
        assertEquals("连接已断开", his.label)
        val hers = spec(incoming = false, endedBy = "disconnect")
        assertFalse(hers.initiatorIsAssistant)
        assertEquals("连接已断开", hers.label)
    }

    @Test
    fun legacyUnannotatedSummariesRenderAsBubbles() {
        val duration = legacyVoiceCallSummaryBubbleSpec("视频通话 06:31")
        assertEquals("通话时长 06:31", duration?.label)
        assertTrue(duration?.video == true)
        val heRejects = legacyVoiceCallSummaryBubbleSpec("语音通话 对方已拒绝")
        assertFalse(heRejects?.initiatorIsAssistant == true)
        assertEquals("已拒绝", heRejects?.label)
        val sheRejects = legacyVoiceCallSummaryBubbleSpec("视频通话 已拒绝")
        assertTrue(sheRejects?.initiatorIsAssistant == true)
        assertEquals(null, legacyVoiceCallSummaryBubbleSpec("普通系统消息"))
    }
}
