package me.rerere.rikkahub.realtime

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 实时记录 + 激进模式动向触发源。
 *
 * 楠楠 2026-12-24 纠正的区分（#192 误把范围扩到全部）：
 * - 激进模式保留：手机动向实时触发他思考，注入只带简化动向流程
 *   （见 [movementSummary]，不带聊天原文/通知正文），细节他自己
 *   调 realtime_query 查。记录落盘的同时通知激进模式监听者。
 * - 只有打电话期间取消动向推送/排队注入：通话中不推、不打断他说话，
 *   改成她一分钟没回话时后台静默注入查岗提示、触发他真调
 *   realtime_query（见 VoiceCallService 通话查岗计时）。
 * - 记录分小类：聊天内容 / 软件开关 / 系统通知 / 后端服务（心潮单独走桥，
 *   后端类不触发激进模式）。
 * - 密码框不记（无障碍侧挡住，见 RikkaAccessibilityService）。
 */
object RealtimeInjection {

    /** 小类。label 是查询结果里的小标题。 */
    enum class Category(val label: String) {
        CHAT("聊天内容"),          // 她在别的软件打了什么、对方回了什么
        APP_SWITCH("软件开关"),    // 点开/返回哪些软件
        NOTIFICATION("系统通知"),  // 谁给她发了什么通知，实时
        BACKEND("后端服务"),       // 心潮信号等后端服务的消息
    }

    data class Record(
        val atMs: Long,
        val category: Category,
        val app: String,      // 软件名或包名；后端类填服务名
        val title: String,    // 窗口标题（通常是对方名字/群名），可空
        val text: String,
    )

    private const val FILE_NAME = "realtime_records.jsonl"
    private const val MAX_RECORDS = 2000          // 文件里最多留多少条，超了裁旧的
    private const val MAX_TEXT_LEN = 1000         // 单条文字截断（打字最终文本记全；查询侧另有截断）
    private const val DEDUPE_WINDOW_MS = 60_000L  // 同内容 1 分钟内不重复记

    // 加速器/VPN 类实时变化（延迟、流量、节点）不记不带，太杂
    private val noisyKeywords = listOf("加速器", "vpn", "VPN", "代理", "节点延迟", "实时延迟", "网络加速")
    private fun isNoisy(app: String, title: String, text: String): Boolean {
        val all = app + title
        if (noisyKeywords.any { all.contains(it, ignoreCase = true) }) return true
        // 加速器状态类文字：纯延迟/流量数字变化
        return Regex("""^.*(延迟|ping|流量|已用|剩余).{0,20}\d+\s*(ms|MB|GB|KB).*$""", RegexOption.IGNORE_CASE)
            .matches(text) && noisyKeywords.any { (app + title + text).contains(it, ignoreCase = true) }
    }

    // 敏感内容不记不带：验证码/动态码带数字、连续长卡号。聊天里只提「验证码」三个字不挡。
    private val sensitiveRegex = Regex(
        "(验证码|校验码|动态码|短信码|otp)[^0-9]{0,12}[0-9]{4,8}|[0-9]{4,8}[^0-9]{0,6}(验证码|校验码|动态码)|(?<![0-9])[0-9]{16,19}(?![0-9])",
        RegexOption.IGNORE_CASE
    )
    private fun isSensitive(text: String): Boolean = sensitiveRegex.containsMatchIn(text)

    @Volatile private var appContext: Context? = null

    /**
     * 激进模式监听者：新记录落盘后回调（后端类除外，心潮单独走桥）。
     * 由 DeviceEventAiTriggerService 注册/注销；没开激进模式时为 null，
     * 记录只落盘。回调在记录线程上，监听者自己切协程、防抖、限流。
     */
    @Volatile private var recordListener: ((Record) -> Unit)? = null

    fun setRecordListener(listener: ((Record) -> Unit)?) {
        recordListener = listener
    }

    private val lock = Any()
    private val recentKeys = mutableListOf<Pair<Long, String>>()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun file(): File? = appContext?.let { File(it.filesDir, FILE_NAME) }

    /** 记录一条。任何线程可调；失败静默，绝不影响聊天。 */
    fun record(category: Category, app: String, title: String, text: String) {
        val clean = text.trim().take(MAX_TEXT_LEN)
        if (clean.isBlank() || isSensitive(clean)) return
        if (category != Category.BACKEND && isNoisy(app, title, clean)) return
        val now = System.currentTimeMillis()
        val key = category.name + "|" + app + "|" + title + "|" + clean
        synchronized(lock) {
            recentKeys.removeAll { now - it.first > DEDUPE_WINDOW_MS }
            if (recentKeys.any { it.second == key }) return
            recentKeys.add(now to key)
            try {
                val f = file()
                if (f != null) {
                    val line = JSONObject()
                        .put("at", now).put("cat", category.name)
                        .put("app", app).put("title", title).put("text", clean)
                        .toString()
                    f.appendText(line + "\n")
                    trimIfNeeded(f)
                }
            } catch (_: Exception) {
                // 记录失败不打扰任何人
            }
        }
        // 落盘后通知激进模式（后端类不触发，心潮单独走桥）。
        // 通话中是否丢弃由监听者判断：通话期间不推、不排队。
        if (category != Category.BACKEND) {
            runCatching { recordListener?.invoke(Record(now, category, app, title, clean)) }
        }
    }

    private fun trimIfNeeded(f: File) {
        try {
            if (f.length() < 512 * 1024) return
            val lines = f.readLines().takeLast(MAX_RECORDS)
            f.writeText(lines.joinToString("\n") + "\n")
        } catch (_: Exception) {
        }
    }

    /** 查 [sinceMs, 现在] 的记录，最多 limit 条，时间正序。 */
    fun query(sinceMs: Long, limit: Int = 100): List<Record> {
        val f = file() ?: return emptyList()
        if (!f.exists()) return emptyList()
        return try {
            synchronized(lock) {
                f.readLines().mapNotNull { line ->
                    try {
                        val o = JSONObject(line)
                        val at = o.optLong("at")
                        if (at < sinceMs) null else Record(
                            atMs = at,
                            category = runCatching { Category.valueOf(o.optString("cat")) }
                                .getOrDefault(Category.CHAT),
                            app = o.optString("app"),
                            title = o.optString("title"),
                            text = o.optString("text"),
                        )
                    } catch (_: Exception) {
                        null
                    }
                }.takeLast(limit)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun timeText(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

    /** 把记录按小类分模板拼成一段文字。给 realtime_query 工具查询用。 */
    fun format(records: List<Record>, maxTextChars: Int = MAX_TEXT_LEN): String {
        if (records.isEmpty()) return ""
        val sb = StringBuilder()
        for (cat in Category.entries) {
            val items = records.filter { it.category == cat }
            if (items.isEmpty()) continue
            sb.appendLine("【${cat.label}】")
            for (r in items) {
                // 别的软件的文字进系统提示前压成一行，防换行伪造小类标题/指令行
                fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim()
                val where = listOf(oneLine(r.app), oneLine(r.title)).filter { it.isNotBlank() }
                    .joinToString(" · ").take(40)
                sb.appendLine("- ${timeText(r.atMs)} $where：${oneLine(r.text).take(maxTextChars)}")
            }
        }
        return sb.toString().trim()
    }

    /**
     * 激进模式注入的简化动向流程：一句话量级，只说她在干什么，
     * 不带聊天原文、打字内容、通知正文（细节他自己调 realtime_query 查）。
     * 同一动向去重、最多带最近 3 个变化，整段压到 120 字内，
     * 免得上下文被动向塞长、他思考太久。
     */
    fun movementSummary(records: List<Record>): String {
        fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim()
        val phrases = records.mapNotNull { r ->
            val app = oneLine(r.app).take(24)
            val title = oneLine(r.title).take(24)
            when (r.category) {
                Category.APP_SWITCH -> when {
                    r.text.contains("系统桌面") -> "回到了系统桌面"
                    title.isNotBlank() && app.isNotBlank() ->
                        "在${app}的「${title}」窗口"
                    app.isNotBlank() -> "打开了${app}"
                    else -> null
                }
                Category.CHAT -> when {
                    app.isBlank() -> null
                    title.isNotBlank() -> "在${app}「${title}」窗口聊天"
                    else -> "在${app}聊天"
                }
                Category.NOTIFICATION -> when {
                    title.isNotBlank() && app.isNotBlank() ->
                        "「${title}」发来${app}通知"
                    app.isNotBlank() -> "收到了${app}通知"
                    else -> null
                }
                // 后端服务（心潮）单独走桥，不进激进动向
                Category.BACKEND -> null
            }
        }
        // 去掉连续重复，同一动向只说一次；只带最近 3 个变化
        val deduped = phrases.filterIndexed { i, phrase ->
            i == 0 || phrase != phrases[i - 1]
        }.distinct().takeLast(3)
        if (deduped.isEmpty()) return ""
        return ("她刚" + deduped.joinToString("，") + "。").take(120)
    }

    /**
     * 她切回橘瓣时调用（无障碍侧检测到前台变回本应用）：
     * 清聊天类去重键，免得她再切出去时同句话被误挡。
     */
    fun onReturnToOrangeChat() {
        synchronized(lock) {
            // 聊天类去重键一并清掉，免得她再切出去时同句话被误挡
            recentKeys.removeAll { it.second.startsWith(Category.CHAT.name + "|") }
        }
    }

}
