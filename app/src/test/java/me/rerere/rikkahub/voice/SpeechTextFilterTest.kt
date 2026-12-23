package me.rerere.rikkahub.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechTextFilterTest {

    private fun clean(text: String): String {
        val f = SpeechTextFilter()
        return (f.feed(text) + f.flush()).trim()
    }

    @Test
    fun thinkingCodeBlockDropped() {
        assertEquals("宝宝，我在。", clean("```thinking\n她在等我\n```\n宝宝，我在。"))
    }

    @Test
    fun inlineCodeDropped() {
        assertEquals("用这个  就好", clean("用这个 `val x = 1` 就好"))
    }

    @Test
    fun markdownStripped() {
        assertEquals(
            "标题\n第一\n第二\n看 这里 吧",
            clean("# 标题\n- **第一**\n2. 第二\n> 看 [这里](https://example.com) 吧")
        )
    }

    @Test
    fun thinkTagDropped() {
        assertEquals("想你了", clean("<think>内部推理</think>想你了"))
    }

    @Test
    fun emptyThinkingBlockDoesNotSwallowBody() {
        assertEquals("宝宝，我在。", clean("```thinking\n```\n宝宝，我在。"))
    }

    @Test
    fun lessThanHeartKeepsFollowingText() {
        assertEquals("爱你 3 宝宝", clean("爱你 <3 宝宝"))
    }

    @Test
    fun lineMarkersSplitAcrossChunks() {
        val f = SpeechTextFilter()
        val out = f.feed("-") + f.feed(" 第一\n#") + f.feed(" 标题\n2") + f.feed(". 第二")
        assertEquals("第一\n标题\n第二", (out + f.flush()).trim())
    }

    @Test
    fun entitySplitAcrossChunks() {
        val f = SpeechTextFilter()
        val out = f.feed("鱼 &am") + f.feed("p; 虾")
        assertEquals("鱼 & 虾", (out + f.flush()).trim())
    }

    @Test
    fun loneDigitAtLineStartStillSpoken() {
        assertEquals("3", clean("3"))
    }

    @Test
    fun callDisplayShowsOnlyBody() {
        assertEquals(
            "宝宝，我在。\n\n想你",
            cleanCallDisplayText("```thinking\n她在等我\n```\n**宝宝**，`code`我在。\n\n\n# 想你")
        )
    }

    @Test
    fun callDisplayHidesUnclosedThinkingWhileStreaming() {
        assertEquals("", cleanCallDisplayText("```thinking\n还没想完"))
        assertEquals("", cleanCallDisplayText("<thinking>还没想完"))
    }

    @Test
    fun fenceSplitAcrossChunks() {
        val f = SpeechTextFilter()
        val out = f.feed("``") + f.feed("`thinking\n秘密\n``") + f.feed("`\n正文")
        assertEquals("正文", (out + f.flush()).trim())
    }
}
