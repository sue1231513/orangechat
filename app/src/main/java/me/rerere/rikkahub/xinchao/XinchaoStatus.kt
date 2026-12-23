package me.rerere.rikkahub.xinchao

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object XinchaoStatus {
    data class State(val connected: Boolean = false, val lastSignalAt: Long = 0, val lastUplinkAt: Long = 0, val lastError: String = "", val label: String = "")
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    fun connected() { _state.value = _state.value.copy(connected = true, lastError = "") }
    fun disconnected(err: String = "") { _state.value = _state.value.copy(connected = false, lastError = err) }
    fun signal() { _state.value = _state.value.copy(lastSignalAt = System.currentTimeMillis()) }
    fun uplink() { _state.value = _state.value.copy(lastUplinkAt = System.currentTimeMillis()) }
    fun label(l: String) { if (l.isNotBlank()) _state.value = _state.value.copy(label = l, connected = true, lastError = "") }
    fun text(s: State): String =
        if (s.connected) (s.label.ifBlank { "心潮：已连上" })
        else "心潮没连上" + if (s.lastError.isNotBlank()) "：" + s.lastError else ""
}
