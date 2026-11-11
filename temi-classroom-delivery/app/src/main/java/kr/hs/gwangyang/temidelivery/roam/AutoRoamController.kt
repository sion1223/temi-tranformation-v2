package kr.hs.gwangyang.temidelivery.roam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.NavigationEvent
import kr.hs.gwangyang.temidelivery.domain.NavigationStatus
import kr.hs.gwangyang.temidelivery.domain.RobotGateway

data class BatteryStatus(val percent: Int, val charging: Boolean)

data class AutoRoamConfig(
    /** No touch, voice, person or mission for this long before temi starts patrolling. */
    val idleBeforeRoamMillis: Long = 60_000L,
    /** Pause at each saved location so students can see temi has arrived. */
    val dwellMillis: Long = 15_000L,
    /** Wait before trying the next location after temi gives up on one. */
    val abortBackoffMillis: Long = 30_000L,
    val maxConsecutiveAborts: Int = 3,
    /** Below this, temi stops patrolling and returns to its charger. */
    val lowBatteryPercent: Int = 20,
    /** While charging, temi waits on the charger until it reaches this level. */
    val resumeBatteryPercent: Int = 40,
    val speed: DeliverySpeed = DeliverySpeed.VERY_SLOW,
    /** A leg with neither COMPLETE nor ABORT after this long is treated as failed and stopped. */
    val legTimeoutMillis: Long = 300_000L,
)

enum class RoamPhase {
    /** Turned off in settings. */
    OFF,
    /** Something else owns the robot (mission, voice, admin screen, app in background). */
    BLOCKED,
    /** Counting down the idle time before patrol starts. */
    WAITING,
    MOVING,
    DWELLING,
    GOING_HOME,
    CHARGING,
    /** Someone pressed Stop; patrol stays off until they resume it. */
    HALTED,
}

data class AutoRoamState(
    val phase: RoamPhase = RoamPhase.OFF,
    val target: String? = null,
    val nextTarget: String? = null,
    val visited: Int = 0,
    val stops: Int = 0,
    val secondsUntilStart: Int? = null,
    val message: String = "자율 순찰이 꺼져 있어요",
    val battery: BatteryStatus? = null,
)

/**
 * Patrols temi's saved locations at walking-aid speed when nobody is using it.
 *
 * Single-threaded: every call must come from the main thread (the app scope is Main.immediate).
 * Only this class's own goTo requests are tracked; delivery missions keep full control because
 * roaming yields (without stopping the robot) as soon as a mission is active.
 */
class AutoRoamController(
    private val robot: RobotGateway,
    private val now: () -> Long = System::currentTimeMillis,
    private val config: AutoRoamConfig = AutoRoamConfig(),
) {
    private val _state = MutableStateFlow(AutoRoamState())
    val state: StateFlow<AutoRoamState> = _state.asStateFlow()

    private var enabled = false
    private var foreground = false
    private var listening = false
    private var adminOpen = false
    private var missionBusy = false
    private var halted = false
    private var haltMessage = "멈춤 버튼이 눌렸어요"
    private var battery: BatteryStatus? = null

    private var lastActivityAt = now()
    private var moving = false
    private var goingHome = false
    private var target: String? = null
    private var dwellUntil: Long? = null
    private var visited = 0
    private var nextIndex = 0
    private var consecutiveAborts = 0
    private var offMap = false
    private var legStartedAt: Long? = null

    fun start(scope: CoroutineScope) {
        scope.launch { robot.navigationEvents.collect(::onNavigationEvent) }
        scope.launch {
            while (isActive) {
                tick()
                delay(TICK_MILLIS)
            }
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (!value) yieldControl(stopRobot = true)
        lastActivityAt = now()
        tick()
    }

    /**
     * temi's own screens (navigation billboard, "can't reach" dialog) can cover the app while a
     * patrol leg runs, so losing the screen only blocks the next leg. The current leg keeps its
     * target and ends through temi's COMPLETE/ABORT event or the leg timeout.
     */
    fun setForeground(value: Boolean) {
        foreground = value
        lastActivityAt = now()
        tick()
    }

    fun setListening(value: Boolean) {
        if (listening == value) return
        listening = value
        if (value) yieldControl(stopRobot = true)
        lastActivityAt = now()
        tick()
    }

    fun setAdminOpen(value: Boolean) {
        if (adminOpen == value) return
        adminOpen = value
        if (value) yieldControl(stopRobot = true)
        lastActivityAt = now()
        tick()
    }

    /** A mission drives the robot itself; never send stopMovement over its goTo. */
    fun setMissionBusy(value: Boolean) {
        if (missionBusy == value) return
        missionBusy = value
        if (value) yieldControl(stopRobot = false)
        lastActivityAt = now()
        tick()
    }

    fun onBattery(status: BatteryStatus?) {
        battery = status
        publish()
    }

    /** Screen touch, wake word or a person stepping up to temi. */
    fun onUserActivity() {
        lastActivityAt = now()
        if (moving || goingHome || dwellUntil != null) yieldControl(stopRobot = true)
        tick()
    }

    fun halt(message: String = "멈춤 버튼이 눌렸어요") {
        halted = true
        haltMessage = message
        yieldControl(stopRobot = true)
        tick()
    }

    fun resume() {
        halted = false
        consecutiveAborts = 0
        lastActivityAt = now()
        tick()
    }

    fun tick() {
        val started = legStartedAt
        if ((moving || goingHome) && started != null && now() - started >= config.legTimeoutMillis) {
            // No COMPLETE or ABORT from temi: stop rather than drive on unobserved.
            yieldControl(stopRobot = true)
            recordFailedMove("temi가 이동을 끝내지 못해서 순찰을 멈췄어요")
            lastActivityAt = now()
        }
        val ready = robot.isReady.value
        val blocked = !foreground || listening || adminOpen || missionBusy || !ready
        val dwell = dwellUntil
        when {
            !enabled || halted || blocked -> Unit
            moving || goingHome -> Unit
            needsCharger() -> {
                if (now() - lastActivityAt >= HOME_IDLE_MILLIS && onMap()) goHome()
            }
            isChargingBelowResume() -> Unit
            dwell != null -> if (now() >= dwell && onMap()) goNext()
            now() - lastActivityAt >= config.idleBeforeRoamMillis -> if (onMap()) goNext()
        }
        publish()
    }

    /**
     * temi answers a goTo from outside its map with a full-screen error, so check first and wait
     * another idle period instead. An unknown pose is allowed; temi reports that case itself.
     */
    private fun onMap(): Boolean {
        offMap = runCatching { robot.currentPose()?.isInMapArea }.getOrNull() == false
        if (offMap) {
            lastActivityAt = now()
            dwellUntil = null
        }
        return !offMap
    }

    private fun recordFailedMove(haltText: String) {
        consecutiveAborts += 1
        if (consecutiveAborts >= config.maxConsecutiveAborts) {
            halted = true
            haltMessage = haltText
            target = null
        }
    }

    internal fun onNavigationEvent(event: NavigationEvent) {
        val expected = target ?: return
        if (!(moving || goingHome) || !event.location.equals(expected, ignoreCase = true)) return
        when (event.status) {
            NavigationStatus.COMPLETE -> {
                consecutiveAborts = 0
                moving = false
                legStartedAt = null
                if (goingHome) {
                    goingHome = false
                    target = null
                } else {
                    visited += 1
                    dwellUntil = now() + config.dwellMillis
                }
            }

            NavigationStatus.ABORT -> {
                moving = false
                if (goingHome) {
                    goingHome = false
                    target = null
                    lastActivityAt = now()
                } else {
                    recordFailedMove("길이 막혀서 순찰을 멈췄어요")
                    dwellUntil = if (halted) null else now() + config.abortBackoffMillis
                }
            }

            else -> Unit
        }
        publish()
    }

    private fun goNext() {
        val stops = patrolStops()
        if (stops.isEmpty()) {
            dwellUntil = null
            return
        }
        if (nextIndex >= stops.size) nextIndex = 0
        var candidate = stops[nextIndex]
        if (stops.size > 1 && candidate.equals(target, ignoreCase = true)) {
            nextIndex = (nextIndex + 1) % stops.size
            candidate = stops[nextIndex]
        }
        nextIndex = (nextIndex + 1) % stops.size
        dwellUntil = null
        navigate(candidate, home = false)
    }

    private fun goHome() {
        val home = robot.savedLocations.value.firstOrNull { it.isHomeBase() } ?: return
        dwellUntil = null
        navigate(home, home = true)
    }

    private fun navigate(location: String, home: Boolean) {
        target = location
        runCatching {
            robot.navigateTo(Destination.SavedLocation(location), config.speed, highAccuracyArrival = home)
        }.onSuccess {
            moving = !home
            goingHome = home
            legStartedAt = now()
        }.onFailure {
            moving = false
            goingHome = false
            dwellUntil = now() + config.abortBackoffMillis
        }
    }

    private fun yieldControl(stopRobot: Boolean) {
        val wasDriving = moving || goingHome
        moving = false
        goingHome = false
        dwellUntil = null
        legStartedAt = null
        if (stopRobot && wasDriving) runCatching { robot.stopMovement() }
    }

    private fun needsCharger(): Boolean {
        val b = battery ?: return false
        return !b.charging && b.percent <= config.lowBatteryPercent &&
            robot.savedLocations.value.any { it.isHomeBase() }
    }

    private fun isChargingBelowResume(): Boolean {
        val b = battery ?: return false
        return b.charging && b.percent < config.resumeBatteryPercent
    }

    private fun patrolStops(): List<String> = robot.savedLocations.value.filterNot { it.isHomeBase() }

    private fun publish() {
        val stops = patrolStops()
        val nextName = if (stops.isEmpty()) null else stops[nextIndex % stops.size]
        val ready = robot.isReady.value
        val idleLeft = (config.idleBeforeRoamMillis - (now() - lastActivityAt)).coerceAtLeast(0)
        val phase = when {
            !enabled -> RoamPhase.OFF
            halted -> RoamPhase.HALTED
            missionBusy || listening || adminOpen || !foreground || !ready -> RoamPhase.BLOCKED
            goingHome -> RoamPhase.GOING_HOME
            moving -> RoamPhase.MOVING
            dwellUntil != null -> RoamPhase.DWELLING
            isChargingBelowResume() -> RoamPhase.CHARGING
            else -> RoamPhase.WAITING
        }
        val secondsLeft = ((idleLeft + 999) / 1000).toInt()
        val message = when (phase) {
            RoamPhase.OFF -> "자율 순찰이 꺼져 있어요"
            RoamPhase.HALTED -> haltMessage
            RoamPhase.BLOCKED -> when {
                !ready -> "temi 연결을 기다리고 있어요"
                missionBusy -> "배부 작업을 하는 중이에요"
                listening -> "말씀을 듣고 있어요"
                adminOpen -> "관리자 화면이 열려 있어요"
                else -> "앱이 화면에 없어서 순찰을 쉬어요"
            }
            RoamPhase.WAITING -> when {
                stops.isEmpty() -> "temi 지도에 저장된 위치가 없어요"
                offMap -> "temi가 지도 밖에 있어요. 지도 안으로 옮겨 주면 순찰해요"
                needsCharger() -> "배터리가 낮아서 곧 충전기로 돌아가요"
                else -> "가만히 있으면 ${secondsLeft}초 뒤에 순찰을 시작해요"
            }
            RoamPhase.MOVING -> "교실을 천천히 돌아다니고 있어요"
            RoamPhase.DWELLING -> "${target ?: "위치"}에 잠시 머무르는 중이에요"
            RoamPhase.GOING_HOME -> "배터리가 낮아서 충전기로 돌아가요"
            RoamPhase.CHARGING -> "충전 중이에요. ${config.resumeBatteryPercent}%가 되면 다시 순찰해요"
        }
        _state.value = AutoRoamState(
            phase = phase,
            target = target,
            nextTarget = nextName,
            visited = visited,
            stops = stops.size,
            secondsUntilStart = if (phase == RoamPhase.WAITING && stops.isNotEmpty() && !offMap && !needsCharger()) {
                secondsLeft
            } else {
                null
            },
            message = message,
            battery = battery,
        )
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val HOME_IDLE_MILLIS = 10_000L
    }
}

/** temi names its charging dock "home base"; schools sometimes rename it in Korean. */
internal fun String.isHomeBase(): Boolean {
    val n = trim().lowercase()
    return n == "home base" || n == "homebase" || n == "홈베이스" || n == "홈 베이스" || n == "충전기"
}
