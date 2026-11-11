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
    /** Wall time of the speech-to-text call, for the on-robot voice log. */
    val transcribeMs: Long? = null,
    /** Wall time of the routing/answer call, for the on-robot voice log. */
    val routeMs: Long? = null,
)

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
)
