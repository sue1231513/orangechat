package me.rerere.rikkahub.voice

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveCallContextTest {

    @After
    fun tearDown() {
        ActiveCallContext.clearAll()
    }

    @Test
    fun connectedVoiceCallPromptHasKindAndDuration() {
        ActiveCallContext.answered(
            conversationId = "conv-1",
            callId = "call-1",
            video = false,
            incoming = false,
            answeredAtMs = 1_000_000L,
        )
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 1_000_000L + 204_000L)
        assertTrue(prompt.contains("语音通话"))
        assertTrue(prompt.contains("03:24"))
        assertTrue(prompt.contains("3分24秒"))
        assertTrue(prompt.contains("看不到画面"))
        // 不是这个窗口的通话不带
        assertEquals("", ActiveCallContext.promptFor("conv-2", nowMs = 1_204_000L))
    }

    @Test
    fun videoToggleUpdatesPrompt() {
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = true, answeredAtMs = 0L)
        ActiveCallContext.updateVideo("conv-1", "call-1", video = true)
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 65_000L)
        assertTrue(prompt.contains("视频通话"))
        assertTrue(prompt.contains("01:05"))
        assertTrue(prompt.contains("你打给她的"))
    }

    @Test
    fun ringingPromptHasNoDuration() {
        ActiveCallContext.ringing("conv-1", "call-1", video = true, incoming = false)
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 999_000L)
        assertTrue(prompt.contains("视频通话"))
        assertTrue(prompt.contains("还没有接通"))
        assertTrue(!prompt.contains("已经接通"))
    }

    @Test
    fun ringingPromptGoesToChatWithoutEmotionTags() {
        // 响铃决策句显示在聊天框、不是通话界面朗读：禁标签，
        // 不带完整标签清单；接通后才每句带标签
        ActiveCallContext.ringing("conv-1", "call-1", video = false, incoming = false)
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
        assertTrue(prompt.contains("显示在聊天框里"))
        assertTrue(prompt.contains("禁止携带情绪标签"))
        assertTrue(!prompt.contains("每一句话都一定要带英文情绪标签"))
        assertTrue(!prompt.contains("[whispers]"))
    }

    @Test
    fun promptHasFullEmotionTagList() {
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
        // 完整清单三类 + 用法 + 哄睡组合都要告诉 AI
        for (tag in listOf(
            "[happy]", "[softly]", "[whispers]", "[teasing]", "[resigned tone]", "[deadpan]", "[upset]",
            "[laughs softly]", "[sigh of relief]", "[clears throat]", "[yawns]",
            "[pauses]", "[stammers]", "[drawn out]", "[beginning to speak]", "[interrupting]",
        )) {
            assertTrue("missing $tag", prompt.contains(tag))
        }
        assertTrue(prompt.contains("哄睡组合"))
        // 后台静默注入：通话说话一定要带标签，显示过滤、她看不见
        assertTrue(prompt.contains("后台静默带入"))
        assertTrue(prompt.contains("每一句话都一定要带英文情绪标签"))
        assertTrue(prompt.contains("不许出现没有标签的裸句"))
        assertTrue(prompt.contains("显示时会被过滤掉"))
        // 一句话可以多个标签，不是只能一个
        assertTrue(prompt.contains("一句话可以带多个标签"))
        // 主动挂断工具写进提示词：先说再调 end_voice_call
        assertTrue(prompt.contains("end_voice_call"))
        assertTrue(prompt.contains("必须调用 end_voice_call"))
        assertTrue(prompt.contains("你已挂断"))
        // 标识绝不输出
        assertTrue(prompt.contains("绝对不要写这种标识"))
    }

    @Test
    fun callPromptLimitsEachTurnToFewShortSentences() {
        // 接通（含 PaiVoice 后端）和响铃都带每轮 1-3 句限制
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        val connected = ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
        assertTrue(connected.contains("每次只说1到3句短句就停"))
        assertTrue(connected.contains("不要独白"))
        assertTrue(
            ActiveCallContext.connectedPromptForBackend(video = true, incoming = true)
                .contains("每次只说1到3句短句就停")
        )
        ActiveCallContext.ringing("conv-1", "call-2", video = false, incoming = false)
        assertTrue(
            ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
                .contains("每次只说1到3句短句就停")
        )
        // 挂断后文字聊天不带这个限制，只带禁标签
        ActiveCallContext.clearAll()
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 01:00",
            endedBy = "user",
            answered = true,
        )
        val postCall = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(!postCall.contains("每次只说1到3句"))
        assertTrue(postCall.contains("禁止再携带情绪标签"))
    }

    @Test
    fun isActiveOnlyMatchesCurrentCall() {
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = true, answeredAtMs = 0L)
        assertTrue(ActiveCallContext.isActive("conv-1", "call-1"))
        assertTrue(!ActiveCallContext.isActive("conv-1", "call-2"))
        assertTrue(!ActiveCallContext.isActive("conv-2", "call-1"))
        ActiveCallContext.clear("conv-1", "call-1")
        assertTrue(!ActiveCallContext.isActive("conv-1", "call-1"))
    }

    @Test
    fun isInCallForMatchesRingingAndAnswered() {
        ActiveCallContext.ringing("conv-1", "call-1", video = false, incoming = false)
        assertTrue(ActiveCallContext.isInCallFor("conv-1"))
        assertTrue(!ActiveCallContext.isInCallFor("conv-2"))
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        assertTrue(ActiveCallContext.isInCallFor("conv-1"))
        ActiveCallContext.clear("conv-1", "call-1")
        assertTrue(!ActiveCallContext.isInCallFor("conv-1"))
    }

    @Test
    fun clearRemovesPrompt() {
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        ActiveCallContext.clear("conv-1", "call-1")
        assertEquals("", ActiveCallContext.promptFor("conv-1", nowMs = 60_000L))
    }

    @Test
    fun connectedPromptExplainsCallMarkers() {
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        val prompt = ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
        assertTrue(prompt.contains("[通话中·她说的话]"))
        assertTrue(prompt.contains("[通话中·你说的话]"))
    }

    @Test
    fun endedPromptSaysOpponentHungUpWithGreyText() {
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 03:24",
            durationSeconds = 204,
            video = false,
            incoming = false,
            endedBy = "user",
            answered = true,
        )
        // 灰字还没进历史时也带：hasRecentVoiceCall=false 照样直达
        val prompt = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(prompt.contains("对方挂断了你的来电"))
        assertTrue(prompt.contains("语音/视频通话已结束，请用文字回复，禁止再携带情绪标签"))
        assertTrue(prompt.contains("语音通话 03:24"))
        assertTrue(prompt.contains("现在不在通话中"))
        assertEquals("", ActiveCallContext.postCallPromptFor("conv-2", hasRecentVoiceCall = false))
        // 新通话开始后旧挂断事实不再带
        ActiveCallContext.ringing("conv-1", "call-2", video = false, incoming = false)
        assertEquals("", ActiveCallContext.endedPromptFor("conv-1"))
    }

    @Test
    fun timeoutPromptSaysLongNoAnswerCancelled() {
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 对方已取消",
            incoming = true,
            endedBy = "timeout",
            answered = false,
        )
        val prompt = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(prompt.contains("对方长时间不接电话，已自动取消"))
        assertTrue(prompt.contains("语音/视频通话已结束，请用文字回复，禁止再携带情绪标签"))
        assertTrue(prompt.contains("语音通话 对方已取消"))
    }

    @Test
    fun postCallPromptOnlyWhenCallEndedAndRecentVoiceExists() {
        // 没打过电话：普通聊天不带
        assertEquals("", ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false))

        // 挂断后：明确已结束、打字不要带情绪标签
        val ended = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = true)
        assertTrue(ended.contains("现在不在通话中"))
        assertTrue(ended.contains("已经挂断结束"))
        assertTrue(ended.contains("语音/视频通话已结束，请用文字回复，禁止再携带情绪标签"))
        assertTrue(ended.contains("[通话中·她说的话]"))

        // 正在通话：不带结束说明（通话状态提示已经在带）
        ActiveCallContext.answered("conv-1", "call-1", video = false, incoming = false, answeredAtMs = 0L)
        assertEquals("", ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = true))
        // 别的窗口没在通话，照常带
        assertTrue(
            ActiveCallContext.postCallPromptFor("conv-2", hasRecentVoiceCall = true)
                .contains("现在不在通话中")
        )
    }

    @Test
    fun postCallTagBanNeverExpiresAndOverridesOldRule() {
        // 半小时前挂的：谁挂的不再说「刚刚」，但禁标签每轮都在
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 03:24",
            endedBy = "user",
            answered = true,
            endedAtMs = System.currentTimeMillis() - 2 * 60 * 60_000L,
        )
        val prompt = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(prompt.contains("语音/视频通话已结束，请用文字回复，禁止再携带情绪标签"))
        assertTrue(prompt.contains("旧规则已经失效"))
        assertTrue(prompt.contains("这条覆盖它"))
        assertTrue(!prompt.contains("刚刚挂断"))
    }

    @Test
    fun newCallRestoresTagRuleAndClearsPostCallBan() {
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 01:00",
            endedBy = "assistant",
            answered = true,
        )
        assertTrue(
            ActiveCallContext.postCallPromptFor("conv-1", false)
                .contains("禁止再携带情绪标签")
        )
        // 新通话接通：结束提醒消失，每句带标签规则恢复
        ActiveCallContext.answered("conv-1", "call-2", video = false, incoming = true, answeredAtMs = 0L)
        assertEquals("", ActiveCallContext.postCallPromptFor("conv-1", true))
        assertTrue(
            ActiveCallContext.promptFor("conv-1", nowMs = 60_000L)
                .contains("每一句话都一定要带英文情绪标签")
        )
    }

    @Test
    fun assistantRingingHangUpPromptsSayWhoHungUp() {
        // 他打来、她没接前他自己取消
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 对方已取消",
            incoming = true,
            endedBy = "assistant",
            answered = false,
        )
        var prompt = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(prompt.contains("你已取消"))
        assertTrue(prompt.contains("被你自己挂断取消了"))

        // 她打来、响铃时他挂断拒接
        ActiveCallContext.recordEnded(
            conversationId = "conv-1",
            summaryText = "语音通话 对方已拒绝",
            incoming = false,
            endedBy = "assistant",
            answered = false,
        )
        prompt = ActiveCallContext.postCallPromptFor("conv-1", hasRecentVoiceCall = false)
        assertTrue(prompt.contains("你已挂断拒接"))
        assertTrue(prompt.contains("被你在响铃时挂断拒接了"))
    }
}
