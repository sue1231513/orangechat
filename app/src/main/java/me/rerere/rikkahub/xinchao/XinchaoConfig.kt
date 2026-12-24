package me.rerere.rikkahub.xinchao

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object XinchaoConfig {
    private const val PREFS_NAME = "xinchao_config"
    private const val DEFAULT_BASE_URL = "http://45.152.65.173:18110"
    const val CONVERSATION_TOKEN = "453ac084dee33b07916a8706a7da4550"
    const val BRIDGE_TOKEN       = "c3e24c5e3415a7b17ac6a1d4df9d1b8ba799b984"
    const val PHONE_TOKEN        = "5e93194001661c7ec26c36a69e5e36bb"
    const val PATH_CONVERSATION_EVENT = "/v1/conversation-event"
    const val PATH_HEARTBEAT          = "/v1/heartbeat"
    const val PATH_CONTEXT            = "/v1/context"
    const val PATH_PHONE_ACTIVITY     = "/v1/phone-activity"
    const val PATH_BRIDGE_EVENTS      = "/bridge/v1/events"
    const val PATH_BRIDGE_ACK         = "/bridge/v1/deliveries"
    const val HEARTBEAT_INTERVAL_MS    = 5 * 60_000L
    const val SSE_RECONNECT_DELAY_MS   = 10_000L
    const val CONVERSATION_THROTTLE_MS = 3_000L
    private lateinit var prefs: SharedPreferences
    fun init(context: Context) { prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    // prefs 未 init 时绝不能抛：handleSignal 在分发给监听者之前会读 enabled，
    // 这里一抛，驱力峰值信号就到不了触发回复那一步（重试两次后被回报告失败）
    private val ready: Boolean get() = ::prefs.isInitialized
    var enabled: Boolean
        get() = if (ready) prefs.getBoolean("enabled", true) else true
        set(value) { if (ready) prefs.edit { putBoolean("enabled", value) } }
    var bridgeEnabled: Boolean
        get() = if (ready) prefs.getBoolean("bridge_enabled", true) else true
        set(value) { if (ready) prefs.edit { putBoolean("bridge_enabled", value) } }
    var baseUrl: String
        get() = if (ready) prefs.getString("base_url", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL else DEFAULT_BASE_URL
        set(value) { if (ready) prefs.edit { putString("base_url", value.trimEnd('/')) } }
    // 最近活跃窗口落盘：进程重启后她还没发过消息时，桥信号也要知道
    // 触发哪个窗口的回复，不能因为内存里的 id 没了就只排队不触发
    var lastActiveConversationId: String?
        get() = if (ready) prefs.getString("last_active_conversation_id", null) else null
        // 同步落盘：只在换窗口时写（Injector 已去重），进程被杀也不丢
        set(value) { if (ready) prefs.edit(commit = true) { putString("last_active_conversation_id", value) } }
    fun url(path: String): String = "$baseUrl$path"
}
