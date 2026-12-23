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
 *   推送只推她的动向（打开/切换软件、在哪个窗口打字或聊天、谁发来通知），
 *   不推屏幕显示的内容（聊天原文、打字内容、通知正文一律不进推送）；
 *   动向排队逐条带入，一轮只带一条，不一下子全发，静默拼进系统提示，她看不见。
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
    private const val INJECT_WINDOW_MS = 15 * 60_000L  // 动向队列只留最近 15 分钟，过期作废免得越排越旧
    private const val INJECT_QUEUE_MAX = 12       // 队列最多攒几条动向，超了丢最旧的，只推近况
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

    private fun oneLine(s: String, max: Int = 24): String =
        s.replace(Regex("\\s+"), " ").trim().take(max)

    /**
     * 把一条记录压成「她的动向」一句话，只说她在干什么、在哪、谁来找她，
     * 绝不带显示内容：聊天原文/打字内容/通知正文都不出现。
     * 后端（心潮）单独走桥，不进动向队列，返回 null。
     */
    fun movementOnlyText(record: Record): String? {
        val app = oneLine(record.app).ifBlank { "手机" }
        val title = oneLine(record.title)
        val where = if (title.isNotBlank() && title != app) "$app「$title」窗口" else app
        return when (record.category) {
            Category.BACKEND -> null
            Category.APP_SWITCH -> when {
                record.text == "回到了橘瓣" -> "她刚切回橘瓣"
                record.text == "回到了系统桌面" -> "她刚回系统桌面"
                record.text.startsWith("在") && title.isNotBlank() ->
                    "她在${app}打开「$title」窗口"
                record.text.startsWith("切换到") -> "她刚切换到$where"
                else -> "她刚打开$where"
            }
            // 打字只说在打字，不带打了什么；快照/识字等显示内容只说在聊天
            Category.CHAT ->
                if (record.text.startsWith("她打字")) "她在${where}打字" else "她在${where}聊天"
            // 通知只说谁发来，不带通知正文
            Category.NOTIFICATION ->
                if (title.isNotBlank() && title != app) "「$title」发来${app}通知"
                else "${app}来了新通知"
        }
    }

    /** 队列里的一条：原记录 + 压好的动向 + 同毫秒记录中的序号（游标定位用）。 */
    internal data class QueuedMovement(
        val record: Record,
        val movement: String,
        val sameMsOrdinal: Int,
    )

    /**
     * 从待推送记录里按顺序排队：跳过后端/切回橘瓣前的聊天/过期记录，
     * 连续相同的动向只留一条（整屏快照每行都映射成「在聊天」，不能刷屏排队），
     * 队列超长丢最旧的。返回队列与「可安全越过的记录位置」——
     * 被跳过/合并/丢弃的记录都算已处理，游标可以推进到那里。
     */
    internal fun buildMovementQueue(
        eligible: List<Pair<Record, Int>>,
        chatCutoffMs: Long,
        nowMs: Long,
    ): Pair<List<QueuedMovement>, Pair<Record, Int>?> {
        val queue = mutableListOf<QueuedMovement>()
        var consumedThrough: Pair<Record, Int>? = null
        for ((record, ordinal) in eligible) {
            val movement = when {
                record.atMs < nowMs - INJECT_WINDOW_MS -> null
                record.category == Category.CHAT && record.atMs <= chatCutoffMs -> null
                else -> movementOnlyText(record)
            }
            if (movement == null || queue.lastOrNull()?.movement == movement) {
                // 跳过/合并掉的记录：若它排在队首动向之前或紧跟其后，游标可越过；
                // 队里已有别的动向时不能越过后面的记录，免得把排队中的动向吃掉
                if (queue.size <= 1) consumedThrough = record to ordinal
                continue
            }
            queue.add(QueuedMovement(record, movement, ordinal))
        }
        // 队列太长丢最旧的：被丢的动向也算已处理，游标推进到第一条保留动向之前
        while (queue.size > INJECT_QUEUE_MAX) {
            val dropped = queue.removeAt(0)
            consumedThrough = dropped.record to dropped.sameMsOrdinal
        }
        return queue to consumedThrough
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

    // 动向队列游标：已推送到哪条记录。格式「毫秒|同毫秒内已推送条数」，
    // 同一毫秒落盘多条时逐条推不丢不重；旧版纯毫秒水位视为该毫秒全部已推。
    private fun readCursor(): Pair<Long, Int> = try {
        val raw = appContext?.let { File(it.filesDir, WATERMARK_FILE).readText().trim() }.orEmpty()
        val parts = raw.split("|")
        val at = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val count = parts.getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
        at to count
    } catch (_: Exception) { 0L to Int.MAX_VALUE }

    private fun writeCursor(record: Record, sameMsOrdinal: Int) {
        try {
            appContext?.let {
                File(it.filesDir, WATERMARK_FILE)
                    .writeText("${record.atMs}|$sameMsOrdinal")
            }
        } catch (_: Exception) {}
    }

    /** 读全部记录并标上同毫秒序号（文件顺序即落盘顺序）。 */
    private fun readRecordsWithOrdinal(): List<Pair<Record, Int>> {
        val f = file() ?: return emptyList()
        if (!f.exists()) return emptyList()
        return try {
            val counts = mutableMapOf<Long, Int>()
            f.readLines().mapNotNull { line ->
                try {
                    val o = JSONObject(line)
                    val record = Record(
                        atMs = o.optLong("at"),
                        category = runCatching { Category.valueOf(o.optString("cat")) }
                            .getOrDefault(Category.CHAT),
                        app = o.optString("app"),
                        title = o.optString("title"),
                        text = o.optString("text"),
                    )
                    val ordinal = (counts[record.atMs] ?: 0) + 1
                    counts[record.atMs] = ordinal
                    record to ordinal
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 被动线推送块：动向排队，一轮只推一条，只推她在干什么，
     * 不推聊天原文/打字内容/通知正文等显示内容；其余动向留在队列里，
     * 下一轮再逐条带入，绝不一下子全发。没有待推时返回空串。
     * advanceWatermark=false 是窥视（响铃决策这类可能作废的轮次）：
     * 只看队首一条不消费，正式轮次再推，不会丢也不会重复消费队列。
     */
    fun injectionBlock(advanceWatermark: Boolean = true): String = synchronized(lock) {
        // 整段持锁：聊天与主动消息并发调用时游标只推进一次，同一条不重复推
        val now = System.currentTimeMillis()
        val (cursorAt, cursorCount) = readCursor()
        val eligible = readRecordsWithOrdinal().filter { (record, ordinal) ->
            record.atMs > cursorAt || (record.atMs == cursorAt && ordinal > cursorCount)
        }
        if (eligible.isEmpty()) return@synchronized ""
        val (queue, consumedThrough) = buildMovementQueue(eligible, chatCutoffMs(), now)
        val head = queue.firstOrNull()
        if (advanceWatermark) {
            // 游标只推进到本次真正处理完的位置：队首一条（及它之前/紧跟的
            // 跳过、合并记录），队列里剩下的原地等下一轮
            val through = when {
                head == null -> consumedThrough
                consumedThrough != null &&
                    (consumedThrough.first.atMs > head.record.atMs ||
                        (consumedThrough.first.atMs == head.record.atMs &&
                            consumedThrough.second > head.sameMsOrdinal)) -> consumedThrough
                else -> head.record to head.sameMsOrdinal
            }
            through?.let { (record, ordinal) -> writeCursor(record, ordinal) }
        }
        if (head == null) return@synchronized ""
        "\n\n[她的动向·静默带入] ${timeText(head.record.atMs)} ${head.movement}。" +
            "心里有数即可，不要复述，不要猜具体内容。"
    }

    /**
     * 激进模式推送：和普通注入共用同一条动向队列，一次只推一条动向，
     * 不带显示内容、不提示查细节；队列为空时用设备事件的一条动向兜底
     * （亮屏/锁屏/切应用，同样只有一条）。
     */
    fun aggressiveSummaryBlock(fallbackFlow: String, realtimeQueryAvailable: Boolean): String {
        val block = injectionBlock()
        if (block.isNotBlank()) {
            return block + "没什么好说的就回复 [PASS]。"
        }
        val flow = oneLine(fallbackFlow.removeSuffix("。"), max = 60)
        if (flow.isBlank()) return ""
        return "\n\n[她的动向·静默带入] 她刚$flow。" +
            "心里有数即可，不要复述，不要猜具体内容；没什么好说的就回复 [PASS]。"
    }
}
