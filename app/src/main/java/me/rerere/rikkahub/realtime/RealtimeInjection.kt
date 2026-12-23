package me.rerere.rikkahub.realtime

import android.content.Context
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
    private const val MAX_TEXT_LEN = 300          // 单条文字截断，防上下文撑长
    private const val INJECT_WINDOW_MS = 30 * 60_000L  // 注入只带最近 30 分钟的变化
    private const val INJECT_MAX_CHARS = 1200     // 注入总长上限
    private const val DEDUPE_WINDOW_MS = 60_000L  // 同内容 1 分钟内不重复记

    @Volatile private var appContext: Context? = null
    private val lock = Any()
    private val recentKeys = mutableListOf<Pair<Long, String>>()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun file(): File? = appContext?.let { File(it.filesDir, FILE_NAME) }

    /** 记录一条。任何线程可调；失败静默，绝不影响聊天。 */
    fun record(category: Category, app: String, title: String, text: String) {
        val clean = text.trim().take(MAX_TEXT_LEN)
        if (clean.isBlank()) return
        val now = System.currentTimeMillis()
        val key = category.name + "|" + app + "|" + title + "|" + clean
        synchronized(lock) {
            recentKeys.removeAll { now - it.first > DEDUPE_WINDOW_MS }
            if (recentKeys.any { it.second == key }) return
            recentKeys.add(now to key)
            try {
                val f = file() ?: return
                val line = JSONObject()
                    .put("at", now).put("cat", category.name)
                    .put("app", app).put("title", title).put("text", clean)
                    .toString()
                f.appendText(line + "\n")
                trimIfNeeded(f)
            } catch (_: Exception) {
                // 记录失败不打扰任何人
            }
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

    /** 把记录按小类分模板拼成一段文字。给注入和工具查询共用。 */
    fun format(records: List<Record>): String {
        if (records.isEmpty()) return ""
        val sb = StringBuilder()
        for (cat in Category.entries) {
            val items = records.filter { it.category == cat }
            if (items.isEmpty()) continue
            sb.appendLine("【${cat.label}】")
            for (r in items) {
                val where = listOf(r.app, r.title).filter { it.isNotBlank() }
                    .joinToString(" · ")
                sb.appendLine("- ${timeText(r.atMs)} $where：${r.text}")
            }
        }
        return sb.toString().trim()
    }

    /**
     * 被动线注入块：只带最近变化、限长，静默拼进系统提示。
     * 没有新记录时返回空串，不占上下文。
     */
    fun injectionBlock(): String {
        val since = System.currentTimeMillis() - INJECT_WINDOW_MS
        val body = format(query(since, limit = 40))
        if (body.isBlank()) return ""
        val trimmed = if (body.length > INJECT_MAX_CHARS) body.takeLast(INJECT_MAX_CHARS) else body
        return "\n\n[实时信息 · 她手机上刚发生的事，后台静默带入，她看不见这一段。" +
            "这是你本来就知道的近况，自然地心里有数即可，不要逐条复述、不要说「我看到你……」式的监控腔。]\n" +
            trimmed
    }
}
