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
    /** Cautious speed: right after temi sees an obstacle, and for the drive back to the charger. */
    val speed: DeliverySpeed = DeliverySpeed.VERY_SLOW,
    /** Patrol speed while temi's sensors report nothing in the way. */
    val clearSpeed: DeliverySpeed = DeliverySpeed.MEDIUM,
    /** After an obstacle, stay at [speed] until this long passes without another one. */
    val obstacleSlowMillis: Long = 20_000L,
    /** A leg with neither COMPLETE nor ABORT after this long is treated as failed and stopped. */
    val legTimeoutMillis: Long = 300_000L,
    /** Map laps: barely stop at each point so the lap looks like one continuous drive. */
    val waypointPauseMillis: Long = 500L,
    /** Map laps: an unreachable point is skipped quickly; the next one is close by. */
    val waypointAbortBackoffMillis: Long = 3_000L,
    /** If the map cannot be read, patrol saved locations and try the map again after this. */
    val loopRetryMillis: Long = 60_000L,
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
    /** Speed of the leg temi is driving, or the one the next leg will use. */
    val speed: DeliverySpeed = DeliverySpeed.VERY_SLOW,
    val obstacleNearby: Boolean = false,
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
    /** Builds one lap around temi's mapped area (off the main thread); null keeps saved-location patrol. */
    private val loopLoader: (suspend () -> List<LoopWaypoint>?)? = null,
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
    private var currentLeg: Destination? = null
    private var currentLegSpeed: DeliverySpeed? = null
    private var lastObstacleAt: Long? = null
    /** temi may abort the goal a slow-down replaced; ignore that one ABORT. */
    private var reissuedAt: Long? = null
    /** This leg already reached GOING, so a new CALCULATING means temi is re-planning around something. */
    private var legGoing = false

    private var scope: CoroutineScope? = null
    private var loop: List<LoopWaypoint> = emptyList()
    private var loopLoading = false
    private var loopRetryAt = 0L
    private var coordinateLeg = false

    fun start(scope: CoroutineScope) {
        this.scope = scope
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

    /** Someone is configuring temi on the admin screen; nothing should drive the robot then. */
    val adminScreenOpen: Boolean get() = adminOpen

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

    /**
     * temi's sensors saw something in the way. A patrol leg running at [AutoRoamConfig.clearSpeed]
     * is re-sent at the cautious speed right away; later legs stay slow until the path is clear.
     */
    fun onObstacle() {
        lastObstacleAt = now()
        val leg = currentLeg
        if (moving && leg != null && currentLegSpeed != config.speed) {
            runCatching { robot.navigateTo(leg, config.speed, highAccuracyArrival = false) }
                .onSuccess {
                    currentLegSpeed = config.speed
                    reissuedAt = now()
                    legGoing = false
                }
        }
        publish()
    }

    /**
     * temi's SDK has no obstacle event for goTo. It re-plans (GOING -> CALCULATING/REPOSING) when
     * something blocks the way, gives up with ABORT, or names the obstacle in the description.
     */
    private fun looksBlocked(event: NavigationEvent): Boolean = when (event.status) {
        NavigationStatus.CALCULATING, NavigationStatus.REPOSING -> legGoing
        NavigationStatus.ABORT -> true
        else -> event.description.contains("obstacle", ignoreCase = true) || event.description.contains("장애물")
    }

    private fun obstacleRecently(): Boolean =
        lastObstacleAt?.let { now() - it < config.obstacleSlowMillis } == true

    private fun legSpeed(home: Boolean): DeliverySpeed =
        if (home || obstacleRecently()) config.speed else config.clearSpeed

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
        if (!(moving || goingHome)) return
        // goToPosition reports no saved-location name, so a map-lap leg takes temi's next result.
        if (!coordinateLeg && !event.location.equals(expected, ignoreCase = true)) return
        if (looksBlocked(event)) {
            // A failed leg only slows the next ones; re-sending it would hide the ABORT below.
            if (event.status == NavigationStatus.ABORT) lastObstacleAt = now() else onObstacle()
        }
        when (event.status) {
            NavigationStatus.GOING -> legGoing = true

            NavigationStatus.COMPLETE -> {
                consecutiveAborts = 0
                moving = false
                legStartedAt = null
                if (goingHome) {
                    goingHome = false
                    target = null
                } else {
                    visited += 1
                    dwellUntil = now() + if (coordinateLeg) config.waypointPauseMillis else config.dwellMillis
                }
            }

            NavigationStatus.ABORT -> {
                val replaced = reissuedAt?.let { now() - it < REISSUE_ABORT_GRACE_MILLIS } == true
                reissuedAt = null
                if (replaced) return
                moving = false
                if (goingHome) {
                    goingHome = false
                    target = null
                    lastActivityAt = now()
                } else {
                    recordFailedMove("길이 막혀서 순찰을 멈췄어요")
                    val backoff = if (coordinateLeg) config.waypointAbortBackoffMillis else config.abortBackoffMillis
                    dwellUntil = if (halted) null else now() + backoff
                }
            }

            else -> Unit
        }
        publish()
    }

    private fun goNext() {
        if (needsLoop()) {
            requestLoop()
            return
        }
        if (loop.isNotEmpty()) {
            if (nextIndex >= loop.size) nextIndex = 0
            val index = nextIndex
            val point = loop[index]
            nextIndex = (nextIndex + 1) % loop.size
            dwellUntil = null
            navigateTo(
                Destination.Coordinate(point.x, point.y, point.yaw, displayName = waypointName(index)),
                waypointName(index),
                home = false,
            )
            // A new round: re-read the map in the background (temi may be on another floor's map
            // or the room was re-mapped) while this round's first leg already runs.
            if (index == 0 && visited > 0) refreshLoop()
            return
        }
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

    /** Waiting for the first map read; a failed read falls back to saved locations until the retry. */
    private fun needsLoop(): Boolean = loopLoader != null && loop.isEmpty() && (loopLoading || now() >= loopRetryAt)

    private fun requestLoop() {
        val loader = loopLoader ?: return
        val scope = scope ?: return
        if (loopLoading) return
        loopLoading = true
        scope.launch {
            val points = runCatching { loader() }.getOrNull().orEmpty()
            loopLoading = false
            loop = points
            nextIndex = 0
            if (points.isEmpty()) loopRetryAt = now() + config.loopRetryMillis
            tick()
        }
    }

    /** Forget the lap so the next patrol re-reads temi's map (it may have been edited). */
    fun reloadMap() {
        loop = emptyList()
        loopRetryAt = 0L
        nextIndex = 0
    }

    /** Swap in a fresh plan without interrupting the leg temi is driving now. */
    private fun refreshLoop() {
        val loader = loopLoader ?: return
        val scope = scope ?: return
        if (loopLoading) return
        loopLoading = true
        scope.launch {
            val points = runCatching { loader() }.getOrNull().orEmpty()
            loopLoading = false
            if (points.isEmpty()) return@launch
            // The new plan starts at temi's pose, i.e. at the point it is heading to now.
            loop = points
            nextIndex = 1 % points.size
            publish()
        }
    }

    private fun waypointName(index: Int): String {
        val zones = loop.maxOf { it.zone } + 1
        val point = "순찰 지점 ${index + 1}/${loop.size}"
        return if (zones > 1) "구역 ${loop[index].zone + 1} · $point" else point
    }

    private fun navigate(location: String, home: Boolean) =
        navigateTo(Destination.SavedLocation(location), location, home)

    private fun navigateTo(destination: Destination, label: String, home: Boolean) {
        target = label
        coordinateLeg = destination is Destination.Coordinate
        val speed = legSpeed(home)
        currentLeg = destination
        currentLegSpeed = speed
        reissuedAt = null
        legGoing = false
        runCatching {
            robot.navigateTo(destination, speed, highAccuracyArrival = home)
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
        val stops = if (loop.isNotEmpty()) loop.indices.map(::waypointName) else patrolStops()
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
                loopLoading -> "temi 지도를 읽고 순찰 경로를 만드는 중이에요"
                stops.isEmpty() -> "temi 지도에 저장된 위치가 없어요"
                offMap -> "temi가 지도 밖에 있어요. 지도 안으로 옮겨 주면 순찰해요"
                needsCharger() -> "배터리가 낮아서 곧 충전기로 돌아가요"
                else -> "가만히 있으면 ${secondsLeft}초 뒤에 순찰을 시작해요"
            }
            RoamPhase.MOVING -> if (loop.isNotEmpty()) "지도를 따라 교실을 한 바퀴 돌고 있어요" else "교실을 천천히 돌아다니고 있어요"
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
            speed = if ((moving || goingHome) && currentLegSpeed != null) currentLegSpeed!! else legSpeed(home = false),
            obstacleNearby = obstacleRecently(),
        )
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val HOME_IDLE_MILLIS = 10_000L
        const val REISSUE_ABORT_GRACE_MILLIS = 1_500L
    }
}

/** temi names its charging dock "home base"; schools sometimes rename it in Korean. */
internal fun String.isHomeBase(): Boolean {
    val n = trim().lowercase()
    return n == "home base" || n == "homebase" || n == "홈베이스" || n == "홈 베이스" || n == "충전기"
}
