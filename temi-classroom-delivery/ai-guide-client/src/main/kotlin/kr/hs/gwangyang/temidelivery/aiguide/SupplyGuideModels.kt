package kr.hs.gwangyang.temidelivery.aiguide

data class SupplyGuide(
    val itemId: String,
    val itemName: String,
    val explanation: String,
    val source: SupplyGuideSource,
    val model: String?,
    val warning: String?,
)

enum class SupplyGuideSource {
    GEMINI,
    NVIDIA_NIM,
    LUNA,
    TEACHER_FALLBACK,
    LOCAL_DEVICE,
}

data class TeacherMatch(
    val id: String,
    val name: String,
    val title: String,
    val department: String?,
    val location: String?,
    val responsibilities: List<String>,
)

data class SchoolAnswer(
    val answer: String,
    val source: SupplyGuideSource,
    val model: String?,
    val warning: String?,
    val matches: List<TeacherMatch>,
    /** Department phone lines from school_guide.json, shown under the answer. */
    val contacts: List<SchoolContact> = emptyList(),
)

enum class VoiceRouteDestination {
    ROBOT_COMMAND,
    DEVICE_COMMAND,
    SCHOOL_ASSISTANT,
    TEMI_BUILTIN,
    ASSISTANT,
}

data class VoiceRoute(
    val transcript: String,
    val destination: VoiceRouteDestination,
    val model: String,
    val durationMs: Int,
    val warning: String?,
    val answer: String? = null,
    val deviceCommand: DeviceCommand? = null,
    /** The movement the AI chose for a robot_command route; the app runs it as given. */
    val robotCommand: AiRobotCommand? = null,
    /** Wall time of the speech-to-text call, for the on-robot voice log. */
    val transcribeMs: Long? = null,
    /** Wall time of the routing/answer call, for the on-robot voice log. */
    val routeMs: Long? = null,
)

enum class RobotCommandAction { STOP, FOLLOW_ME, GO_HOME, GO_TO }

/** A body movement chosen by the AI router. [location] is the spoken place name, only for GO_TO. */
data class AiRobotCommand(val action: RobotCommandAction, val location: String? = null) {
    init {
        require(if (action == RobotCommandAction.GO_TO) !location.isNullOrBlank() else location == null) {
            "장소 이동 명령에만 장소 이름이 있어야 합니다."
        }
    }

    internal companion object {
        /** Parses the JSON robotCommand object both the direct and server routers return. */
        fun parse(command: org.json.JSONObject): AiRobotCommand {
            val action = when (command.getString("action")) {
                "stop" -> RobotCommandAction.STOP
                "follow_me" -> RobotCommandAction.FOLLOW_ME
                "go_home" -> RobotCommandAction.GO_HOME
                "go_to" -> RobotCommandAction.GO_TO
                else -> error("허용되지 않은 로봇 명령입니다.")
            }
            val location = if (command.isNull("location")) null else command.optString("location").trim().ifBlank { null }
            return AiRobotCommand(action, if (action == RobotCommandAction.GO_TO) location else null)
        }
    }
}

enum class DeviceCommandAction { VOLUME_UP, VOLUME_DOWN, VOLUME_SET }

/** Only these typed volume operations may reach the device adapter. */
data class DeviceCommand(val action: DeviceCommandAction, val level: Int? = null) {
    init {
        require(if (action == DeviceCommandAction.VOLUME_SET) level != null && level in 0..10 else level == null) {
            "음량 설정은 0~10 정수, 한 단계 조절은 수치 없이 요청해야 합니다."
        }
    }
}

data class SupplyGuideClientConfig(
    val enabled: Boolean,
    val baseUrl: String,
    val clientToken: String,
)

interface SupplyGuideGateway {
    suspend fun explain(itemId: String, question: String? = null): Result<SupplyGuide>
}

interface SchoolAnswerGateway {
    suspend fun answer(question: String): Result<SchoolAnswer>
}

interface VoiceRoutingGateway {
    suspend fun routeWav(wavBytes: ByteArray): Result<VoiceRoute>

    /** Reject overheard speech with [NotCalledException] unless it is addressed to this robot. */
    suspend fun routeWavIfCalled(wavBytes: ByteArray): Result<VoiceRoute> =
        Result.failure(UnsupportedOperationException("이 연결은 호출어 감지를 지원하지 않습니다."))
}

/** Overheard speech that was not addressed to temi; [transcript] is kept for tuning the matcher. */
class NotCalledException(val transcript: String) : Exception("테미에게 직접 한 요청이 아닙니다.")

/** Accept the Korean vocative and its common STT spelling only at the start of speech. */
object CallWord {
    private val pattern = Regex("""^[\s"“‘']*[테태]미야(?=$|[\s,，.!?…:])""")

    /** A bare wake word must never arm the next recording. */
    fun commandAfter(transcript: String): String? {
        val match = pattern.find(transcript) ?: return null
        val command = transcript.substring(match.range.last + 1).trim { !it.isLetterOrDigit() }
        return command.takeIf { it.isNotEmpty() && !pattern.matches(it) }
    }
}

class SupplyGuideServiceException(
    val statusCode: Int,
    val errorCode: String,
    message: String,
) : Exception(message)

data class SupplyGuideClientBundle(
    val gateway: SupplyGuideGateway,
    val schoolAnswerGateway: SchoolAnswerGateway,
    val voiceRoutingGateway: VoiceRoutingGateway,
    val voiceRoutingEnabled: Boolean,
    val voiceRoutingStatusMessage: String,
    val enabled: Boolean,
    val statusMessage: String,
    val speechSynthesisGateway: SpeechSynthesisGateway? = null,
    /** Works offline; used to show phone numbers whatever answered the question. */
    val contactDirectory: SchoolContactDirectory = SchoolContactDirectory.EMPTY,
)
