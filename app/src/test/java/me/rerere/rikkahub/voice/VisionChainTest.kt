package me.rerere.rikkahub.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionChainTest {
    @Test
    fun normalizeBaseUrlKeepsV1() {
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            VisionChain.normalizeBaseUrl(
                "https://dashscope.aliyuncs.com/compatible-mode/v1/"
            )
        )
    }

    @Test
    fun normalizeBaseUrlStripsChatCompletions() {
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            VisionChain.normalizeBaseUrl(
                "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
            )
        )
    }

    @Test
    fun normalizeBaseUrlAddsMissingV1() {
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            VisionChain.normalizeBaseUrl("https://dashscope.aliyuncs.com/compatible-mode")
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            VisionChain.normalizeBaseUrl("https://dashscope.aliyuncs.com")
        )
        assertEquals(
            "https://api.example.com/v1",
            VisionChain.normalizeBaseUrl(" https://api.example.com ")
        )
    }

    @Test
    fun normalizeBaseUrlAddsSchemeAndGroqOpenAiSuffix() {
        assertEquals(
            "https://api.example.com/v1",
            VisionChain.normalizeBaseUrl("api.example.com")
        )
        assertEquals(
            "http://192.168.1.10:8000/v1",
            VisionChain.normalizeBaseUrl("192.168.1.10:8000")
        )
        assertEquals(
            "https://api.groq.com/openai/v1",
            VisionChain.normalizeBaseUrl("https://api.groq.com/openai")
        )
    }
}
