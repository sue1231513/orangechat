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
    fun emotionTagsKeptForTts() {
        val f = SpeechTextFilter(keepEmotionTags = true)
        val out = f.feed("[happy] 宝宝，我在。[whisper] 想你了")
        assertEquals("[happy] 宝宝，我在。[whisper] 想你了", (out + f.flush()).trim())
    }

    @Test
    fun emotionTagsHiddenInCallDisplay() {
        assertEquals(
            "宝宝，我在。想你了",
            cleanCallDisplayText("[happy] 宝宝，我在。[whispers] 想你了")
        )
        // 完整清单里的多词标签显示时也要过滤干净，朗读侧保留
        val tagged = "[resigned tone] 算了。[laughs softly] 过来。[beginning to speak] 我想说……"
        assertEquals("算了。过来。我想说……", cleanCallDisplayText(tagged))
        val tts = SpeechTextFilter(keepEmotionTags = true)
        assertEquals(tagged, (tts.feed(tagged) + tts.flush()).trim())
    }

    @Test
    fun emotionTagSplitAcrossChunks() {
        val tts = SpeechTextFilter(keepEmotionTags = true)
        val spoken = tts.feed("[hap") + tts.feed("py] 宝宝")
        assertEquals("[happy] 宝宝", (spoken + tts.flush()).trim())

        val display = SpeechTextFilter()
        val shown = display.feed("[hap") + display.feed("py] 宝宝")
        assertEquals("宝宝", (shown + display.flush()).trim())
    }

    @Test
    fun linkTextIsNotEmotionTag() {
        assertEquals("看 这里 吧", clean("看 [这里](https://example.com) 吧"))
        val f = SpeechTextFilter(keepEmotionTags = true)
        assertEquals("看 happy 吧", (f.feed("看 [happy](https://example.com) 吧") + f.flush()).trim())
    }

    @Test
    fun stripEmotionTagsForTextChatAfterCall() {
        // 挂断后打字回复模仿通话标签：白名单标签整段去掉
        assertEquals(
            "宝宝，我在。刚才挂了也没事。",
            stripEmotionTags("[softly]宝宝，我在。[pauses][whispers]刚才挂了也没事。"),
        )
        assertEquals("嗯，听你的", stripEmotionTags("[laughs softly] 嗯，听你的"))
        // 普通英文方括号和链接文字不动
        assertEquals("看 [note] 和 [这里](https://example.com)", stripEmotionTags("看 [note] 和 [这里](https://example.com)"))
        assertEquals("没有标签", stripEmotionTags("没有标签"))
        // 变体与组合标签也要剥（#192 白名单漏剥）
        assertEquals("宝宝", stripEmotionTags("[whispering]宝宝").trim())
        assertEquals("嗯", stripEmotionTags("[softly, smiling]嗯").trim())
        assertEquals("好", stripEmotionTags("[happy and excited]好").trim())
        assertEquals("来", stripEmotionTags("[gently][warmly]来").trim())
    }

    @Test
    fun voiceCallMarkerNeverSpokenOrShown() {
        // 模型模仿历史标识写进回复：朗读/字幕都不能出现「通话中你说的话」
        val tagged = "[通话中·你说的话] [softly]宝宝，我在。[pauses][whispers]想你了"
        val tts = SpeechTextFilter(keepEmotionTags = true)
        assertEquals(
            "[softly]宝宝，我在。[pauses][whispers]想你了",
            (tts.feed(tagged) + tts.flush()).trim(),
        )
        assertEquals("宝宝，我在。想你了", cleanCallDisplayText(tagged))
        // 她口述的变体
        assertEquals("宝宝", cleanCallDisplayText("[通话中]你说的话 宝宝"))
        assertEquals("宝宝", stripVoiceCallMarkers("[通话中·你说的话] 宝宝").trim())
        assertEquals("宝宝", stripEmotionTags("[通话中·你说的话] [softly]宝宝").trim())
    }

    @Test
    fun voiceCallMarkerSplitAcrossChunks() {
        val tts = SpeechTextFilter(keepEmotionTags = true)
        val spoken = tts.feed("[通话") + tts.feed("中·你说的话] [happy]宝宝")
        assertEquals("[happy]宝宝", (spoken + tts.flush()).trim())
        val display = SpeechTextFilter()
        val shown = display.feed("[通话中·你说") + display.feed("的话] 宝宝")
        assertEquals("宝宝", (shown + display.flush()).trim())
    }

    @Test
    fun fenceSplitAcrossChunks() {
        val f = SpeechTextFilter()
        val out = f.feed("``") + f.feed("`thinking\n秘密\n``") + f.feed("`\n正文")
        assertEquals("正文", (out + f.flush()).trim())
    }
}
