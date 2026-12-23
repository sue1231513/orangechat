package me.rerere.rikkahub.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class SentenceSplitterTest {

    @Test
    fun commaAndNewlineDoNotSplitSentence() {
        val out = mutableListOf<String>()
        val splitter = SentenceSplitter { out.add(it) }
        splitter.feed("[softly] 宝宝，我在呢，\n想你了——真的。")
        assertEquals(listOf("[softly] 宝宝，我在呢，\n想你了——真的。"), out)
    }

    @Test
    fun ellipsisDoesNotSplitSentence() {
        val out = mutableListOf<String>()
        val splitter = SentenceSplitter { out.add(it) }
        splitter.feed("我……嗯……想你了。")
        assertEquals(listOf("我……嗯……想你了。"), out)
    }

    @Test
    fun flushEmitsTailWithoutPunctuation() {
        val out = mutableListOf<String>()
        val splitter = SentenceSplitter { out.add(it) }
        splitter.feed("宝宝过来")
        splitter.flush()
        assertEquals(listOf("宝宝过来"), out)
    }
}
