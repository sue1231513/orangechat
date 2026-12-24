package me.rerere.rikkahub.voice

/**
 * 通话字幕显示过滤：与朗读共用同一套规则，只显示正文，
 * ElevenLabs 情绪标签（如 [happy]、[whisper]）也一并去掉，不给她看。
 * 原文不改，仍保留在同窗口上下文、记忆库和通话记录里。
 * 流式回复尚未闭合 thinking/代码块时，feed 会扣住或丢弃该段，不会先露出来。
 */
fun cleanCallDisplayText(text: String): String {
    val filter = SpeechTextFilter()
    return (filter.feed(text) + filter.flush())
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

/**
 * 非通话文字回复兜底去情绪标签：标签只在通话朗读时用，
 * 挂断后打字聊天模型会模仿历史通话回复继续带 [softly] 等标签，
 * 这里按《语音情感标签完整指南》白名单整段去掉（连后面一个空格）。
 * 只认白名单，不动普通英文方括号和 markdown 链接文字。
 */
fun stripEmotionTags(text: String): String =
    stripVoiceCallMarkers(text).replace(EMOTION_TAG_REGEX, "").replace(Regex(" {2,}"), " ")

/**
 * 通话原文进上下文的后台标识（[通话中·你说的话] 等）只给模型看：
 * 模型会模仿历史通话回复、把标识写进新回复，朗读/字幕/聊天显示
 * 都必须整段去掉，绝不能念出「通话中你说的话」。含她口述的
 * 「[通话中]你说的话」变体。
 */
fun stripVoiceCallMarkers(text: String): String =
    text.replace(VOICE_CALL_MARKER_REGEX, "").replace(Regex(" {2,}"), " ")

private val VOICE_CALL_MARKER_REGEX = Regex(
    """[\[【]\s*通话中\s*(?:·\s*(?:她说的话|你说的话)\s*)?[\]】]\s*(?:(?:她说的话|你说的话)(?![\u4e00-\u9fff])\s*)?"""
)

private val EMOTION_TAG_REGEX = Regex(
    // 白名单标签可组合出现，如 [softly, smiling] / [happy and excited]
    "\\[\\s*(?:" + listOf(
        // 基础情绪
        "happy", "happily", "excited", "softly", "whispers", "whisper", "angry",
        "annoyed", "sad", "sorrowful", "teasing", "playfully", "serious",
        "curious", "calm", "nervous", "frustrated", "worried", "tired",
        "resigned tone", "cheerfully", "flatly", "deadpan", "quietly", "upset",
        // 身体反应
        "laughs", "laugh", "laughs softly", "light chuckle", "big laugh",
        "sighs", "sigh", "sigh of relief", "gasps", "gulps", "clears throat",
        "coughing", "exhales", "inhales", "yawns",
        // 节奏控制
        "pause", "pauses", "hesitates", "stammers", "rushed", "drawn out",
        "slowly", "beginning to speak", "interrupting",
        // 旧简版清单里出现过的
        "affectionate", "surprised", "embarrassed", "sleepy",
        // 模型爱写的变体（#192 白名单没覆盖，挂断后漏剥的根源之一）
        "whispering", "soft", "gentle", "gently", "warmly", "tenderly",
        "lovingly", "affectionately", "fondly", "sweetly", "shyly",
        "smiling", "smile", "chuckling", "chuckle", "laughing",
        "sighing", "breathing", "breathes", "relieved", "relief",
        "excitedly", "sadly", "angrily", "nervously", "calmly",
        "teasingly", "seriously", "curiously", "worriedly", "tiredly",
        "sleepily", "yawning", "gasping", "gulping", "exhaling",
        "inhaling", "clearing throat", "hesitating", "stammering",
        "pausing", "paused", "drawn-out", "slow", "rushedly",
        "annoyedly", "frustratedly", "upsetly", "resigned",
    ).joinToString("|") { Regex.escape(it) } +
        ")(?:\\s*(?:,|and)\\s*(?:" + listOf(
            "happy", "softly", "whispers", "whispering", "smiling",
            "laughs", "laughs softly", "sighs", "pauses", "calm",
            "excited", "teasing", "playfully", "gently", "warmly",
        ).joinToString("|") { Regex.escape(it) } + "))*\\s*\\] ?",
    RegexOption.IGNORE_CASE,
)

/**
 * 通话 TTS 朗读前过滤：markdown 语法全部剥离，只留纯正文。
 *
 * Eli 的 thinking 常用 markdown 代码块（```thinking ... ```）写在正文 Text 里，
 * 直接喂 TTS 会把代码块内容和标记一起念出来。这里在 speakStreaming 前过滤：
 * - 代码块（``` / ~~~ 围栏，含 thinking 等语言标记）整块丢弃
 * - <think>/<thinking>/<reasoning> 标签段整段丢弃
 * - 标题 #、引用 >、列表 - / * / + 与 1.、任务列表 - [ ]、分隔线 ---、表格 | 与对齐行
 * - 加粗 ** / __、斜体 * / _、删除线 ~~、行内代码 `...`（内容整段不播）、4 空格缩进代码块整行不播
 * - 链接 [文字](url) 只留文字；图片 ![alt](url) 整段丢弃；<url> 自动链接丢弃
 * - HTML 标签丢弃保留文字；实体 &amp; 等还原
 *
 * 流式状态机：speakStreaming 是增量 chunk 调用，围栏/标签可能被 chunk 切开，
 * 所以状态跨调用保留，chunk 末尾疑似标记前缀先扣住等下一块拼齐再判断。
 * 新一轮回复（generation 变化）或挂断时 reset()。
 *
 * 情绪标签：通话提示词允许 AI 在回复里加 ElevenLabs v4 情绪标签
 * （[happy]、[whisper]、[laughs] 等英文方括号标签）。
 * [keepEmotionTags]=true（朗读）时原样保留送 TTS，由 ElevenLabs 演出来；
 * false（字幕显示）时整段去掉，她只看到正文。
 * 后面紧跟 ( 的是 markdown 链接文字，不当情绪标签。
 */
class SpeechTextFilter(private val keepEmotionTags: Boolean = false) {

    private enum class Mode { NORMAL, CODE_BLOCK, INLINE_CODE, THINK_TAG, LINK_URL, IMAGE_ALT, IMAGE_URL, HTML_TAG }

    private var mode = Mode.NORMAL
    private var fenceChar = '`' // 当前代码块围栏字符 ` 或 ~
    private var atLineStart = true
    private var lineStartSpaces = 0
    private var pending = "" // chunk 末尾扣住的疑似标记前缀
    private var inlineTicks = 1 // 行内代码开头的反引号个数，闭合需同个数

    fun reset() {
        mode = Mode.NORMAL
        fenceChar = '`'
        inlineTicks = 1
        atLineStart = true
        lineStartSpaces = 0
        pending = ""
    }

    /** 喂入增量文本，返回可朗读的纯正文（可能为空，如整块是 thinking）。 */
    fun feed(chunk: String): String {
        val text = pending + chunk
        pending = ""
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val rest = text.substring(i)
            // chunk 末尾是某个标记的前缀：扣住等下一块，避免围栏/标签被切开漏过滤
            if (isMarkerPrefix(rest)) {
                pending = rest
                break
            }
            when (mode) {
                Mode.CODE_BLOCK -> {
                    // 只认行首同字符围栏为结束，其余整行丢弃
                    if (atLineStart && rest.startsWith(fenceChar.toString().repeat(3))) {
                        i += skipToNextLine(text, i)
                        mode = Mode.NORMAL
                        atLineStart = true
                        lineStartSpaces = 0
                    } else {
                        if (text[i] == '\n') atLineStart = true else if (text[i] != ' ') atLineStart = false
                        i++
                    }
                }
                Mode.INLINE_CODE -> {
                    // 行内代码内容全部不播，同个数反引号闭合；换行也强制结束防吞正文
                    if (rest.startsWith("`".repeat(inlineTicks))) {
                        i += inlineTicks
                        mode = Mode.NORMAL
                    } else if (text[i] == '\n') {
                        out.append('\n')
                        atLineStart = true
                        lineStartSpaces = 0
                        mode = Mode.NORMAL
                        i++
                    } else i++
                }
                Mode.THINK_TAG -> {
                    val close = THINK_CLOSE.firstOrNull { rest.startsWith(it, ignoreCase = true) }
                    if (close != null) {
                        i += close.length
                        mode = Mode.NORMAL
                    } else {
                        if (text[i] == '\n') { atLineStart = true; lineStartSpaces = 0 }
                        i++
                    }
                }
                Mode.LINK_URL, Mode.IMAGE_URL -> {
                    if (text[i] == ')') mode = Mode.NORMAL
                    i++
                }
                Mode.IMAGE_ALT -> {
                    if (rest.startsWith("](")) {
                        i += 2
                        mode = Mode.IMAGE_URL
                    } else i++
                }
                Mode.HTML_TAG -> {
                    if (text[i] == '>') mode = Mode.NORMAL
                    i++
                }
                Mode.NORMAL -> i += consumeNormal(text, i, out)
            }
        }
        return out.toString()
    }

    /** 回复结束时调用：释放扣住的尾巴（若不在代码块/thinking 内）。 */
    fun flush(): String {
        val tail = pending
        pending = ""
        if (tail.isEmpty() || mode != Mode.NORMAL) return ""
        // 扣住的尾巴都是标记残片（``、<thi、&am、- [ 等）不念；
        // 只有纯数字例外：行首数字可能只是普通数字（如回复就一个「3」），要念出来
        return if (tail.all { it.isDigit() }) tail else ""
    }

    /** NORMAL 模式消费一个单元，返回前进字符数。 */
    private fun consumeNormal(text: String, start: Int, out: StringBuilder): Int {
        val rest = text.substring(start)
        val ch = text[start]

        if (ch == '\n') {
            out.append('\n')
            atLineStart = true
            lineStartSpaces = 0
            return 1
        }
        if (atLineStart && ch == ' ') {
            lineStartSpaces++
            if (lineStartSpaces >= 4) {
                // 4 空格缩进代码块：整行不播
                atLineStart = true
                lineStartSpaces = 0
                return skipToNextLine(text, start)
            }
            return 1 // 行首缩进不念
        }

        // 代码块围栏（行首 ``` 或 ~~~，可带语言名如 thinking）
        if (atLineStart && (rest.startsWith("```") || rest.startsWith("~~~"))) {
            fenceChar = ch
            mode = Mode.CODE_BLOCK
            // skipToNextLine 已吃掉换行，下一行是新行首；这里若置 false，
            // 空代码块（开围栏下一行就是闭围栏）认不出闭围栏，会把后面正文全吞掉
            atLineStart = true
            lineStartSpaces = 0
            return skipToNextLine(text, start)
        }
        // thinking 标签段
        val thinkOpen = THINK_OPEN.firstOrNull { rest.startsWith(it, ignoreCase = true) }
        if (thinkOpen != null) {
            mode = Mode.THINK_TAG
            atLineStart = false
            return thinkOpen.length
        }
        // 行首 markdown 结构标记
        if (atLineStart) {
            when {
                ch == '#' -> { // 标题：去掉 # 与空格，正文保留
                    var n = 0
                    while (start + n < text.length && text[start + n] == '#') n++
                    if (start + n < text.length && text[start + n] == ' ') n++
                    atLineStart = false
                    return n
                }
                ch == '>' -> { // 引用
                    atLineStart = false
                    return if (rest.startsWith("> ")) 2 else 1
                }
                rest.startsWith("- [ ] ") || rest.startsWith("- [x] ") || rest.startsWith("- [X] ") -> {
                    atLineStart = false
                    return 6
                }
                (ch == '-' || ch == '*' || ch == '+') &&
                    start + 1 < text.length && text[start + 1] == ' ' -> { // 无序列表
                    atLineStart = false
                    return 2
                }
                ch.isDigit() -> { // 有序列表 1. / 1)
                    var n = 0
                    while (start + n < text.length && text[start + n].isDigit()) n++
                    if (start + n + 1 < text.length &&
                        (text[start + n] == '.' || text[start + n] == ')') &&
                        text[start + n + 1] == ' '
                    ) {
                        atLineStart = false
                        return n + 2
                    }
                }
                isHorizontalRule(rest) || isTableAlignRow(rest) -> {
                    return skipToNextLine(text, start) // 分隔线/表格对齐行整行丢弃
                }
            }
        }

        // 图片整段丢弃；链接只留文字
        if (rest.startsWith("![")) {
            mode = Mode.IMAGE_ALT
            atLineStart = false
            return 2
        }
        if (ch == '[') {
            atLineStart = false
            // 通话上下文标识 [通话中·你说的话]：模型模仿历史写出来时
            // 朗读和字幕都整段去掉，绝不念「通话中你说的话」
            val marker = VOICE_CALL_MARKER.find(rest)
            if (marker != null) return marker.value.length
            // ElevenLabs 情绪标签 [happy]：朗读保留送 TTS，字幕整段去掉；
            // 后面紧跟 ( 的是链接文字，走下面链接逻辑不当标签
            val tag = EMOTION_TAG.find(rest)
            if (tag != null && rest.getOrNull(tag.value.length) != '(') {
                if (keepEmotionTags) {
                    out.append(tag.value)
                    return tag.value.length
                }
                // 字幕去掉标签时连后面一个空格一起去掉，不留空缺
                return tag.value.length +
                    if (rest.getOrNull(tag.value.length) == ' ') 1 else 0
            }
            return 1 // 链接文字照常输出，](url) 在下面处理
        }
        if (rest.startsWith("](")) {
            mode = Mode.LINK_URL
            return 2
        }
        if (ch == ']') return 1
        // 自动链接 <https://...> 整段丢弃；普通 HTML 标签丢标签留文字
        if (ch == '<') {
            // 只有 <字母、</字母、<! 才当标签/自动链接丢到 > 为止；
            // <3、a < b 这类不是标签，只丢这个 < 本身，后面的字照常念，
            // 否则没有 > 时会把整段后文都吞掉
            val next = text.getOrNull(start + 1)
            if (next != null && (next.isLetter() || next == '/' || next == '!')) {
                mode = Mode.HTML_TAG
            }
            atLineStart = false
            return 1
        }
        // HTML 实体还原
        if (ch == '&') {
            val entity = ENTITIES.entries.firstOrNull { rest.startsWith(it.key) }
            if (entity != null) {
                out.append(entity.value)
                atLineStart = false
                return entity.key.length
            }
        }
        // 行内标记：** __ ~~ * _ ` 全部剥离（行内代码保留内容）
        if (rest.startsWith("**") || rest.startsWith("__") || rest.startsWith("~~")) return 2
        if (ch == '`') {
            // 行内代码：内容全部不播（`` 双反引号同理）
            inlineTicks = if (rest.startsWith("``")) 2 else 1
            mode = Mode.INLINE_CODE
            atLineStart = false
            return inlineTicks
        }
        if (ch == '*' || ch == '_' || ch == '~') return 1
        // 表格竖线不念
        if (ch == '|') return 1

        out.append(ch)
        atLineStart = false
        return 1
    }

    private fun skipToNextLine(text: String, start: Int): Int {
        val nl = text.indexOf('\n', start)
        return if (nl == -1) text.length - start else nl - start + 1
    }

    private fun isHorizontalRule(rest: String): Boolean {
        val line = rest.substringBefore('\n').trim()
        return line.length >= 3 && line.all { it == '-' || it == '*' || it == '_' || it == ' ' } &&
            line.count { it != ' ' } >= 3
    }

    private fun isTableAlignRow(rest: String): Boolean {
        val line = rest.substringBefore('\n').trim()
        return line.contains('|') && line.all { it in "|-: " } && line.contains('-')
    }

    /** rest 是否是某个标记的未完前缀（且已到 chunk 末尾）。 */
    private fun isMarkerPrefix(rest: String): Boolean {
        // 通话标识被 chunk 切开（[通话 | 中·你说的话]）：扣住拼齐再整段去掉，
        // 否则前半截会被念出来。rest 已是完整标识时不扣，consumeNormal 直接吃掉。
        if (mode == Mode.NORMAL && rest.length < 16 &&
            CALL_MARKERS.any { it.length > rest.length && it.startsWith(rest) }
        ) return true
        // 情绪标签被 chunk 切开（[hap | py]）：扣住拼齐再判断，
        // 否则 [ 会先被当链接括号丢掉、happy 被念/显示出来
        if (mode == Mode.NORMAL && EMOTION_TAG_PREFIX.matches(rest)) return true
        if (rest.length > 12) return false
        val markers = when (mode) {
            Mode.NORMAL -> NORMAL_MARKERS
            Mode.THINK_TAG -> THINK_CLOSE
            Mode.CODE_BLOCK -> listOf("```", "~~~")
            Mode.INLINE_CODE -> listOf("``")
            else -> return false
        }
        if (markers.any { it.length > rest.length && it.startsWith(rest, ignoreCase = true) }) {
            return true
        }
        if (mode != Mode.NORMAL) return false
        // HTML 实体被 chunk 切开（&am | p;）先扣住，拼齐再还原
        if (ENTITIES.keys.any { it.length > rest.length && it.startsWith(rest) }) return true
        if (!atLineStart) return false
        // 行首结构标记被 chunk 切开时先扣住，否则标记会漏进朗读：
        // 标题 #、列表 - / +、任务列表 - [ ]、引用 >、有序列表 1 / 1. / 1)
        return rest.all { it == '#' } ||
            rest.all { it.isDigit() } ||
            (rest.length >= 2 && rest.dropLast(1).all { it.isDigit() } &&
                (rest.last() == '.' || rest.last() == ')')) ||
            rest in LINE_START_PREFIXES
    }

    private companion object {
        val THINK_OPEN = listOf("<think>", "<thinking>", "<reasoning>", "<thought>")
        val THINK_CLOSE = listOf("</think>", "</thinking>", "</reasoning>", "</thought>")
        val NORMAL_MARKERS = THINK_OPEN + listOf("```", "~~~", "![", "](", "**", "__", "~~")
        val LINE_START_PREFIXES = setOf("-", "- ", "- [", "- [ ", "- [ ]", "- [x]", "- [X]", "+", ">")
        // 通话上下文标识（含变体）：朗读/字幕整段去掉
        val CALL_MARKERS = listOf(
            "[通话中·她说的话] ", "[通话中·你说的话] ",
            "[通话中·她说的话]", "[通话中·你说的话]",
            "[通话中]她说的话", "[通话中]你说的话",
            "[通话中] 她说的话", "[通话中] 你说的话",
            "[通话中] ", "[通话中]",
            "【通话中·她说的话】", "【通话中·你说的话】",
            "【通话中】她说的话", "【通话中】你说的话", "【通话中】",
        )
        val VOICE_CALL_MARKER = Regex(
            "^[\\[【]\\s*通话中\\s*(?:·\\s*(?:她说的话|你说的话)\\s*)?[\\]】]\\s*" +
                "(?:(?:她说的话|你说的话)(?![\\u4e00-\\u9fff])\\s*)?"
        )
        // ElevenLabs 情绪标签：英文方括号，如 [happy] [whisper] [clears throat]
        val EMOTION_TAG = Regex("^\\[[A-Za-z][A-Za-z '\\-]{0,30}\\]")
        // 未闭合的情绪标签前缀（chunk 末尾），如 [hap
        val EMOTION_TAG_PREFIX = Regex("^\\[[A-Za-z][A-Za-z '\\-]{0,30}$")
        val ENTITIES = mapOf(
            "&amp;" to "&", "&lt;" to "<", "&gt;" to ">",
            "&quot;" to "\"", "&#39;" to "'", "&apos;" to "'", "&nbsp;" to " "
        )
    }
}
