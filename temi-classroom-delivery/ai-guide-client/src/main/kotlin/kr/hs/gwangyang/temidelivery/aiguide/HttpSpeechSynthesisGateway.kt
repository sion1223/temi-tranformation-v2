package kr.hs.gwangyang.temidelivery.aiguide

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class PcmSpeech(val samples: ByteArray, val sampleRate: Int)

interface SpeechSynthesisGateway {
    suspend fun synthesize(text: String): Result<PcmSpeech>
}

class HttpSpeechSynthesisGateway(private val config: SupplyGuideClientConfig) : SpeechSynthesisGateway {
    override suspend fun synthesize(text: String): Result<PcmSpeech> = withContext(Dispatchers.IO) {
        runCatching {
            require(text.isNotBlank() && text.length <= 2400) { "음성 출력 문장은 1~2400자여야 합니다." }
            val connection = URL("${config.baseUrl.trimEnd('/')}/api/v1/speech").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 3_000
                connection.readTimeout = 45_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Authorization", "Bearer ${config.clientToken}")
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "audio/wav")
                val body = JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                check(connection.responseCode == 200) { "Gemini 음성 서버 오류: HTTP ${connection.responseCode}" }
                check(connection.contentType?.substringBefore(';') == "audio/wav") { "음성 서버가 WAV를 반환하지 않았습니다." }
                val output = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(output.size() + count <= MAX_SPEECH_BYTES) { "음성 응답이 너무 큽니다." }
                        output.write(buffer, 0, count)
                    }
                }
                PcmSpeechDecoder.decode(output.toByteArray())
            } finally { connection.disconnect() }
        }.onFailure { if (it is CancellationException) throw it }
    }
}

private const val MAX_SPEECH_BYTES = 6 * 1024 * 1024

/** Decode RIFF chunks rather than assuming a fixed 44-byte header. */
object PcmSpeechDecoder {
    fun decode(wav: ByteArray): PcmSpeech {
        require(wav.size in 44..MAX_SPEECH_BYTES) { "WAV 크기가 올바르지 않습니다." }
        val bytes = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(wav, at, 4, Charsets.US_ASCII)
        require(tag(0) == "RIFF" && tag(8) == "WAVE") { "WAV 형식이 아닙니다." }
        val end = bytes.getInt(4).toLong() + 8
        require(end == wav.size.toLong()) { "WAV 길이가 올바르지 않습니다." }
        var offset = 12
        var validFormat = false
        var samples: ByteArray? = null
        while (offset + 8 <= wav.size) {
            val size = bytes.getInt(offset + 4)
            val start = offset + 8
            require(size >= 0 && start.toLong() + size <= end) { "WAV 청크가 잘렸습니다." }
            when (tag(offset)) {
                "fmt " -> {
                    require(size >= 16 && bytes.getShort(start).toInt() == 1 &&
                        bytes.getShort(start + 2).toInt() == 1 && bytes.getInt(start + 4) == 24000 &&
                        bytes.getInt(start + 8) == 48000 && bytes.getShort(start + 12).toInt() == 2 &&
                        bytes.getShort(start + 14).toInt() == 16) { "24 kHz 모노 PCM16 음성이 필요합니다." }
                    validFormat = true
                }
                "data" -> {
                    require(size > 0 && size % 2 == 0) { "PCM 데이터 길이가 올바르지 않습니다." }
                    samples = wav.copyOfRange(start, start + size)
                }
            }
            offset = start + size + (size % 2)
        }
        require(validFormat && samples != null) { "WAV 오디오가 비어 있습니다." }
        return PcmSpeech(checkNotNull(samples), 24000)
    }
}
