package kr.hs.gwangyang.temidelivery.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.hypot

/** One A02YYUW distance as the basket ESP32 last saw it. */
data class RangeSample(
    /** Null until the sensor sent its first valid frame. */
    val distanceMm: Int?,
    /** How old the ESP32's value was when it answered; null together with [distanceMm]. */
    val ageMillis: Long?,
)

/** The three ultrasonic sensors mounted on the basket (front, left side, right side). */
data class RangeReading(
    val front: RangeSample,
    val left: RangeSample,
    val right: RangeSample,
    /** App clock when this reading arrived. */
    val receivedAtMillis: Long,
)

enum class RangeBlock(val spoken: String, val reason: String, val followSpoken: String) {
    FRONT(
        "앞에 장애물이 있어 잠시 멈출게요.",
        "초음파 센서가 앞쪽 장애물을 감지했습니다",
        "앞이 너무 가까워 따라가기를 멈출게요.",
    ),
    LEFT(
        "왼쪽이 너무 가까워 잠시 멈출게요.",
        "초음파 센서가 왼쪽에 너무 가까운 물체를 감지했습니다",
        "왼쪽이 너무 가까워 따라가기를 멈출게요.",
    ),
    RIGHT(
        "오른쪽이 너무 가까워 잠시 멈출게요.",
        "초음파 센서가 오른쪽에 너무 가까운 물체를 감지했습니다",
        "오른쪽이 너무 가까워 따라가기를 멈출게요.",
    ),
    SENSOR_LOST(
        "초음파 센서 값을 받지 못해 잠시 멈출게요.",
        "초음파 센서 값을 받지 못했습니다",
        "초음파 센서 값을 받지 못해 따라가기를 멈출게요.",
    ),
    FRONT_AIMING(
        "화면 각도를 맞춘 뒤 출발할게요.",
        "앞 초음파 센서가 달린 화면이 0°에 있지 않습니다",
        "화면 각도가 맞지 않아 따라가기를 멈출게요.",
    ),
}

data class RangeGuardConfig(
    /** Front stop distance at standstill: the basket front sits ahead of temi's lidar. */
    val frontBaseStopMm: Int = 300,
    /**
     * Extra front distance per m/s of the leg's speed. Covers the sensor's processed-value delay
     * (up to 300 ms), the app's poll and temi's braking: 0.2 m/s -> 42 cm, 0.7 m/s -> 72 cm.
     */
    val frontStopMmPerMetersPerSecond: Int = 600,
    /** Something brushing the basket side that temi's lidar plane does not see. */
    val sideStopMm: Int = 120,
    /** A stop is released only once every sensor reads this much farther than its stop distance. */
    val resumeMarginMm: Int = 150,
    /** An ESP32 value older than this is not trusted. */
    val maxSampleAgeMillis: Long = 800,
    /** No answer from the ESP32 for this long means the sensors are unknown. */
    val maxReadingAgeMillis: Long = 1_000,
    /** The way must stay clear this long before temi drives on. */
    val clearHoldMillis: Long = 1_500,
    /** Waiting for temi's ABORT of the goal the guard stopped, before re-sending it. */
    val stopAbortWaitMillis: Long = 2_000,
    /** Still blocked after this long: report the leg as aborted so the mission or patrol decides. */
    val giveUpAfterMillis: Long = 30_000,
    /**
     * Within this distance of a coordinate goal (a person temi is walking up to) the front sensor
     * is ignored, so temi can finish its approach; the sides are still checked.
     */
    val arrivalZoneMeters: Float = 0.6f,
    /**
     * Front stop distance while following (beWithMe). The person being followed is ahead on
     * purpose, so this is only the "about to touch" distance, not the speed-dependent goTo one.
     */
    val followFrontStopMm: Int = 300,
)

data class RangeGuardState(
    val enabled: Boolean = false,
    val reading: RangeReading? = null,
    /** A goTo is in progress (driving or held by the guard). */
    val guarding: Boolean = false,
    /** temi is following someone (beWithMe) and the sensors are watched. */
    val followGuarding: Boolean = false,
    val pausedBy: RangeBlock? = null,
    val pausedForMillis: Long = 0,
)

/** descriptionId of the ABORT the guard reports when it gives up on a leg. */
const val RANGE_GUARD_ABORT_ID = 9_001

/**
 * Adds the basket's three A02YYUW ultrasonic sensors to temi's own obstacle detection.
 *
 * temi's lidar scans one low plane, so table tops, open cupboard doors, glass and anything at
 * basket height can be missed. While a goTo runs, this decorator stops temi when the front sensor
 * (speed-dependent distance) or a side sensor is too close, holds the goal, and re-sends it after
 * the way has stayed clear for [RangeGuardConfig.clearHoldMillis]. temi's ABORT for the goal it
 * stopped is swallowed, so missions and patrol see one continuous leg; if the way stays blocked
 * for [RangeGuardConfig.giveUpAfterMillis] they get an ABORT with [RANGE_GUARD_ABORT_ID].
 *
 * Fails closed: while enabled, a goTo does not start or continue without fresh readings from all
 * three sensors.
 *
 * Follow mode (beWithMe) is guarded too, but differently: the person ahead is the target, so the
 * front only stops temi at [RangeGuardConfig.followFrontStopMm], and only while the front sensor
 * is aimed (beWithMe tilts the screen to look at the person). A follow that would start blocked is
 * refused with an exception; one that gets blocked is ended (wheels stopped, temi then reports
 * its beWithMe ABORT) rather than resumed, because by the time the way is clear temi may lock on to
 * someone else.
 */
class RangeGuardedRobotGateway(
    private val delegate: RobotGateway,
    private val now: () -> Long,
    private val config: RangeGuardConfig = RangeGuardConfig(),
    /** Stops the wheels without the side effects of a user stop (cutting speech, head pause). */
    private val haltWheels: () -> Unit = delegate::stopMovement,
    /**
     * False while the front sensor points the wrong way, e.g. when it rides on temi's tilting
     * screen and the screen is not level. Its distances then mean nothing, so temi waits.
     */
    private val frontSensorAimed: () -> Boolean = { true },
) : RobotGateway {

    private data class Leg(
        val destination: Destination,
        val speed: DeliverySpeed,
        val highAccuracyArrival: Boolean,
    )

    private sealed interface Action {
        data class Pause(val block: RangeBlock, val stopWheels: Boolean) : Action
        data class Resume(val leg: Leg) : Action
        data class GiveUp(val leg: Leg, val block: RangeBlock) : Action
        data class EndFollow(val block: RangeBlock) : Action
    }

    private val lock = Any()
    private var enabled = false
    private var reading: RangeReading? = null
    private var leg: Leg? = null
    /** temi is driving [leg] right now (false while the guard holds it). */
    private var legIssued = false
    private var pausedSince: Long? = null
    private var pausedBy: RangeBlock? = null
    private var clearSince: Long? = null
    /** When the guard stopped a running goal whose ABORT temi has not reported yet. */
    private var stopIssuedAt: Long? = null
    /** temi is following someone (beWithMe) under the guard's watch. */
    private var following = false

    /** Called with [lock] held. */
    private fun awaitingStopAbort(): Boolean =
        stopIssuedAt?.let { now() - it < config.stopAbortWaitMillis } == true

    override val isReady: StateFlow<Boolean> get() = delegate.isReady
    override val savedLocations: StateFlow<List<String>> get() = delegate.savedLocations

    private val _events = MutableSharedFlow<NavigationEvent>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val navigationEvents: Flow<NavigationEvent> = _events.asSharedFlow()

    private val _state = MutableStateFlow(RangeGuardState())
    val state: StateFlow<RangeGuardState> = _state.asStateFlow()

    /** Forwards temi's goTo events; call once, before anything collects [navigationEvents]. */
    fun start(scope: CoroutineScope) {
        scope.launch { delegate.navigationEvents.collect { onDelegateEvent(it) } }
    }

    fun setEnabled(value: Boolean) {
        val resume = synchronized(lock) {
            if (enabled == value) return
            enabled = value
            if (!value) following = false
            val held = leg
            if (!value && pausedSince != null && held != null) {
                clearPause()
                Action.Resume(held)
            } else {
                null
            }
        }
        resume?.let(::perform)
        publish()
    }

    /** Latest ESP32 answer, or null when the request failed. Also re-evaluates the guard. */
    fun onReading(value: RangeReading?) {
        synchronized(lock) { if (value != null) reading = value }
        tick()
    }

    /** Re-evaluates with the current time; call regularly so stale readings are noticed. */
    fun tick() {
        val action = synchronized(lock) { evaluate() }
        action?.let(::perform)
        publish()
    }

    /** Whether a goTo is being guarded, so the caller can poll the sensors faster. */
    val isGuarding: Boolean get() = synchronized(lock) { (leg != null || following) && enabled }

    internal fun onDelegateEvent(event: NavigationEvent) {
        val forward = synchronized(lock) {
            if (event.status == NavigationStatus.ABORT && (pausedSince != null || awaitingStopAbort())) {
                // The ABORT of the goal the guard stopped; the leg is only on hold.
                stopIssuedAt = null
                false
            } else {
                val current = leg
                if (current != null && event.isFor(current.destination) &&
                    (event.status == NavigationStatus.COMPLETE || event.status == NavigationStatus.ABORT)
                ) {
                    clearLeg()
                }
                true
            }
        }
        if (forward) _events.tryEmit(event)
        publish()
    }

    override fun refreshRobotState() = delegate.refreshRobotState()

    override fun currentPose(): RobotPose? = delegate.currentPose()

    override fun navigateTo(destination: Destination, speed: DeliverySpeed, highAccuracyArrival: Boolean) {
        val next = Leg(destination, speed, highAccuracyArrival)
        var stopPreviousGoal = false
        val newPause = synchronized(lock) {
            following = false
            val continuingHold = pausedSince != null && leg?.destination == destination
            val wasDriving = legIssued
            leg = next
            legIssued = false
            val block = if (enabled) blockage(next, holding = continuingHold) else null
            when {
                block == null -> {
                    clearPause()
                    null
                }
                continuingHold -> {
                    pausedBy = block
                    null
                }
                else -> {
                    pausedSince = now()
                    pausedBy = block
                    clearSince = null
                    // The goal temi is still driving must not run on while the new one is held.
                    stopPreviousGoal = wasDriving
                    stopIssuedAt = if (wasDriving) now() else null
                    block
                }
            }
        }
        if (synchronized(lock) { pausedSince != null }) {
            if (stopPreviousGoal) runCatching { haltWheels() }
            newPause?.let { runCatching { delegate.speak(it.spoken) } }
            publish()
            return
        }
        try {
            delegate.navigateTo(destination, speed, highAccuracyArrival)
        } catch (failure: Throwable) {
            synchronized(lock) { if (leg === next) clearLeg() }
            publish()
            throw failure
        }
        synchronized(lock) { if (leg === next) legIssued = true }
        publish()
    }

    override fun stopMovement() {
        synchronized(lock) {
            clearLeg()
            following = false
        }
        publish()
        delegate.stopMovement()
    }

    override fun followMe(speed: DeliverySpeed) {
        val block = synchronized(lock) {
            clearLeg()
            following = false
            if (enabled) followBlockage() else null
        }
        publish()
        if (block != null) {
            runCatching { delegate.speak(block.followSpoken) }
            throw IllegalStateException("${block.reason}. 따라가기를 시작하지 않았습니다.")
        }
        delegate.followMe(speed)
        synchronized(lock) { following = enabled }
        publish()
    }

    override fun speak(text: String) = delegate.speak(text)

    override fun startDefaultNlu(text: String) = delegate.startDefaultNlu(text)

    /** Called with [lock] held. */
    private fun evaluate(): Action? {
        if (!enabled) return null
        if (following) {
            val block = followBlockage() ?: return null
            following = false
            return Action.EndFollow(block)
        }
        val current = leg ?: return null
        val t = now()
        val since = pausedSince
        if (since == null) {
            val block = blockage(current, holding = false) ?: return null
            val wasDriving = legIssued
            pausedSince = t
            pausedBy = block
            clearSince = null
            legIssued = false
            stopIssuedAt = if (wasDriving) t else null
            return Action.Pause(block, stopWheels = wasDriving)
        }
        val block = blockage(current, holding = true)
        if (block != null) {
            clearSince = null
            pausedBy = block
            if (t - since >= config.giveUpAfterMillis) {
                clearLeg()
                return Action.GiveUp(current, block)
            }
            return null
        }
        val clear = clearSince ?: t.also { clearSince = it }
        // Re-sending before temi's ABORT of the stopped goal arrives could let that ABORT cancel it.
        if (t - clear < config.clearHoldMillis || awaitingStopAbort()) return null
        clearPause()
        stopIssuedAt = null
        return Action.Resume(current)
    }

    private fun perform(action: Action) {
        when (action) {
            is Action.Pause -> {
                if (action.stopWheels) runCatching { haltWheels() }
                runCatching { delegate.speak(action.block.spoken) }
            }

            is Action.Resume -> {
                runCatching {
                    delegate.navigateTo(action.leg.destination, action.leg.speed, action.leg.highAccuracyArrival)
                }.onSuccess {
                    synchronized(lock) { if (leg === action.leg) legIssued = true }
                }.onFailure { failure ->
                    synchronized(lock) { if (leg === action.leg) clearLeg() }
                    emitAbort(
                        action.leg,
                        "초음파 센서로 멈춘 뒤 다시 출발하지 못했습니다: ${failure.message ?: failure.javaClass.simpleName}",
                    )
                }
            }

            is Action.EndFollow -> {
                runCatching { haltWheels() }
                runCatching { delegate.speak(action.block.followSpoken) }
            }

            is Action.GiveUp -> {
                val seconds = config.giveUpAfterMillis / 1_000
                emitAbort(action.leg, "${action.block.reason}. ${seconds}초 동안 길이 열리지 않아 이동을 중단했습니다.")
            }
        }
    }

    private fun emitAbort(leg: Leg, description: String) {
        val location = when (val destination = leg.destination) {
            is Destination.SavedLocation -> destination.name
            is Destination.Coordinate -> destination.displayName
        }
        _events.tryEmit(
            NavigationEvent(
                location = location,
                status = NavigationStatus.ABORT,
                descriptionId = RANGE_GUARD_ABORT_ID,
                description = description,
            ),
        )
    }

    /** Called with [lock] held. [holding] uses the farther release distances (hysteresis). */
    private fun blockage(leg: Leg, holding: Boolean): RangeBlock? {
        val latest = reading ?: return RangeBlock.SENSOR_LOST
        if (now() - latest.receivedAtMillis > config.maxReadingAgeMillis) return RangeBlock.SENSOR_LOST
        val margin = if (holding) config.resumeMarginMm else 0
        val frontStop = config.frontBaseStopMm +
            (config.frontStopMmPerMetersPerSecond * leg.speed.maxMetersPerSecond).toInt() + margin
        val sideStop = config.sideStopMm + margin

        val front = latest.front.trustedMm() ?: return RangeBlock.SENSOR_LOST
        val left = latest.left.trustedMm() ?: return RangeBlock.SENSOR_LOST
        val right = latest.right.trustedMm() ?: return RangeBlock.SENSOR_LOST
        if (!inArrivalZone(leg)) {
            if (!runCatching(frontSensorAimed).getOrDefault(false)) return RangeBlock.FRONT_AIMING
            if (front <= frontStop) return RangeBlock.FRONT
        }
        if (left <= sideStop) return RangeBlock.LEFT
        if (right <= sideStop) return RangeBlock.RIGHT
        return null
    }

    /** Called with [lock] held. Follow rules: front only when aimed, at the touch distance. */
    private fun followBlockage(): RangeBlock? {
        val latest = reading ?: return RangeBlock.SENSOR_LOST
        if (now() - latest.receivedAtMillis > config.maxReadingAgeMillis) return RangeBlock.SENSOR_LOST
        val front = latest.front.trustedMm() ?: return RangeBlock.SENSOR_LOST
        val left = latest.left.trustedMm() ?: return RangeBlock.SENSOR_LOST
        val right = latest.right.trustedMm() ?: return RangeBlock.SENSOR_LOST
        val aimed = runCatching(frontSensorAimed).getOrDefault(false)
        if (aimed && front <= config.followFrontStopMm) return RangeBlock.FRONT
        if (left <= config.sideStopMm) return RangeBlock.LEFT
        if (right <= config.sideStopMm) return RangeBlock.RIGHT
        return null
    }

    private fun RangeSample.trustedMm(): Int? {
        val mm = distanceMm ?: return null
        val age = ageMillis ?: return null
        return mm.takeIf { age in 0..config.maxSampleAgeMillis }
    }

    private fun inArrivalZone(leg: Leg): Boolean {
        val goal = leg.destination as? Destination.Coordinate ?: return false
        val pose = runCatching { delegate.currentPose() }.getOrNull() ?: return false
        return hypot(pose.x - goal.x, pose.y - goal.y) <= config.arrivalZoneMeters
    }

    private fun NavigationEvent.isFor(destination: Destination): Boolean = when (destination) {
        is Destination.SavedLocation -> location.trim().equals(destination.name.trim(), ignoreCase = true)
        // goToPosition reports no saved-location name.
        is Destination.Coordinate -> true
    }

    private fun clearPause() {
        pausedSince = null
        pausedBy = null
        clearSince = null
    }

    private fun clearLeg() {
        leg = null
        legIssued = false
        stopIssuedAt = null
        clearPause()
    }

    private fun publish() {
        _state.value = synchronized(lock) {
            RangeGuardState(
                enabled = enabled,
                reading = reading,
                guarding = leg != null && enabled,
                followGuarding = following && enabled,
                pausedBy = pausedBy,
                pausedForMillis = pausedSince?.let { now() - it } ?: 0,
            )
        }
    }
}
