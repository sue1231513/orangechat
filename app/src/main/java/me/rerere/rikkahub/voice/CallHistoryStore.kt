package me.rerere.rikkahub.voice

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "CallHistoryStore"

/** 通话记录里的一行字幕。speaker: user / assistant / system */
data class CallHistoryLine(
    val speaker: String,
    val text: String,
    val atMs: Long,
)

/**
 * 一次通话的记录：时间、时长、所属窗口、字幕、录音文件（可空）。
 * recordingFile 只存文件名，文件在 filesDir/call_history/recordings/ 下。
 */
data class CallRecord(
    val id: String,
    val conversationId: String,
    val conversationTitle: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val video: Boolean,
    val incoming: Boolean,
    val backend: String,
    val lines: List<CallHistoryLine>,
    val recordingFile: String?,
) {
    val durationSeconds: Long
        get() = ((endedAtMs - startedAtMs) / 1000).coerceAtLeast(0)
}

/**
 * 通话记录本地存储：filesDir/call_history/records.json + recordings 目录下的 wav 文件。
 * 注意：注释里不能写 recordings 后跟斜杠星号，Kotlin 块注释可嵌套，会把后面整文件吞掉。
 * 只存手机本地，不上传。最多保留最近 [MAX_RECORDS] 条，超出的连录音一起删。
 */
object CallHistoryStore {
    private const val DIR_NAME = "call_history"
    private const val RECORDINGS_DIR = "recordings"
    private const val FILE_NAME = "records.json"
    private const val MAX_RECORDS = 100

    fun recordingsDir(context: Context): File =
        File(File(context.filesDir, DIR_NAME), RECORDINGS_DIR).apply { mkdirs() }

    fun recordingFile(context: Context, fileName: String): File =
        // 只取文件名本身，防止记录里的 ../ 之类路径跳出录音目录（删除/播放都走这里）
        File(recordingsDir(context), File(fileName).name)

    @Synchronized
    fun load(context: Context): List<CallRecord> {
        val file = File(File(context.filesDir, DIR_NAME), FILE_NAME)
        if (!file.exists()) return emptyList()
        return try {
            val array = JSONArray(file.readText())
            (0 until array.length()).mapNotNull { i ->
                runCatching { fromJson(array.getJSONObject(i)) }.getOrNull()
            }.sortedByDescending { it.startedAtMs }
        } catch (e: Exception) {
            Log.w(TAG, "通话记录读取失败: ${e.message}")
            emptyList()
        }
    }

    @Synchronized
    fun save(context: Context, record: CallRecord) {
        val all = (listOf(record) + load(context).filter { it.id != record.id })
            .sortedByDescending { it.startedAtMs }
        val kept = all.take(MAX_RECORDS)
        val keptFiles = kept.mapNotNull { it.recordingFile }.toSet()
        all.drop(MAX_RECORDS).forEach { old ->
            // 同一录音文件还被保留的记录引用时不能删
            old.recordingFile?.takeIf { it !in keptFiles }?.let {
                runCatching { recordingFile(context, it).delete() }
            }
        }
        writeAll(context, kept)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        val all = load(context)
        all.firstOrNull { it.id == id }?.recordingFile?.let {
            runCatching { recordingFile(context, it).delete() }
        }
        writeAll(context, all.filter { it.id != id })
    }

    private fun writeAll(context: Context, records: List<CallRecord>) {
        try {
            val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
            val array = JSONArray()
            records.forEach { array.put(toJson(it)) }
            // 先写临时文件再改名，避免写一半进程被杀把 records.json 写坏、记录全丢
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(array.toString())
            if (!tmp.renameTo(File(dir, FILE_NAME))) {
                tmp.copyTo(File(dir, FILE_NAME), overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "通话记录保存失败: ${e.message}")
        }
    }

    private fun toJson(r: CallRecord): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("conversationId", r.conversationId)
        put("conversationTitle", r.conversationTitle)
        put("startedAtMs", r.startedAtMs)
        put("endedAtMs", r.endedAtMs)
        put("video", r.video)
        put("incoming", r.incoming)
        put("backend", r.backend)
        r.recordingFile?.let { put("recordingFile", it) }
        val lines = JSONArray()
        r.lines.forEach { line ->
            lines.put(
                JSONObject()
                    .put("speaker", line.speaker)
                    .put("text", line.text)
                    .put("atMs", line.atMs)
            )
        }
        put("lines", lines)
    }

    private fun fromJson(o: JSONObject): CallRecord {
        val linesArray = o.optJSONArray("lines") ?: JSONArray()
        val lines = (0 until linesArray.length()).mapNotNull { i ->
            runCatching {
                val l = linesArray.getJSONObject(i)
                CallHistoryLine(
                    speaker = l.optString("speaker"),
                    text = l.optString("text"),
                    atMs = l.optLong("atMs"),
                )
            }.getOrNull()
        }
        return CallRecord(
            id = o.getString("id"),
            conversationId = o.optString("conversationId"),
            conversationTitle = o.optString("conversationTitle"),
            startedAtMs = o.optLong("startedAtMs"),
            endedAtMs = o.optLong("endedAtMs"),
            video = o.optBoolean("video"),
            incoming = o.optBoolean("incoming"),
            backend = o.optString("backend"),
            lines = lines,
            // org.json 对 JSON null 的 optString 会返回字符串 "null"，要当没有录音处理
            recordingFile = o.optString("recordingFile").takeIf { it.isNotBlank() && it != "null" },
        )
    }
}

/**
 * 通话录音：把麦克风 PCM16（16kHz 单声道，两条通话路径一致）边采边写，
 * 挂断时补 WAV 头。只录自己的声音——本地路径 TTS 和 PaiVoice 下行音频
 * 没有统一的 PCM 出口，录不到对方；字幕记录里有对方说的话。
 * 静音期间采集循环不读麦克风，录音里那段会被压缩掉（不留静音段）。
 */
class CallRecorder(context: Context, recordId: String) {
    private val wavFile: File = CallHistoryStore.recordingFile(context, "$recordId.wav")
    private var out: BufferedOutputStream? = null
    private var dataBytes = 0L
    @Volatile private var closed = false
    private var finishedName: String? = null

    init {
        try {
            out = BufferedOutputStream(FileOutputStream(wavFile))
            out?.write(ByteArray(WAV_HEADER_BYTES)) // 头占位，finish 时回填
        } catch (e: Exception) {
            Log.w(TAG, "录音文件打不开: ${e.message}")
            out = null
        }
    }

    /** 采集线程调用；chunk 可能被复用，这里立即转字节写出。 */
    @Synchronized
    fun writePcm(chunk: ShortArray) {
        if (closed) return
        val stream = out ?: return
        try {
            val bytes = ByteArray(chunk.size * 2)
            chunk.forEachIndexed { i, s ->
                bytes[i * 2] = (s.toInt() and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
            }
            stream.write(bytes)
            dataBytes += bytes.size
        } catch (e: Exception) {
            Log.w(TAG, "录音写入失败: ${e.message}")
            closed = true
        }
    }

    /** 结束并回填 WAV 头；没录到声音返回 null 并删文件。 */
    @Synchronized
    fun finish(): String? {
        finishedName?.let { return it } // 重复 finish 直接返回上次结果，不重写文件
        if (closed && dataBytes == 0L) {
            runCatching { wavFile.delete() }
            return null
        }
        closed = true
        try {
            out?.flush()
            out?.close()
        } catch (_: Exception) {
        }
        out = null
        if (dataBytes == 0L) {
            runCatching { wavFile.delete() }
            return null
        }
        return try {
            RandomAccessFile(wavFile, "rw").use { raf ->
                raf.seek(0)
                raf.write(wavHeader(dataBytes))
            }
            wavFile.name.also { finishedName = it }
        } catch (e: Exception) {
            Log.w(TAG, "录音收尾失败: ${e.message}")
            runCatching { wavFile.delete() }
            null
        }
    }

    @Synchronized
    fun abort() {
        if (finishedName != null) return // 已收尾的录音不能再 abort 删掉
        closed = true
        try {
            out?.close()
        } catch (_: Exception) {
        }
        out = null
        dataBytes = 0
        runCatching { wavFile.delete() }
    }

    private fun wavHeader(dataSize: Long): ByteArray {
        val buffer = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt((36 + dataSize).toInt())
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16) // fmt 块大小
        buffer.putShort(1) // PCM
        buffer.putShort(1) // 单声道
        buffer.putInt(SAMPLE_RATE)
        buffer.putInt(SAMPLE_RATE * 2) // byteRate
        buffer.putShort(2) // blockAlign
        buffer.putShort(16) // 位深
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize.toInt())
        return buffer.array()
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val WAV_HEADER_BYTES = 44
    }
}
