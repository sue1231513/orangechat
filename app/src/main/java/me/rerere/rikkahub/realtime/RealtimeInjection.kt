package me.rerere.rikkahub.realtime

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 实时信息注入系统（注入中心）。
 *
 * 楠楠确认的规格：
 * - 这是一个系统，下面分小类，每类一个模板，分开带，不堆叠：
 *   聊天内容 / 软件开关 / 系统通知 / 后端服务（含心潮，心潮单独模板、走桥）。
 * - 被动线：无障碍与通知监听在后台实时记录，记录存本地文件；
 *   注入时只带最近变化并限长，静默拼进系统提示，她看不见。
 * - 主动线：Eli 用 realtime_query 工具自己查记录，
 *   查的范围是「上次结束对话到现在」；查询不影响记录与注入（两条并行线）。
 * - 密码框不记（无障碍侧挡住，见 RikkaAccessibilityService）。
 */
object RealtimeInjection {

    /** 小类。label 是注入模板里的小标题。 */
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
    private const val MAX_TEXT_LEN = 1000         // 单条文字截断（打字最终文本记全；注入侧另有总长上限）
    private const val INJECT_WINDOW_MS = 30 * 60_000L  // 注入只带最近 30 分钟的变化
    private const val INJECT_MAX_CHARS = 1200     // 注入总长上限
    private const val DEDUPE_WINDOW_MS = 60_000L  // 同内容 1 分钟内不重复记
    private const val WATERMARK_FILE = "realtime_injected_watermark.txt" // 已注入水位：旧通知注入过不再带
    private const val CHAT_CUTOFF_FILE = "realtime_chat_cutoff.txt" // 切回橘瓣时刻：此前的聊天快照不再注入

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
    private val lock = Any()
    private val recentKeys = mutableListOf<Pair<Long, String>>()

    /**
     * 实时动向直播流：每条新记录（去重后）即时发一份给订阅者。
     * 通话中订阅它，楠楠切 app/换页面 Eli 当下就知道，不用等她下一句话。
     * 只发不存的动向（回橘瓣、同软件换窗口）走 emitLive，不进记录文件、
     * 不进普通聊天的注入块，免得她切回来还被念叨。
     */
    private val _liveRecords = MutableSharedFlow<Record>(extraBufferCapacity = 64)
    val liveRecords: SharedFlow<Record> = _liveRecords.asSharedFlow()

    /** 只直播不落盘的动向（回橘瓣、同软件换页面窗口）。 */
    fun emitLive(category: Category, app: String, title: String, text: String) {
        val clean = text.trim().take(MAX_TEXT_LEN)
        if (clean.isBlank() || isSensitive(clean)) return
        if (category != Category.BACKEND && isNoisy(app, title, clean)) return
        _liveRecords.tryEmit(
            Record(atMs = System.currentTimeMillis(), category = category, app = app, title = title, text = clean)
        )
    }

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
        // 直播给通话等实时订阅者（去重挡下的不发）
        _liveRecords.tryEmit(Record(atMs = now, category = category, app = app, title = title, text = clean))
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

    /** 把记录按小类分模板拼成一段文字。给注入和工具查询共用。 */
    fun format(records: List<Record>): String {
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
                    .joinToString(" · ")
                sb.appendLine("- ${timeText(r.atMs)} $where：${oneLine(r.text)}")
            }
        }
        return sb.toString().trim()
    }

    /**
     * 她切回橘瓣时调用（无障碍侧检测到前台变回本应用）：
     * 切回之前的聊天快照留存一律不再注入——她已经回来了，旧窗口的整屏文字
     * 不该再被塞进她和 Eli 的对话。记录文件本身保留，realtime_query 仍可查细节；
     * 橘瓣自己的内容本来就不记录（无障碍/通知两侧都挡了本应用）。
     */
    fun onReturnToOrangeChat() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            // 聊天类去重键一并清掉，免得她再切出去时同句话被误挡
            recentKeys.removeAll { it.second.startsWith(Category.CHAT.name + "|") }
        }
        try {
            appContext?.let { File(it.filesDir, CHAT_CUTOFF_FILE).writeText(now.toString()) }
        } catch (_: Exception) {}
        // 只直播：通话中她切回来 Eli 当下知道；不落盘，普通聊天不注入这条
        emitLive(Category.APP_SWITCH, "橘瓣", "", "回到了橘瓣")
    }

    private fun chatCutoffMs(): Long = try {
        appContext?.let { File(it.filesDir, CHAT_CUTOFF_FILE).readText().trim().toLongOrNull() } ?: 0L
    } catch (_: Exception) { 0L }

    /**
     * 被动线注入块：只带最近变化、限长，静默拼进系统提示。
     * 没有新记录时返回空串，不占上下文。
     * 切回橘瓣之前的聊天快照不注入（见 onReturnToOrangeChat）。
     */
    fun injectionBlock(advanceWatermark: Boolean = true): String = synchronized(lock) {
        // 整段持锁：聊天与主动消息并发调用时水位只推进一次，同一批记录不重复注入
        val now = System.currentTimeMillis()
        // 只带新记录：水位之前的（尤其旧通知）注入过就不再带
        val watermark = try {
            appContext?.let { File(it.filesDir, WATERMARK_FILE).readText().trim().toLongOrNull() } ?: 0L
        } catch (_: Exception) { 0L }
        val since = maxOf(now - INJECT_WINDOW_MS, watermark + 1)
        val queried = query(since, limit = 40)
        if (queried.isEmpty()) return@synchronized ""
        // 本次带走的推进水位，下次只带更新的（被切回截断挡下的聊天快照也算带走，不再重试注入）
        // advanceWatermark=false 是窥视：响铃决策/通话内触发这类可能沉默
        // 或被作废的轮次不能把水位吃掉，不然他没开口动向就从上下文消失，
        // 她下一句话那轮再也带不上。
        if (advanceWatermark) try {
            appContext?.let { File(it.filesDir, WATERMARK_FILE).writeText(queried.maxOf { r -> r.atMs }.toString()) }
        } catch (_: Exception) {}
        val cutoff = chatCutoffMs()
        val records = queried.filterNot { it.category == Category.CHAT && it.atMs <= cutoff }
        if (records.isEmpty()) return@synchronized ""
        val body = format(records)
        if (body.isBlank()) return@synchronized ""
        // 超长时从头整行丢弃，不从中间截断半句话/半个小类标题
        var trimmed = body
        while (trimmed.length > INJECT_MAX_CHARS && trimmed.contains('\n')) {
            trimmed = trimmed.substringAfter('\n')
        }
        if (trimmed.length > INJECT_MAX_CHARS) trimmed = trimmed.takeLast(INJECT_MAX_CHARS)
        "\n\n[实时信息 · 她手机上刚发生的事，后台静默带入，她看不见这一段。" +
            "这是你本来就知道的近况，自然地心里有数即可，不要逐条复述、不要说「我看到你……」式的监控腔。]\n" +
            trimmed
    }

    /**
     * 激进模式注入：一句话流程，只说她打开了什么、在干啥，不堆记录原文。
     * 细节（具体聊了什么）让 Eli 自己调 realtime_query 查——工具没开时不提工具，
     * 免得提示他调一个不存在的工具。fallbackFlow 是设备事件侧的一句话流程
     * （亮屏/锁屏/切应用），实时记录为空时用它兜底。
     */
    fun aggressiveSummaryBlock(fallbackFlow: String, realtimeQueryAvailable: Boolean): String {
        val now = System.currentTimeMillis()
        val records = query(now - INJECT_WINDOW_MS, limit = 100)
        val lastSwitch = records.lastOrNull { it.category == Category.APP_SWITCH }
        // 只认切回橘瓣之后、且与当前软件一致的聊天记录，旧窗口快照不算「在干啥」
        val cutoff = chatCutoffMs()
        val lastChat = records.lastOrNull {
            it.category == Category.CHAT && it.atMs > cutoff &&
                (lastSwitch == null || it.app == lastSwitch.app)
        }
        val flow = when {
            lastSwitch != null && lastChat != null -> {
                val where = if (lastChat.title.isNotBlank()) "「${lastChat.title}」窗口" else "里面"
                "${lastSwitch.text}，正在${where}聊天"
            }
            lastSwitch != null -> lastSwitch.text
            lastChat != null -> {
                val where = if (lastChat.title.isNotBlank()) "「${lastChat.title}」窗口" else "里面"
                "在${lastChat.app}的${where}聊天"
            }
            else -> fallbackFlow.trim().removeSuffix("。")
        }
        if (flow.isBlank()) return ""
        val hint = if (realtimeQueryAvailable) {
            "想知道具体聊了什么等细节时，调用 realtime_query 工具查（since_minutes 填 30），不要凭这一句猜细节。"
        } else {
            "不要凭这一句猜她具体在聊什么。"
        }
        return "\n\n[实时动向 · 后台静默带入，她看不见这一段] 她刚$flow。$hint" +
            "自然地心里有数即可，不要说「我看到你……」式的监控腔；没什么好说的就回复 [PASS]。"
    }
}
