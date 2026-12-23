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
    fun label(l: String) { if (l.isNotBlank()) _state.update { it.copy(label = l) } }
    fun text(s: State): String =
        if (s.connected) (s.label.ifBlank { "心潮：已连上" })
        else "心潮没连上" + if (s.lastError.isNotBlank()) "：" + s.lastError else ""
}
