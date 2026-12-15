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

    /**
     * For audio overheard without a button press: routes it only when it opens with the call word.
     * Fails with [NotCalledException] for other speech and [CalledWithoutCommandException] when
     * the call word is all that was said. [onCalled] runs (on a background thread) as soon as the
     * call word is heard with a command, before the slower answer is worked out.
     */
    suspend fun routeWavIfCalled(wavBytes: ByteArray, onCalled: () -> Unit = {}): Result<VoiceRoute> =
        Result.failure(UnsupportedOperationException("이 연결은 호출어 감지를 지원하지 않습니다."))
}

/** Overheard speech that was not addressed to temi; [transcript] is kept for tuning the matcher. */
class NotCalledException(val transcript: String) : Exception("호출어가 없는 발화입니다.")

/** Someone said only the call word, so the app should start listening for the command. */
class CalledWithoutCommandException(val transcript: String) : Exception("호출어만 들었습니다.")

/**
 * temi's own wake word engine never opens the microphone on this robot, so the call word is found
 * in the transcript instead. Only the start of the utterance counts, so talking *about* temi does
 * not trigger it; the vowel/ending variants cover how speech-to-text spells "테미야".
 */
object CallWord {
    // "테미는…" (talking about temi) must not match, hence no Hangul right after the call word.
    private val pattern = Regex(
        "^[\\s\"“‘']*(?:(?:헤이|하이|hey|hi|야|저기)[\\s,]*)?(?:[테태][미민](?:이야|야|아|여)?|temi|테이미야?)(?![가-힣A-Za-z])",
        RegexOption.IGNORE_CASE,
    )

    /** The command after the call word, or null when the utterance does not start with it. */
    fun commandAfter(transcript: String): String? {
        val match = pattern.find(transcript) ?: return null
        return transcript.substring(match.range.last + 1).trim(' ', ',', '.', '!', '?', '~', '"', '”', '’', '\'')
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
)
