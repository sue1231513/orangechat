package me.rerere.tts.provider.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElevenLabsTextTest {

    @Test
    fun chineseSpacesRemovedSoNoMidSentencePause() {
        assertEquals(
            "[softly] 宝宝，我在呢，想你了。",
            normalizeElevenLabsText("[softly] 宝宝 ， 我 在 呢 ， 想 你 了 。")
        )
    }

    @Test
    fun englishWordSpacesKept() {
        assertEquals(
            "[happy] I miss you 宝宝",
            normalizeElevenLabsText("[happy]  I   miss you 宝宝")
        )
    }

    @Test
    fun tagGetsSpaceBeforeChinese() {
        assertEquals("[whispers] 过来", normalizeElevenLabsText("[whispers]过来"))
    }

    @Test
    fun dialogueModelsAreV3AndV4() {
        assertTrue(isElevenLabsDialogueModel("eleven_v4_turbo"))
        assertTrue(isElevenLabsDialogueModel("eleven_v4"))
        assertTrue(isElevenLabsDialogueModel("eleven_v3"))
        assertFalse(isElevenLabsDialogueModel("eleven_flash_v2_5"))
        assertFalse(isElevenLabsDialogueModel("eleven_multilingual_v2"))
    }
}
