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
}
