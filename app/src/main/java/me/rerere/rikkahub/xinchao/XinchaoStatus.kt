package me.rerere.rikkahub.xinchao

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

object XinchaoStatus {
    data class State(val connected: Boolean = false, val lastSignalAt: Long = 0, val lastUplinkAt: Long = 0, val lastError: String = "", val label: String = "")
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    fun connected() { _state.update { it.copy(connected = true, lastError = "") } }
    fun disconnected(err: String = "") { _state.update { it.copy(connected = false, lastError = err) } }
    fun signal() { _state.update { it.copy(lastSignalAt = System.currentTimeMillis()) } }
    fun uplink() { _state.update { it.copy(lastUplinkAt = System.currentTimeMillis()) } }
    // label 只更新动态文字，不冒充桥已连上：connected 只认桥的 connected 握手/断开
    // 信号标签与数值标签的先后判定必须同一把锁：否则数值标签刚查完
    // 保护期、还没写进去，信号标签先到，随后被数值标签盖掉
    private val labelLock = Any()
    fun label(l: String) { if (l.isNotBlank()) synchronized(labelLock) { _state.update { it.copy(label = l) } } }
    // 桥信号自带「此刻：想她（涌）、牵挂（涨）；情绪 安心」一行（手册定式，
    // render.mjs 只给 self_signal 挂【心潮】前缀），收到立刻刷新标签，
    // 不等下一次轮询拉 context。只应由 self_signal 调用：小屋留话里
    // 就算写了「此刻：…（平）」也不是他的情绪，不能改标签。
    @Volatile private var lastSignalLabelAtMs = 0L
    fun labelFromSignal(message: String) {
        parseSignalLabel(message)?.let {
            synchronized(labelLock) {
                lastSignalLabelAtMs = System.currentTimeMillis()
                if (it.isNotBlank()) _state.update { s -> s.copy(label = it) }
            }
        }
    }

    // context 数值推的档位没有方向（涨/落是服务端此刻行才知道的），
    // 信号标签刚更新 30 秒内不让数值标签覆盖它，之后轮询再接管
    fun labelFromContext(l: String) {
        synchronized(labelLock) {
            if (l.isNotBlank() && System.currentTimeMillis() - lastSignalLabelAtMs > 30_000) {
                _state.update { it.copy(label = l) }
            }
        }
    }

    fun parseSignalLabel(message: String): String? {
        // 此刻行可能在【心潮】一句话的下一行，也可能同行；「此刻情绪：」不是此刻行
        val rest = message.lineSequence().firstNotNullOfOrNull { line ->
            Regex("此刻\\s*[:：]\\s*(.+)").find(line)?.groupValues?.get(1)
        }?.trim() ?: return null
        // 必须带真档位括号才认（静/平/涨/落/涌），普通括号不算；
        // 4.0 细分写法「偏爱（涨·吃醋）」也要认（桥 hooks README 明说）
        if (!Regex("[（(][静平涨落涌](?:[·・][^）)]*)?[）)]").containsMatchIn(rest)) return null
        // 去掉小屋桥后缀之类的尾巴，只留此刻行本身
        val clean = rest.substringBefore("（小屋").trim().trimEnd('。')
        return "此刻：" + clean
    }

    // 从 /v1/context 的 additionalContext 解析完整标签：
    // 此刻：想她（平）、牵挂（落）、分享欲（平）；情绪 平静
    // 档位是定版格式，数值在同一档内变化标签不变（服务端数值仍在变）
    fun parseContextLabel(ctx: String): String? {
        parseSignalLabel(ctx)?.let { return it }
        val drivesPart = ctx.substringAfter("当前驱力：", "").substringBefore("\n")
        if (drivesPart.isBlank()) return null
        val items = drivesPart.split("；").mapNotNull { seg ->
            val name = seg.substringBefore("=").split("、").first().substringBefore("：").trim()
            val v = seg.substringAfter("=", "").trim().toDoubleOrNull()
            if (name.isBlank() || v == null) null else {
                val tier = when { v >= 0.8 -> "涌"; v >= 0.6 -> "涨"; v >= 0.4 -> "平"; v >= 0.2 -> "落"; else -> "静" }
                name + "（" + tier + "）"
            }
        }.take(3)
        if (items.isEmpty()) return null
        // 情绪名后面可能直接跟空格/分号接下一段（没有括号数值时），
        // 不截断会把「平静 当前驱力：…」整段吞进标签
        val emo = Regex("此刻情绪[：:]\\s*([^（(，,；;：:\\s]+)").find(ctx)?.groupValues?.get(1)?.trim() ?: ""
        return "此刻：" + items.joinToString("、") + (if (emo.isNotBlank()) "；情绪 " + emo else "")
    }

    fun text(s: State): String =
        if (s.connected) (s.label.ifBlank { "心潮：已连上" })
        else "心潮没连上" + if (s.lastError.isNotBlank()) "：" + s.lastError else ""
}
