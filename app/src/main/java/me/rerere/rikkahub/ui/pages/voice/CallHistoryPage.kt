package me.rerere.rikkahub.ui.pages.voice

import android.media.MediaPlayer
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.voice.CallHistoryStore
import me.rerere.rikkahub.voice.CallRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 通话记录：每次通话的时间/时长/窗口、字幕、录音回放（录的是自己的声音）。
 * 记录只存在手机本地（filesDir/call_history），最多保留最近 100 条。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallHistoryPage(
    conversationId: String = "",
    conversationTitle: String = "",
) {
    val context = LocalContext.current
    // 从某个窗口长按进入时只看这个窗口的通话；不带窗口则看全部。
    // 读 records.json 是文件 IO，放 IO 线程，别卡打开页面那一帧
    suspend fun loadRecords() = withContext(Dispatchers.IO) {
        CallHistoryStore.load(context).filter {
            conversationId.isBlank() || it.conversationId == conversationId
        }
    }
    var records by remember(conversationId) { mutableStateOf<List<CallRecord>?>(null) }
    var selected by remember { mutableStateOf<CallRecord?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(conversationId) { records = loadRecords() }
    // 详情页系统返回先回列表，和左上角返回一致
    BackHandler(enabled = selected != null) { selected = null }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        when {
                            selected != null -> "通话详情"
                            conversationTitle.isNotBlank() -> "$conversationTitle · 通话记录"
                            else -> "通话记录"
                        }
                    )
                },
                navigationIcon = {
                    if (selected != null) {
                        // 详情先回列表，不直接退出页面
                        FilledTonalIconButton(onClick = { selected = null }) {
                            Icon(HugeIcons.ArrowLeft01, contentDescription = "返回列表")
                        }
                    } else {
                        BackButton()
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        }
    ) { padding ->
        val current = selected
        if (current == null) {
            val loadedRecords = records
            if (loadedRecords == null) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                ) {
                    Text("正在读取通话记录…", style = MaterialTheme.typography.bodyMedium)
                }
            } else if (loadedRecords.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (conversationId.isBlank()) "还没有通话记录"
                        else "这个窗口还没有通话记录",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "打完一次语音/视频通话，这里就会留下时间、字幕和录音。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(loadedRecords, key = { it.id }) { record ->
                        Card(
                            modifier = Modifier.fillMaxWidth().clickable { selected = record }
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    record.conversationTitle.ifBlank { "未命名窗口" },
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    formatTime(record.startedAtMs) +
                                        " · 通话 " + formatDuration(record.durationSeconds) +
                                        " · " + (if (record.video) "视频通话" else "语音通话") +
                                        (if (record.incoming) " · 来电" else ""),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                // 预览只显示正文：情绪标签/markdown 不露（详情看原文）
                                val preview = record.lines.firstOrNull()?.text
                                    ?.let { me.rerere.rikkahub.voice.cleanCallDisplayText(it) }
                                if (!preview.isNullOrBlank()) {
                                    Text(
                                        preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            CallRecordDetail(
                record = current,
                modifier = Modifier.fillMaxSize().padding(padding),
                onDelete = {
                    selected = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            CallHistoryStore.delete(context, current.id)
                        }
                        records = loadRecords()
                    }
                },
            )
        }
    }
}

@Composable
private fun CallRecordDetail(
    record: CallRecord,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var playing by remember(record.id) { mutableStateOf(false) }
    var prepared by remember(record.id) { mutableStateOf(false) }
    var playbackError by remember(record.id) { mutableStateOf(false) }
    val player = remember(record.id) { MediaPlayer() }
    DisposableEffect(record.id) {
        onDispose {
            runCatching { player.stop() }
            player.release()
        }
    }

    LazyColumn(
        modifier = modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    record.conversationTitle.ifBlank { "未命名窗口" },
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    formatTime(record.startedAtMs) +
                        " · 通话 " + formatDuration(record.durationSeconds) +
                        " · " + (if (record.video) "视频通话" else "语音通话") +
                        (if (record.incoming) " · 来电" else "") +
                        (if (record.backend.isNotBlank()) " · " + record.backend else ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (record.recordingFile != null) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = {
                        if (playing) {
                            runCatching { player.pause() }
                            playing = false
                        } else {
                            runCatching {
                                // 用 prepared 标记区分「暂停在开头」和「还没准备好」；
                                // 旧写法看 currentPosition==0，暂停在 0 秒会重头 prepare，
                                // 出错后 currentPosition 还可能抛错把播放键卡死
                                if (!prepared) {
                                    val file = CallHistoryStore.recordingFile(
                                        context, record.recordingFile
                                    )
                                    check(file.exists()) { "录音文件不存在" }
                                    player.reset()
                                    player.setDataSource(file.absolutePath)
                                    player.setOnCompletionListener {
                                        playing = false
                                        runCatching { it.seekTo(0) }
                                    }
                                    player.setOnErrorListener { _, _, _ ->
                                        playing = false
                                        prepared = false
                                        playbackError = true
                                        true
                                    }
                                    player.prepare()
                                    prepared = true
                                }
                                player.start()
                                playing = true
                                playbackError = false
                            }.onFailure {
                                playing = false
                                prepared = false
                                playbackError = true
                            }
                        }
                    }) {
                        Text(if (playing) "暂停录音" else "播放录音（我的声音）")
                    }
                }
            }
        }
        if (playbackError) {
            item {
                Text(
                    "录音播放失败，文件可能已被清理。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (record.lines.isEmpty()) {
            item {
                Text(
                    "这次通话没有字幕记录。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(record.lines) { line ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        when (line.speaker) {
                            "user" -> "我"
                            "assistant" -> "Eli"
                            else -> "系统"
                        } + " · " + formatClock(line.atMs),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // 详情显示正文：他的情绪标签/markdown 不露（原文数据保留）
                    Text(
                        if (line.speaker == "assistant") {
                            me.rerere.rikkahub.voice.cleanCallDisplayText(line.text)
                        } else {
                            line.text
                        },
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
        item {
            OutlinedButton(onClick = onDelete) { Text("删除这条记录") }
        }
    }
}

private fun formatTime(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

private fun formatClock(ms: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

private fun formatDuration(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return when {
        h > 0 -> "${h}小时${m}分${s}秒"
        m > 0 -> "${m}分${s}秒"
        else -> "${s}秒"
    }
}
