package kr.hs.gwangyang.temidelivery

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLogTest {
    private val dir: File = Files.createTempDirectory("voice-log").toFile()
    private var clock = 1_700_000_000_000L
    private val log = VoiceLog(dir, now = { clock }, maxAudioBytes = 250, io = { it.run() })

    @Test
    fun `saves the recording and appends one escaped json line per entry`() {
        val id = log.saveRecording(ByteArray(100) { 1 })
        log.record("voice", mapOf("id" to id, "transcript" to "테미야 \"멈춰\"\n", "totalMs" to 4200L, "error" to null))
        log.record("speech", mapOf("text" to "네", "playMs" to 800L))

        assertEquals(100L, File(dir, "$id.wav").length())
        val lines = File(dir, VoiceLog.LOG_FILE).readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("{\"type\":\"voice\",\"at\":\""))
        assertTrue(lines[0].endsWith("\"id\":\"$id\",\"transcript\":\"테미야 \\\"멈춰\\\"\\n\",\"totalMs\":4200}"))
        assertFalse(lines[0].contains("error"))
    }

    @Test
    fun `deletes the oldest recordings once over the audio budget but keeps the text log`() {
        val ids = (0 until 3).map { clock += 1_000; log.saveRecording(ByteArray(100)) }
        log.record("voice", mapOf("id" to ids.first()))

        assertFalse(File(dir, "${ids[0]}.wav").exists())
        assertTrue(File(dir, "${ids[1]}.wav").exists())
        assertTrue(File(dir, "${ids[2]}.wav").exists())
        assertEquals(1, File(dir, VoiceLog.LOG_FILE).readLines().size)
    }
}
