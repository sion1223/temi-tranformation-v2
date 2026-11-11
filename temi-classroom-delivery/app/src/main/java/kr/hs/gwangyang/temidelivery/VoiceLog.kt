package kr.hs.gwangyang.temidelivery

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Keeps every voice recording (WAV) and every AI response on the robot so misheard commands and
 * slow replies can be replayed and compared later. Entries go to `voice-log.jsonl`, one JSON object
 * per line; recordings are `<id>.wav` beside it. Oldest recordings are deleted once they exceed
 * [maxAudioBytes] (the text log is kept). Pull with `adb pull <dir>` — see [directoryFor].
 */
class VoiceLog(
    private val dir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxAudioBytes: Long = DEFAULT_MAX_AUDIO_BYTES,
    private val io: Executor = Executors.newSingleThreadExecutor { Thread(it, "voice-log").apply { isDaemon = true } },
) {
    private val idFormat = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)

    /** Stores the recording and returns its id, which later [record] calls refer to. */
    fun saveRecording(wav: ByteArray): String {
        val id = synchronized(idFormat) { idFormat.format(Date(now())) }
        val copy = wav.copyOf()
        io.execute {
            runCatching {
                dir.mkdirs()
                File(dir, "$id.wav").writeBytes(copy)
                pruneAudio()
            }
        }
        return id
    }

    /** Appends one entry; null values are dropped. */
    fun record(type: String, fields: Map<String, Any?>) {
        val at = synchronized(timeFormat) { timeFormat.format(Date(now())) }
        val line = toJson(linkedMapOf<String, Any?>("type" to type, "at" to at) + fields)
        io.execute {
            runCatching {
                dir.mkdirs()
                File(dir, LOG_FILE).appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }

    private fun pruneAudio() {
        val wavs = dir.listFiles { file -> file.name.endsWith(".wav") }?.sortedBy { it.name } ?: return
        var total = wavs.sumOf { it.length() }
        for (file in wavs) {
            if (total <= maxAudioBytes) break
            total -= file.length()
            file.delete()
        }
    }

    companion object {
        const val LOG_FILE = "voice-log.jsonl"
        const val DEFAULT_MAX_AUDIO_BYTES = 1L shl 30 // ≈ 3,000 ten-second clips at 16 kHz mono

        fun directoryFor(context: android.content.Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "voice-log")

        internal fun toJson(fields: Map<String, Any?>): String = fields.entries
            .filter { it.value != null }
            .joinToString(",", "{", "}") { (key, value) -> "${quote(key)}:${jsonValue(value)}" }

        private fun jsonValue(value: Any?): String = when (value) {
            is Number, is Boolean -> value.toString()
            is Map<*, *> -> toJson(value.entries.associate { it.key.toString() to it.value })
            else -> quote(value.toString())
        }

        private fun quote(text: String): String = buildString(text.length + 2) {
            append('"')
            for (ch in text) when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
            append('"')
        }
    }
}
