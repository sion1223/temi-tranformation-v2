package kr.hs.gwangyang.temidelivery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

const val MIN_HEAD_ANGLE = -30
const val MAX_HEAD_ANGLE = 50
/** A front ultrasonic sensor on the screen still looks ahead within this many degrees of level. */
const val FRONT_SONAR_AIM_TOLERANCE = 5
const val HEAD_PAUSE_HOME_BASE = "홈베이스 복귀 중"
const val HEAD_PAUSE_PERSON_CAMERA = "카메라 사람 찾기 중"

data class HeadRobotSnapshot(
    val ready: Boolean = false,
    val settingsAllowed: Boolean = false,
    val angle: Int? = null,
    val tracking: Boolean = false,
    val detection: Boolean = false,
    val charging: Boolean = false,
    val greetMode: Boolean = false,
)

interface HeadControlRobot {
    fun snapshot(): HeadRobotSnapshot
    /** False while a requested switch out of Greet mode is still in progress. */
    fun setPersonTracking(enabled: Boolean): Boolean
    fun tiltTo(degrees: Int)
}

data class HeadControlState(
    val currentAngle: Int? = null,
    val tracking: Boolean? = null,
    val canControl: Boolean = false,
    val holdEnabled: Boolean = false,
    val targetAngle: Int = 0,
    val status: String = "temi 연결을 기다리는 중입니다.",
)

/** All calls run on the main thread. Only an explicit Apply/Tracking action clears a stop. */
class HeadControlController(
    private val robot: HeadControlRobot,
    private val readSettings: () -> FeatureSettings,
    private val saveSettings: (FeatureSettings) -> Unit,
    private val nowMillis: () -> Long,
    private val emergencyStopped: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(HeadControlState())
    val state: StateFlow<HeadControlState> = _state.asStateFlow()
    private var foreground = false
    private var stopped = false
    private val pauses = linkedSetOf<String>()
    private var pendingTracking = readSettings().personTrackingEnabled
    private var trackingRequestStartedAt: Long? = null
    private var lastCorrectionAt: Long? = null
    private var correctionAttempts = 0
    private var correctionFailed = false
    /** A guarded goTo is held or driving (see [setNavigating]). */
    private var navigating = false
    private var levelAttempts = 0
    private var lastLevelAt: Long? = null
    private var levelFailed = false

    fun setForeground(value: Boolean) {
        foreground = value
        tick()
    }

    fun setPaused(reason: String, paused: Boolean) {
        if (paused) pauses.add(reason) else pauses.remove(reason)
    }

    /**
     * Whether a guarded goTo is held or driving. With [FeatureSettings.frontSonarOnScreen] the
     * screen is then kept at 0° whatever the saved hold says, so the front sensor looks ahead;
     * each new trip gets fresh correction attempts.
     */
    fun setNavigating(value: Boolean) {
        if (value == navigating) return
        navigating = value
        if (value) {
            levelAttempts = 0
            lastLevelAt = null
            levelFailed = false
        }
        tick()
    }

    fun pauseAfterStop() {
        stopped = true
        pendingTracking = null
        trackingRequestStartedAt = null
    }

    fun applyAngle(degrees: Int): Result<Unit> = runCatching {
        require(degrees in MIN_HEAD_ANGLE..MAX_HEAD_ANGLE) { "각도는 −30°~+50°로 입력해 주세요." }
        checkActionAllowed()
        saveSettings(readSettings().copy(
            headAngleHoldEnabled = true,
            headAngleDegrees = degrees,
            personTrackingEnabled = false,
        ))
        pendingTracking = false
        trackingRequestStartedAt = null
        restartCorrections()
        tick()
    }

    fun releaseAngle() {
        saveSettings(readSettings().copy(headAngleHoldEnabled = false))
        // Releasing the head never turns on automatic tracking or starts body movement.
        pendingTracking = null
        trackingRequestStartedAt = null
        tick()
    }

    fun setPersonTracking(enabled: Boolean): Result<Unit> = runCatching {
        checkActionAllowed(allowWhilePaused = !enabled)
        val settings = readSettings()
        saveSettings(settings.copy(
            headAngleHoldEnabled = if (enabled) false else settings.headAngleHoldEnabled,
            personTrackingEnabled = enabled,
        ))
        pendingTracking = enabled
        trackingRequestStartedAt = null
        if (enabled) restartCorrections()
        tick()
    }

    fun tick() {
        val settings = readSettings()
        _state.value = _state.value.copy(
            holdEnabled = settings.headAngleHoldEnabled,
            targetAngle = settings.headAngleDegrees,
        )
        if (settings.frontSonarOnScreen && navigating) {
            // Safety, not a screen preference: runs with the app in the background as well.
            runCatching { keepScreenLevelForSonar() }.onFailure {
                _state.value = _state.value.copy(currentAngle = null, tracking = null)
                publish("화면 0° 고정 실패: ${it.message ?: "연결을 확인해 주세요."}", canControl = false)
            }
            return
        }
        if (!foreground) {
            publish("앱 화면을 벗어나 각도 보정을 일시 중지했습니다.", canControl = false)
            return
        }
        runCatching { updateRobot(settings) }.onFailure {
            // A failed read must never look like an angle of zero or a successful application.
            _state.value = _state.value.copy(currentAngle = null, tracking = null)
            publish("머리 상태 확인·제어 실패: ${it.message ?: "연결을 확인해 주세요."}", canControl = false)
        }
    }

    private fun updateRobot(settings: FeatureSettings) {
        var snapshot = robot.snapshot()
        if (!snapshot.ready) {
            _state.value = _state.value.copy(currentAngle = null, tracking = null)
            publish("temi 연결을 기다리는 중입니다.", canControl = false)
            return
        }
        _state.value = _state.value.copy(
            currentAngle = snapshot.angle,
            tracking = snapshot.tracking,
            canControl = snapshot.settingsAllowed,
        )
        if (!snapshot.settingsAllowed) {
            publish("머리·사람 추적 제어에는 temi Settings 권한이 필요합니다.")
            return
        }
        val paused = pauseMessage(snapshot)
        // Explicit Off remains available during a safety stop; it cannot resume tilt.
        if (paused != null && pendingTracking != false) {
            publish(paused)
            return
        }
        pendingTracking?.let { desired ->
            val startedAt = trackingRequestStartedAt ?: nowMillis().also { trackingRequestStartedAt = it }
            if (nowMillis() - startedAt >= 5_000L) {
                pendingTracking = null
                trackingRequestStartedAt = null
                publish("인사 모드를 종료하지 못했습니다. 테미 모드를 확인하고 다시 눌러 주세요.")
                return
            }
            if (!robot.setPersonTracking(desired)) {
                publish("인사 모드를 종료하고 머리 제어를 준비하는 중입니다.")
                return
            }
            pendingTracking = null
            trackingRequestStartedAt = null
            snapshot = robot.snapshot()
            check(snapshot.ready) { "temi 연결이 끊겼습니다." }
            _state.value = _state.value.copy(tracking = snapshot.tracking, currentAngle = snapshot.angle)
        }
        pauseMessage(snapshot)?.let { publish(it); return }
        if (snapshot.greetMode) {
            publish("인사 모드에서는 각도 유지·추적 버튼을 눌러 기본 모드로 전환해 주세요.")
            return
        }
        if (!settings.headAngleHoldEnabled) {
            val desired = settings.personTrackingEnabled
            publish(if (desired != null && snapshot.tracking != desired) {
                "사람 추적 변경이 확인되지 않았습니다. temi 모드·권한을 확인한 뒤 다시 눌러 주세요."
            } else "각도 유지 꺼짐")
            return
        }
        if (snapshot.tracking || snapshot.detection) {
            publish("사람 추적이 해제되지 않아 각도를 보정하지 않습니다. 인사 모드를 끄고 다시 적용해 주세요.")
            return
        }
        check(settings.headAngleDegrees in MIN_HEAD_ANGLE..MAX_HEAD_ANGLE) { "저장된 머리 각도가 허용 범위를 벗어났습니다." }
        val current = snapshot.angle
        check(current != null && current in MIN_HEAD_ANGLE..MAX_HEAD_ANGLE) { "현재 머리 각도를 읽지 못했습니다." }
        if (correctionFailed) {
            publish("목표 각도에 도달하지 못해 보정을 중단했습니다. 상태를 확인하고 다시 적용해 주세요.")
            return
        }
        if (abs(current - settings.headAngleDegrees) <= ANGLE_TOLERANCE) {
            correctionAttempts = 0
            publish("각도 유지 중 (허용 오차 ±2°)")
            return
        }
        val now = nowMillis()
        val last = lastCorrectionAt
        if (last == null || now - last >= CORRECTION_INTERVAL_MILLIS) {
            if (correctionAttempts >= MAX_CORRECTION_ATTEMPTS) {
                correctionFailed = true
                publish("목표 각도에 도달하지 못해 보정을 중단했습니다. 상태를 확인하고 다시 적용해 주세요.")
                return
            }
            lastCorrectionAt = now
            correctionAttempts += 1
            robot.tiltTo(settings.headAngleDegrees)
        }
        publish("선택한 각도로 이동 중입니다.")
    }

    private fun keepScreenLevelForSonar() {
        val snapshot = robot.snapshot()
        if (!snapshot.ready) {
            _state.value = _state.value.copy(currentAngle = null, tracking = null)
            publish("temi 연결을 기다리는 중입니다.", canControl = false)
            return
        }
        _state.value = _state.value.copy(
            currentAngle = snapshot.angle,
            tracking = snapshot.tracking,
            canControl = snapshot.settingsAllowed,
        )
        if (!snapshot.settingsAllowed) {
            publish("이동 중 화면 0° 고정에는 temi Settings 권한이 필요합니다.")
            return
        }
        levelPauseMessage(snapshot)?.let { publish(it); return }
        val current = checkNotNull(snapshot.angle) { "현재 머리 각도를 읽지 못했습니다." }
        if (abs(current) <= ANGLE_TOLERANCE) {
            levelAttempts = 0
            publish("이동 중 화면 0° 고정 (앞 초음파 센서)")
            return
        }
        if (levelFailed) {
            publish("화면을 0°로 맞추지 못해 temi가 출발하지 않고 기다립니다.")
            return
        }
        val now = nowMillis()
        val last = lastLevelAt
        if (last == null || now - last >= CORRECTION_INTERVAL_MILLIS) {
            if (levelAttempts >= MAX_CORRECTION_ATTEMPTS) {
                levelFailed = true
                publish("화면을 0°로 맞추지 못해 temi가 출발하지 않고 기다립니다.")
                return
            }
            lastLevelAt = now
            levelAttempts += 1
            robot.tiltTo(0)
        }
        publish("앞 초음파 센서를 위해 화면을 0°로 맞추는 중입니다.")
    }

    /**
     * The level hold ignores a user stop (a new trip must still look ahead), the home-base
     * return (the guard holds that leg too) and the person camera (it wants 0° as well).
     */
    private fun levelPauseMessage(snapshot: HeadRobotSnapshot): String? = when {
        emergencyStopped() -> "긴급 정지 중: 화면 0° 고정 일시 중지"
        snapshot.charging -> "충전 중: 화면 0° 고정 일시 중지"
        else -> pauses.firstOrNull { it != HEAD_PAUSE_HOME_BASE && it != HEAD_PAUSE_PERSON_CAMERA }
            ?.let { "$it: 화면 0° 고정 일시 중지" }
    }

    private fun checkActionAllowed(allowWhilePaused: Boolean = false) {
        check(foreground) { "앱 화면을 열고 다시 시도해 주세요." }
        val snapshot = robot.snapshot()
        check(snapshot.ready) { "temi 연결을 기다리는 중입니다." }
        check(snapshot.settingsAllowed) { "먼저 Kiosk 설정 시작에서 temi Settings 권한을 허용해 주세요." }
        if (!allowWhilePaused) {
            check(!emergencyStopped()) { "긴급 정지를 재설정한 뒤 다시 적용해 주세요." }
            check(pauses.isEmpty() && !snapshot.charging) { "따라가기·들기·충전 등 다른 동작을 끝낸 뒤 적용해 주세요." }
        }
    }

    private fun pauseMessage(snapshot: HeadRobotSnapshot): String? = when {
        emergencyStopped() -> "긴급 정지 중: 재설정 후 각도를 다시 적용해 주세요."
        stopped -> "정지 명령으로 각도 보정을 중단했습니다. 다시 적용하면 재개됩니다."
        snapshot.charging -> "충전 중: 각도 보정 일시 중지"
        pauses.isNotEmpty() -> "${pauses.first()}: 각도 보정 일시 중지"
        else -> null
    }

    private fun restartCorrections() {
        stopped = false
        correctionFailed = false
        correctionAttempts = 0
        lastCorrectionAt = null
    }

    private fun publish(message: String, canControl: Boolean = _state.value.canControl) {
        _state.value = _state.value.copy(status = message, canControl = canControl)
    }

    private companion object {
        const val ANGLE_TOLERANCE = 2
        const val CORRECTION_INTERVAL_MILLIS = 3_000L
        const val MAX_CORRECTION_ATTEMPTS = 4
    }
}
