package me.rerere.rikkahub.voice

/**
 * 通话流式分句：只在句末标点处切，整句一次送合成。
 *
 * 以前逗号（满 15 字）、破折号、换行、省略号都切，每段单独调一次
 * ElevenLabs、单独成一个音频片段；片段首尾自带静音，拼起来就是
 * 一句话中间有空、语速听着也慢。现在逗号等句中标点不切，
 * 没句号的尾巴由 VoiceCallManager 停顿后 flush 补播。
 */
class SentenceSplitter(
    private val maxLength: Int = 120,
    private val onSentence: (String) -> Unit
) {
    private val buffer = StringBuilder()
    private val sentenceEnders = setOf('。', '！', '？', '.', '!', '?')

    fun feed(text: String) {
        for (ch in text) {
            buffer.append(ch)
            if (ch in sentenceEnders) { emitBuffer(); continue }
            if (buffer.length >= maxLength) {
                // 硬切避开未闭合的情绪标签 [softly，别把标签切成两半送合成
                val unclosedTag = buffer.lastIndexOf('[') > buffer.lastIndexOf(']')
                if (!unclosedTag || buffer.length >= maxLength + 40) {
                    emitBuffer()
                }
                continue
            }
        }
    }
    fun flush() { emitBuffer() }
    fun reset() { buffer.clear() }
    private fun emitBuffer() { val s = buffer.toString().trim(); buffer.clear(); if (s.isNotEmpty()) onSentence(s) }
}
