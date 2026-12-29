package kr.hs.gwangyang.temidelivery.domain

import java.util.Locale

/** Robot actions that may be triggered by an explicitly matched voice command. */
sealed interface VoiceRobotCommand {
    data object GoToHomeBase : VoiceRobotCommand

    data class GoToSavedLocation(val location: String) : VoiceRobotCommand

    data object FollowMe : VoiceRobotCommand

    data object StopMovement : VoiceRobotCommand
}

sealed interface VoiceCommandInterpretation {
    data class Matched(val command: VoiceRobotCommand) : VoiceCommandInterpretation

    data class UnknownDestination(val requestedName: String) : VoiceCommandInterpretation

    data object NotACommand : VoiceCommandInterpretation
}

sealed interface VoiceCommandResult {
    data object NotACommand : VoiceCommandResult

    data class Executed(
        val command: VoiceRobotCommand,
        val message: String,
        val warning: String? = null,
    ) : VoiceCommandResult

    data class Rejected(val message: String) : VoiceCommandResult

    data class Failed(val message: String) : VoiceCommandResult
}

/**
 * Deterministic command parser. Only explicit imperative phrases are accepted so a normal
 * school-assistant question cannot accidentally move the robot.
 */
class VoiceCommandInterpreter {
    fun interpret(
        transcript: String,
        savedLocations: List<String>,
    ): VoiceCommandInterpretation {
        val normalized = transcript.normalizedSpeech().withoutCallWord()
        if (normalized.isEmpty()) return VoiceCommandInterpretation.NotACommand

        // "따라오지 마", "가지 마세요": a negated movement request means stand still, never move.
        if (normalized in STOP_COMMANDS || normalized.isNegatedMovement()) {
            return VoiceCommandInterpretation.Matched(VoiceRobotCommand.StopMovement)
        }
        if (normalized in FOLLOW_COMMANDS) {
            return VoiceCommandInterpretation.Matched(VoiceRobotCommand.FollowMe)
        }
        if (normalized in DIRECT_HOME_COMMANDS) {
            return VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase)
        }

        val requestedLocation = extractNavigationTarget(normalized)
            ?: return VoiceCommandInterpretation.NotACommand
        if (requestedLocation in HOME_BASE_ALIASES) {
            return VoiceCommandInterpretation.Matched(VoiceRobotCommand.GoToHomeBase)
        }

        val canonicalLocation = savedLocations.firstOrNull {
            it.normalizedSpeech() == requestedLocation
        }
        return if (canonicalLocation != null) {
            VoiceCommandInterpretation.Matched(
                VoiceRobotCommand.GoToSavedLocation(canonicalLocation),
            )
        } else {
            VoiceCommandInterpretation.UnknownDestination(requestedLocation)
        }
    }

    /** Maps a place name the AI heard to home base or a location actually saved on the temi map. */
    fun resolveLocation(spokenName: String, savedLocations: List<String>): VoiceRobotCommand? {
        val name = spokenName.normalizedSpeech().withoutCallWord()
        if (name.isEmpty()) return null
        if (name in HOME_BASE_ALIASES) return VoiceRobotCommand.GoToHomeBase
        return savedLocations.firstOrNull { it.normalizedSpeech() == name }
            ?.let(VoiceRobotCommand::GoToSavedLocation)
    }

    /** Only for robot-command routes. Keep the original text for the normal parser on ambiguity. */
    fun commandPhrase(transcript: String, savedLocations: List<String>): String {
        val speech = transcript.normalizedSpeech()
        val sentences = transcript.split(SENTENCE_END)
        if (sentences.any { it.normalizedSpeech().withoutCallWord() in STOP_COMMANDS }) return "멈춰"
        if (BLOCK_CONTEXT.containsMatchIn(speech) || QUOTED.containsMatchIn(transcript)) return transcript
        val names = savedLocations.map { it.normalizedSpeech() }.filter { it.isNotBlank() && it in speech }
        val name = names.maxByOrNull { it.length } ?: return transcript
        // A shorter overlapping name (교사실 in 정보 교사실) belongs to the longer match.
        val rest = speech.replaceFirst(name, "")
        if (names.count { it == name } != 1 || names.any { it in rest } ||
            HOME_BASE_ALIASES.any { it in rest }) return transcript
        for (sentence in sentences) {
            val compact = sentence.normalizedSpeech()
            val start = compact.indexOf(name)
            if (start < 0) continue
            val raw = compact.substring(start)
            // STT also transcribes 가 줘 as 가죠. Never reinterpret a question this way.
            val phrase = if (raw.endsWith("가죠") && '?' !in transcript && '？' !in transcript) {
                raw.dropLast(2) + "가줘"
            } else raw
            val ending = phrase.removePrefix(name)
            if (ending !in KOREAN_NAVIGATION_SUFFIXES ||
                (!ending.endsWith("줘") && !ending.endsWith("세요"))) continue
            // Do not turn an unknown place (신교무실) into 교무실.
            val offset = sentence.indices.filter { sentence[it].isLetterOrDigit() }.getOrNull(start) ?: continue
            if (offset > 0 && sentence[offset - 1].isLetterOrDigit() &&
                CALL_WORDS.none(compact.take(start)::endsWith)) continue
            return phrase
        }
        return transcript
    }

    /** "테미야 따라와" is the same command as "따라와"; the call word is not part of it. */
    private fun String.withoutCallWord(): String {
        val callWord = CALL_WORDS.firstOrNull(::startsWith) ?: return this
        return removePrefix(callWord)
    }

    private fun String.isNegatedMovement(): Boolean {
        if (this in STOP_FOLLOWING_COMMANDS) return true
        // "그만 따라와 줄래?", "그만 움직여": "stop" in front of any movement request.
        if (startsWith("그만") && STOP_PREFIXED_MOVEMENTS.any(removePrefix("그만")::startsWith)) return true
        val ending = NEGATION_ENDINGS.firstOrNull(::endsWith) ?: return false
        val stem = dropLast(ending.length)
        return MOVEMENT_STEMS.any(stem::endsWith)
    }

    private fun extractNavigationTarget(normalized: String): String? {
        val englishPrefix = ENGLISH_NAVIGATION_PREFIXES.firstOrNull(normalized::startsWith)
        if (englishPrefix != null) {
            return normalized.removePrefix(englishPrefix).removePrefix("the").ifBlank { null }
        }

        val suffix = KOREAN_NAVIGATION_SUFFIXES.firstOrNull(normalized::endsWith) ?: return null
        // "나를 도서관으로 데려다줘": who is being taken is not part of the place name.
        val target = normalized.dropLast(suffix.length)
        val person = PERSON_PREFIXES.firstOrNull(target::startsWith)
        return (if (person != null) target.removePrefix(person) else target).ifBlank { null }
    }

    private fun String.normalizedSpeech(): String =
        lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    private companion object {
        val SENTENCE_END = Regex("[.!。！]+")
        val QUOTED = Regex("[“”‘’「」'\"]|[.!。！]\\s*(?:라고|하고|라는|하지|말고|취소)")
        val BLOCK_CONTEXT = Regex(
            "멈춰|정지|스톱|그만|취소|아니야|아니고|말고|지마|지말|안가|안돼|하지않|라고|라는말|예를들|인용|따라와|어떻게|왜|언제|누가",
        )
        // Longest first. Spellings speech-to-text uses for "테미야" (see CallWord in ai-guide-client).
        val CALL_WORDS = listOf(
            "헤이테미야", "하이테미야", "heytemi", "hitemi", "헤이테미", "하이테미",
            "테미이야", "테미야", "테미아", "테미여", "태미야", "테민아", "temi", "테미", "태미",
        )

        val STOP_FOLLOWING_COMMANDS = setOf(
            "그만따라와", "그만따라와줘", "그만따라오세요", "그만따라와요",
            "따라오기그만", "따라오기중지", "따라오기멈춰", "따라가기그만", "따라가기중지", "따라가기멈춰",
            "따라가기종료", "따라오는거그만", "따라오는거멈춰", "그만해", "그만해줘", "그만하세요",
            "움직이지마", "가만히있어", "가만히있어줘", "가만히있으세요", "제자리에있어", "제자리에있어줘",
            "dontfollowme", "stopfollowingme", "stopfollowing",
        )

        val STOP_PREFIXED_MOVEMENTS = listOf("따라", "쫓아", "움직", "돌아다니", "이동", "가", "와")

        // A negated imperative ("~지 마", "~지 말아 줘"), longest first.
        val NEGATION_ENDINGS = listOf(
            "지말아주세요", "지말아줄래", "지마세요", "지말아줘", "지말아요", "지마라", "지말아", "지말고", "지마요", "지마",
        )

        // Verb stems that make the robot's body move; "오지 마", "가지 마", "따라오지 마" etc.
        val MOVEMENT_STEMS = listOf(
            "따라오", "따라가", "쫓아오", "다가오", "움직이", "이동하", "돌아다니", "오", "가",
        )

        val PERSON_PREFIXES = listOf("나를", "저를", "날", "우리를", "저희를")

        val STOP_COMMANDS = setOf(
            "멈춰",
            "멈춰줘",
            "멈춰주세요",
            "멈추세요",
            "정지",
            "정지해",
            "정지해줘",
            "정지해주세요",
            "정지하세요",
            "이동멈춰",
            "이동을멈춰",
            "주행정지",
            "그만",
            "스톱",
            "stop",
            "stopmoving",
            "halt",
        )

        val FOLLOW_COMMANDS = setOf(
            "따라와",
            "따라와줘",
            "따라와주세요",
            "따라오세요",
            "나를따라와",
            "나를따라와줘",
            "나를따라오세요",
            "저를따라와",
            "저를따라오세요",
            "따라가기시작",
            "followme",
            "startfollowingme",
        )

        val DIRECT_HOME_COMMANDS = setOf(
            "홈베이스로",
            // Observed on the target temi V3 when "홈베이스로" was spoken.
            "본베이스로",
            "충전해",
            "충전해줘",
            "충전해주세요",
            "충전하러가",
            "충전하러가줘",
            "충전하러가주세요",
            "충전하러가세요",
            "홈베이스로복귀해",
            "홈베이스로복귀해줘",
            "홈베이스로돌아가",
            "홈베이스로돌아가줘",
            "returnhome",
            "returntohomebase",
            "gobacktohomebase",
        )

        val HOME_BASE_ALIASES = setOf(
            "홈베이스",
            // Keep ASR recovery explicit: broad fuzzy matching is unsafe for movement commands.
            "본베이스",
            "충전기",
            "충전소",
            "충전도크",
            "충전스테이션",
            "도킹스테이션",
            "homebase",
        )

        val ENGLISH_NAVIGATION_PREFIXES = listOf(
            "pleasetakemeto",
            "takemeto",
            "bringmeto",
            "guidemeto",
            "pleasemoveto",
            "pleasegoto",
            "moveto",
            "goto",
        )

        // Longest suffixes must be checked first.
        val KOREAN_NAVIGATION_SUFFIXES = listOf(
            // "도서관으로 데려다줘 / 데려와줘 / 안내해줘": temi guides the speaker there.
            "으로데려다주세요",
            "까지데려다주세요",
            "로데려다주세요",
            "에데려다주세요",
            "으로데려와주세요",
            "까지데려와주세요",
            "로데려와주세요",
            "으로데려가주세요",
            "까지데려가주세요",
            "로데려가주세요",
            "으로안내해주세요",
            "까지안내해주세요",
            "로안내해주세요",
            "으로데려다줄래",
            "로데려다줄래",
            "으로데려다줘",
            "까지데려다줘",
            "로데려다줘",
            "에데려다줘",
            "으로데려와줘",
            "까지데려와줘",
            "로데려와줘",
            "으로데려가줘",
            "까지데려가줘",
            "로데려가줘",
            "에데려가줘",
            "으로안내해줘",
            "까지안내해줘",
            "로안내해줘",
            "으로데려와",
            "로데려와",
            "으로데려가",
            "로데려가",
            "데려다주세요",
            "데려다줘",
            "으로이동해주세요",
            "까지이동해주세요",
            "로이동해주세요",
            "에이동해주세요",
            "으로이동하세요",
            "까지이동하세요",
            "로이동하세요",
            "에이동하세요",
            "으로이동해줘",
            "까지이동해줘",
            "로이동해줘",
            "에이동해줘",
            "으로가주세요",
            "까지가주세요",
            "로가주세요",
            "에가주세요",
            "으로가세요",
            "까지가세요",
            "로가세요",
            "에가세요",
            "으로돌아가줘",
            "로돌아가줘",
            "으로복귀해줘",
            "로복귀해줘",
            "으로돌아가세요",
            "로돌아가세요",
            "으로복귀하세요",
            "로복귀하세요",
            "으로이동해",
            "까지이동해",
            "로이동해",
            "에이동해",
            "으로가줘",
            "까지가줘",
            "로가줘",
            "에가줘",
            "으로돌아가",
            "로돌아가",
            "으로복귀해",
            "로복귀해",
            "으로가",
            "까지가",
            "로가",
            "에가",
            "이동해주세요",
            "이동하세요",
            "이동해줘",
            "가주세요",
            "가세요",
            "이동해",
            "가줘",
        )
    }
}

/** Executes a parsed command while keeping the delivery mission state consistent. */
class HandleVoiceCommandUseCase(
    private val interpreter: VoiceCommandInterpreter,
    private val deliveryCoordinator: DeliveryCoordinator,
    private val robotGateway: RobotGateway,
) {
    fun commandPhrase(transcript: String): String =
        interpreter.commandPhrase(transcript, robotGateway.savedLocations.value)

    fun interpret(transcript: String): VoiceCommandInterpretation =
        interpreter.interpret(transcript, robotGateway.savedLocations.value)

    operator fun invoke(
        transcript: String,
        movementControlsEnabled: Boolean,
    ): VoiceCommandResult {
        var interpretation = interpreter.interpret(transcript, robotGateway.savedLocations.value)
        if (interpretation is VoiceCommandInterpretation.NotACommand) {
            return VoiceCommandResult.NotACommand
        }

        val initiallyMatched = interpretation as? VoiceCommandInterpretation.Matched
        val isSafetyStop = initiallyMatched?.command == VoiceRobotCommand.StopMovement
        if (!isSafetyStop && !movementControlsEnabled) {
            return VoiceCommandResult.Rejected(
                "음성 주행 명령을 사용하려면 기능 설정에서 배부·주행 제어 기능을 켜 주세요.",
            )
        }

        if (interpretation is VoiceCommandInterpretation.UnknownDestination) {
            val refreshFailure = runCatching { robotGateway.refreshRobotState() }.exceptionOrNull()
            if (refreshFailure != null) {
                return VoiceCommandResult.Failed(
                    "temi 저장 위치를 확인하지 못했습니다: ${refreshFailure.safeMessage()}",
                )
            }
            if (!robotGateway.isReady.value) {
                return VoiceCommandResult.Rejected("temi 연결이 준비된 뒤 다시 말씀해 주세요.")
            }
            interpretation = interpreter.interpret(transcript, robotGateway.savedLocations.value)
            if (interpretation is VoiceCommandInterpretation.UnknownDestination) {
                return VoiceCommandResult.Rejected(
                    "지도에서 목적지를 찾지 못했어요. 테미야, 장소 이름, 가 줘 순서로 다시 말씀해 주세요.",
                )
            }
        }

        val command = (interpretation as? VoiceCommandInterpretation.Matched)?.command
            ?: return VoiceCommandResult.NotACommand
        if (command == VoiceRobotCommand.StopMovement) return stopMovement()
        return startMotion(command)
    }

    /**
     * Runs the command the AI router chose, without matching the spoken sentence against the
     * phrase list. Stop always runs; movement still needs the setting, a ready temi and a
     * place that exists on the map.
     */
    fun execute(command: VoiceRobotCommand, movementControlsEnabled: Boolean): VoiceCommandResult {
        if (command == VoiceRobotCommand.StopMovement) return stopMovement()
        if (!movementControlsEnabled) {
            return VoiceCommandResult.Rejected(
                "음성 주행 명령을 사용하려면 기능 설정에서 배부·주행 제어 기능을 켜 주세요.",
            )
        }
        if (command !is VoiceRobotCommand.GoToSavedLocation) return startMotion(command)

        val refreshFailure = runCatching { robotGateway.refreshRobotState() }.exceptionOrNull()
        if (refreshFailure != null) {
            return VoiceCommandResult.Failed(
                "temi 저장 위치를 확인하지 못했습니다: ${refreshFailure.safeMessage()}",
            )
        }
        val resolved = interpreter.resolveLocation(command.location, robotGateway.savedLocations.value)
            ?: return VoiceCommandResult.Rejected(
                "지도에서 ${command.location} 위치를 찾지 못했어요. 저장된 장소 이름으로 다시 말씀해 주세요.",
            )
        return startMotion(resolved)
    }

    private fun startMotion(command: VoiceRobotCommand): VoiceCommandResult {
        val refreshFailure = runCatching { robotGateway.refreshRobotState() }.exceptionOrNull()
        if (refreshFailure != null) {
            return VoiceCommandResult.Failed(
                "temi 상태를 확인하지 못했습니다: ${refreshFailure.safeMessage()}",
            )
        }
        if (!robotGateway.isReady.value) {
            return VoiceCommandResult.Rejected("temi 연결이 준비된 뒤 다시 말씀해 주세요.")
        }
        if (deliveryCoordinator.state.value.phase == DeliveryPhase.EMERGENCY_STOPPED) {
            return VoiceCommandResult.Rejected(
                "긴급 정지 상태입니다. 주변 안전을 확인하고 화면에서 새 작업 준비를 누른 뒤 이동해 주세요.",
            )
        }

        return executeMotion(command)
    }

    private fun stopMovement(): VoiceCommandResult {
        val stopFailure = runCatching {
            if (deliveryCoordinator.state.value.phase.isVoiceControllableMission()) {
                deliveryCoordinator.emergencyStop()
                val stateAfterStop = deliveryCoordinator.state.value
                check(stateAfterStop.phase == DeliveryPhase.EMERGENCY_STOPPED) {
                    stateAfterStop.failure?.description ?: "temi 정지 명령을 처리하지 못했습니다."
                }
            } else {
                robotGateway.stopMovement()
            }
        }.exceptionOrNull()

        if (stopFailure != null) {
            return VoiceCommandResult.Failed(
                "temi를 정지하지 못했습니다. 주변 안전을 확인해 주세요: ${stopFailure.safeMessage()}",
            )
        }

        val warning = speakWarning("이동을 정지했습니다.")
        return VoiceCommandResult.Executed(
            command = VoiceRobotCommand.StopMovement,
            message = "음성 정지 명령을 실행했습니다.",
            warning = warning,
        )
    }

    private fun executeMotion(command: VoiceRobotCommand): VoiceCommandResult {
        if (deliveryCoordinator.state.value.phase.requiresCancellationForVoiceMotion()) {
            deliveryCoordinator.cancel()
            val stateAfterCancel = deliveryCoordinator.state.value
            if (stateAfterCancel.phase != DeliveryPhase.CANCELLED) {
                val reason = stateAfterCancel.failure?.description
                    ?: "기존 배부 작업을 정지하지 못했습니다."
                return VoiceCommandResult.Failed(
                    "기존 작업을 안전하게 정지하지 못해 음성 이동 명령을 실행하지 않았습니다: $reason",
                )
            }
        } else {
            val stopFailure = runCatching { robotGateway.stopMovement() }.exceptionOrNull()
            if (stopFailure != null) {
                return VoiceCommandResult.Failed(
                    "기존 움직임을 안전하게 정지하지 못해 새 음성 명령을 실행하지 않았습니다: " +
                        stopFailure.safeMessage(),
                )
            }
        }

        val confirmation = when (command) {
            VoiceRobotCommand.GoToHomeBase -> "홈베이스로 이동합니다."
            is VoiceRobotCommand.GoToSavedLocation -> "${command.location} 위치로 이동합니다."
            VoiceRobotCommand.FollowMe -> "따라가기 모드를 시작합니다."
            VoiceRobotCommand.StopMovement -> error("Stop is handled before motion execution")
        }
        val speechWarning = speakWarning(confirmation)
        val movementFailure = runCatching {
            when (command) {
                VoiceRobotCommand.GoToHomeBase -> robotGateway.navigateTo(
                    destination = Destination.SavedLocation(
                        name = HOME_BASE_LOCATION,
                        displayName = "홈베이스",
                    ),
                    speed = DeliverySpeed.VERY_SLOW,
                    highAccuracyArrival = true,
                )

                is VoiceRobotCommand.GoToSavedLocation -> robotGateway.navigateTo(
                    destination = Destination.SavedLocation(command.location),
                    speed = DeliverySpeed.VERY_SLOW,
                    highAccuracyArrival = true,
                )

                VoiceRobotCommand.FollowMe -> robotGateway.followMe(DeliverySpeed.VERY_SLOW)
                VoiceRobotCommand.StopMovement -> error("Stop is handled before motion execution")
            }
        }.exceptionOrNull()

        if (movementFailure != null) {
            return VoiceCommandResult.Failed(
                "음성 명령을 temi에 보내지 못했습니다: ${movementFailure.safeMessage()}",
            )
        }
        return VoiceCommandResult.Executed(
            command = command,
            message = "음성 명령을 보냈습니다: $confirmation",
            warning = speechWarning,
        )
    }

    private fun speakWarning(message: String): String? =
        runCatching { robotGateway.speak(message) }
            .exceptionOrNull()
            ?.let { "명령은 실행했지만 음성 확인을 출력하지 못했습니다: ${it.safeMessage()}" }

    private fun DeliveryPhase.requiresCancellationForVoiceMotion(): Boolean =
        this == DeliveryPhase.NAVIGATING ||
            this == DeliveryPhase.WAITING_FOR_PICKUP ||
            this == DeliveryPhase.RETURNING ||
            this == DeliveryPhase.FAILED

    private fun DeliveryPhase.isVoiceControllableMission(): Boolean =
        requiresCancellationForVoiceMotion() || this == DeliveryPhase.EMERGENCY_STOPPED

    private fun Throwable.safeMessage(): String = message ?: javaClass.simpleName

    private companion object {
        const val HOME_BASE_LOCATION = "home base"
    }
}
