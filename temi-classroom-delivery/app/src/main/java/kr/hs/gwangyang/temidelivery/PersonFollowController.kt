package kr.hs.gwangyang.temidelivery

import com.robotemi.sdk.listeners.OnBeWithMeStatusChangedListener
import com.robotemi.sdk.listeners.OnDetectionStateChangedListener

/**
 * When someone steps up in front of an idle temi, temi follows
 * them with its own beWithMe. temi's detection mode reports the person (DETECTED) and beWithMe
 * ends by itself (ABORT) once it loses them.
 *
 * Single-threaded: call everything from the main thread. Robot calls go through the lambdas so
 * the rules can be tested without a robot.
 */
class PersonFollowController(
    private val follow: () -> Unit,
    private val stop: () -> Unit,
    /** Called while following so idle patrol does not take the robot back. */
    private val onFollowing: () -> Unit,
    private val log: (type: String, fields: Map<String, Any?>) -> Unit,
    private val now: () -> Long,
) {
    private var allowed = false
    private var personInFront = false
    private var following = false
    private var followStartedAt = 0L
    private var cooldownUntil = 0L

    val isFollowing: Boolean get() = following

    /** False while temi is busy (mission, voice, admin screen, background) or the setting is off. */
    fun setAllowed(value: Boolean) {
        if (allowed == value) return
        allowed = value
        if (!value && following) end("blocked", stopRobot = true)
        maybeStart()
    }

    fun onDetectionState(state: Int) {
        personInFront = state == OnDetectionStateChangedListener.DETECTED
        maybeStart()
    }

    fun onBeWithMeStatus(status: String) {
        if (following && status == OnBeWithMeStatusChangedListener.ABORT) end("lost", stopRobot = false)
    }

    /** Clock tick: keep patrol away while following and give up after [MAX_FOLLOW_MILLIS]. */
    fun tick() {
        if (!following) return
        if (now() - followStartedAt >= MAX_FOLLOW_MILLIS) {
            end("timeout", stopRobot = true)
        } else {
            onFollowing()
        }
    }

    private fun maybeStart() {
        if (!allowed || !personInFront || following || now() < cooldownUntil) return
        following = true
        followStartedAt = now()
        onFollowing()
        runCatching(follow)
            .onSuccess { log("follow", mapOf("event" to "start")) }
            .onFailure {
                following = false
                cooldownUntil = now() + COOLDOWN_MILLIS
                log("follow", mapOf("event" to "error", "error" to (it.message ?: it.javaClass.simpleName)))
            }
    }

    private fun end(reason: String, stopRobot: Boolean) {
        following = false
        // The same person often stays in front; wait before following them again.
        cooldownUntil = now() + COOLDOWN_MILLIS
        if (stopRobot) runCatching(stop)
        log("follow", mapOf("event" to "end", "reason" to reason, "followedMs" to now() - followStartedAt))
    }

    companion object {
        /** temi detection-mode range: only someone standing close in front counts. */
        const val DETECTION_DISTANCE_METERS = 1.0f
        const val MAX_FOLLOW_MILLIS = 3 * 60_000L
        const val COOLDOWN_MILLIS = 20_000L
    }
}
