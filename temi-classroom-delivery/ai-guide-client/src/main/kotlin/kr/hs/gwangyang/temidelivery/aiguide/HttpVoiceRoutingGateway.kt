package kr.hs.gwangyang.temidelivery.aiguide

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Sends one in-memory WAV to the server-side audio LLM and returns only its typed route. */
class HttpVoiceRoutingGateway(
    private val config: SupplyGuideClientConfig,
    private val connectTimeoutMillis: Int = 5_000,
    private val readTimeoutMillis: Int = 45_000,
) : VoiceRoutingGateway {
    private val endpoint = URL("${config.baseUrl.trimEnd('/')}/api/v1/voice/route")

    override suspend fun routeWav(wavBytes: ByteArray): Result<VoiceRoute> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(wavBytes.size in MIN_WAV_BYTES..MAX_WAV_BYTES) {
                    "음성 데이터 크기가 올바르지 않습니다."
                }
                val connection = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = connectTimeoutMillis
                    readTimeout = readTimeoutMillis
                    useCaches = false
                    instanceFollowRedirects = false
                    setRequestProperty("Content-Type", "audio/wav")
                    setRequestProperty("Accept", "application/json")
                    if (config.clientToken.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${config.clientToken}")
                    }
                    setFixedLengthStreamingMode(wavBytes.size)
                }
                try {
                    connection.outputStream.use { it.write(wavBytes) }
                    val statusCode = connection.responseCode
                    val stream = if (statusCode in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                    val responseBody = stream?.use(::readLimitedUtf8).orEmpty()
                    if (statusCode !in 200..299) throw parseServiceError(statusCode, responseBody)
                    parseRoute(responseBody)
                } finally {
                    connection.disconnect()
                }
            }.onFailure { cause ->
                if (cause is CancellationException) throw cause
            }
        }

    internal fun parseRoute(responseBody: String): VoiceRoute {
        val root = JSONObject(responseBody)
        require(root.optBoolean("success")) { "음성 라우터 서버 응답이 실패 상태입니다." }
        val data = root.getJSONObject("data")
        val transcript = data.getString("transcript").trim()
        require(transcript.isNotEmpty() && transcript.length <= MAX_TRANSCRIPT_CHARACTERS) {
            "음성 라우터의 전사 문장이 비어 있거나 너무 깁니다."
        }
        val durationMs = data.getInt("durationMs")
        require(durationMs in 1..MAX_DURATION_MILLIS) { "음성 길이가 올바르지 않습니다." }
        val destination = when (data.getString("destination")) {
            "robot_command" -> VoiceRouteDestination.ROBOT_COMMAND
            "device_command" -> VoiceRouteDestination.DEVICE_COMMAND
            "school_assistant" -> VoiceRouteDestination.SCHOOL_ASSISTANT
            "temi_builtin" -> VoiceRouteDestination.TEMI_BUILTIN
            "assistant" -> VoiceRouteDestination.ASSISTANT
            else -> error("음성 라우터가 허용되지 않은 목적지를 반환했습니다.")
        }
        val deviceCommand = if (destination == VoiceRouteDestination.DEVICE_COMMAND) {
            parseDeviceCommand(data.getJSONObject("deviceCommand"))
        } else {
            require(data.isNull("deviceCommand")) { "목적지와 기기 명령이 일치하지 않습니다." }
            null
        }
        return VoiceRoute(
            transcript = transcript,
            destination = destination,
            model = data.getString("model").trim().also {
                require(it.isNotEmpty()) { "음성 라우터 모델 정보가 비어 있습니다." }
            },
            durationMs = durationMs,
            warning = data.optNullableString("warning"),
            deviceCommand = deviceCommand,
            // Older servers send no robotCommand; the app then falls back to its phrase parser.
            robotCommand = if (destination == VoiceRouteDestination.ROBOT_COMMAND && data.has("robotCommand") &&
                !data.isNull("robotCommand")) AiRobotCommand.parse(data.getJSONObject("robotCommand")) else null,
            answer = data.optNullableString("answer").also {
                if (destination == VoiceRouteDestination.ASSISTANT) require(!it.isNullOrBlank() && it.length <= 1200) { "Gemini 답변이 비어 있거나 너무 깁니다." }
            },
        )
    }

    private fun parseDeviceCommand(command: JSONObject): DeviceCommand {
        require(command.keys().asSequence().toSet() == setOf("action", "level")) { "기기 명령 필드가 올바르지 않습니다." }
        val action = when (command.getString("action")) {
            "volume_up" -> DeviceCommandAction.VOLUME_UP
            "volume_down" -> DeviceCommandAction.VOLUME_DOWN
            "volume_set" -> DeviceCommandAction.VOLUME_SET
            else -> error("허용되지 않은 기기 명령입니다.")
        }
        val level = if (command.isNull("level")) null else {
            val value = command.get("level")
            require(value is Number && value.toDouble() in 0.0..10.0 && value.toDouble() == value.toInt().toDouble()) {
                "음량은 0~10 정수여야 합니다."
            }
            value.toInt()
        }
        return DeviceCommand(action, level)
    }

    private fun parseServiceError(statusCode: Int, responseBody: String): Exception = runCatching {
        val error = JSONObject(responseBody).getJSONObject("error")
        SupplyGuideServiceException(
            statusCode = statusCode,
            errorCode = error.optString("code", "http_error"),
            message = error.optString("message", "음성 라우터 서버 오류가 발생했습니다."),
        )
    }.getOrElse {
        SupplyGuideServiceException(
            statusCode = statusCode,
            errorCode = "http_error",
            message = "음성 라우터 서버가 HTTP $statusCode 오류를 반환했습니다.",
        )
    }

    private fun readLimitedUtf8(input: InputStream): String {
        val buffer = ByteArray(4 * 1024)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_RESPONSE_BYTES) error("음성 라우터 응답이 너무 큽니다.")
            output.write(buffer, 0, count)
        }
        return output.toByteArray().toString(Charsets.UTF_8)
    }

    private fun JSONObject.optNullableString(name: String): String? {
        if (isNull(name)) return null
        return optString(name, "").trim().ifBlank { null }
    }

    private companion object {
        const val MIN_WAV_BYTES = 45
        const val MAX_WAV_BYTES = 700 * 1024
        const val MAX_RESPONSE_BYTES = 64 * 1024
        const val MAX_DURATION_MILLIS = 20_000
        const val MAX_TRANSCRIPT_CHARACTERS = 300
    }
}
