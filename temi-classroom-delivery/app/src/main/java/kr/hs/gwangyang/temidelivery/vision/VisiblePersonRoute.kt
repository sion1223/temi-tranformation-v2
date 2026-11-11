package kr.hs.gwangyang.temidelivery.vision

import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** Field of view of the analysed (rotated, upright) frame. */
data class CameraFov(val horizontalRadians: Double, val verticalRadians: Double) {
    val valid get() = horizontalRadians.isFinite() && verticalRadians.isFinite() &&
        horizontalRadians in MIN_HORIZONTAL..MAX_HORIZONTAL && verticalRadians in MIN_VERTICAL..MAX_VERTICAL

    private companion object {
        const val MIN_HORIZONTAL = 30 * PI / 180
        const val MAX_HORIZONTAL = 130 * PI / 180
        const val MIN_VERTICAL = 20 * PI / 180
        const val MAX_VERTICAL = 110 * PI / 180
    }
}

/** One person seen when delivery was started, turned into a stop-short waypoint facing them. */
data class VisiblePersonWaypoint(
    val trackId: Long,
    /** Relative to the robot heading at planning time; positive is to the robot's left. */
    val bearingRadians: Double,
    /** Monocular guess, or null when the box touches the frame edge (person close or cut off). */
    val estimatedDistanceMeters: Double?,
    val destination: Destination.Coordinate,
    /** Duplicate-receipt check input; position is only an estimate. */
    val receiptCandidate: PersonDeliveryTarget,
)

data class VisiblePersonRoutePlan(val message: String, val waypoints: List<VisiblePersonWaypoint> = emptyList())

sealed interface VisiblePersonCheckMove {
    data class Turn(val degrees: Int, val trackId: Long, val offset: Float) : VisiblePersonCheckMove
    data class Step(val destination: Destination.Coordinate, val trackId: Long) : VisiblePersonCheckMove
    data class Wait(val message: String) : VisiblePersonCheckMove
}

/**
 * Turns the people visible when delivery starts into a route.
 *
 * Distances come from a single camera and are deliberately biased short: the assumed visible
 * height is low, every move stops well before the estimate, and the final approach still needs
 * temi's own 1.3–2 m range check ([PersonApproachPlanner]). A wrong guess makes the robot stop
 * early and look again, never drive into the estimated position.
 */
object VisiblePersonRoutePlanner {
    /** Lower than a standing student, so seated or standing people both tend to be estimated nearer. */
    const val ASSUMED_VISIBLE_HEIGHT_METERS = 1.2
    const val MAX_ESTIMATED_DISTANCE_METERS = 8.0
    const val MAX_PEOPLE = 8
    const val MAX_STEP_METERS = 3.0
    const val MIN_STEP_METERS = 0.3
    /** Aim to leave the person inside temi's 1.3–2 m range window. */
    const val TARGET_REMAINING_METERS = 1.7
    /** Even if the true distance is only estimate/1.5, keep this much room. */
    const val WORST_CASE_DIVISOR = 1.5
    const val WORST_CASE_CLEARANCE_METERS = 1.0
    const val FAR_FOR_RANGE_METERS = 2.1
    const val ALIGN_TOLERANCE = .03f
    const val MAX_TURN_DEGREES = 40
    private const val EDGE_MARGIN = .01f
    private const val MIN_BOX_HEIGHT = .06f
    /** Ledger position for edge boxes whose distance cannot be guessed. */
    private const val NEAR_PERSON_METERS = 1.5

    fun bearing(centerX: Float, fov: CameraFov): Double =
        atan((.5 - centerX) * 2 * tan(fov.horizontalRadians / 2))

    fun estimateDistance(box: PersonBox, fov: CameraFov): Double? {
        if (box.top <= EDGE_MARGIN || box.bottom >= 1f - EDGE_MARGIN) return null
        val height = box.bottom - box.top
        if (height < MIN_BOX_HEIGHT) return null
        val distance = ASSUMED_VISIBLE_HEIGHT_METERS / (2 * tan(fov.verticalRadians / 2) * height)
        return distance.takeIf { it.isFinite() && it > 0 }
    }

    /** Forward travel that stays short of the person even when the estimate is too far. */
    fun coarseTravel(estimatedDistance: Double?): Double {
        val distance = estimatedDistance ?: return 0.0
        val travel = min(
            min(distance - TARGET_REMAINING_METERS, distance / WORST_CASE_DIVISOR - WORST_CASE_CLEARANCE_METERS),
            MAX_STEP_METERS,
        )
        return if (travel >= MIN_STEP_METERS) travel else 0.0
    }

    fun plan(
        people: List<TrackedPerson>,
        pose: RobotPose?,
        fov: CameraFov?,
        nowMillis: Long,
        alreadyReceived: (PersonDeliveryTarget) -> Boolean,
    ): VisiblePersonRoutePlan {
        if (fov == null || !fov.valid) return VisiblePersonRoutePlan("카메라 화각 정보를 읽지 못해 보이는 사람으로 경로를 만들 수 없습니다.")
        if (pose == null || !pose.isUsable()) return VisiblePersonRoutePlan("지도에서 테미의 위치를 확인하지 못했습니다.")
        val visible = people.filter { it.isFreshAndStable(nowMillis) }
        if (visible.isEmpty()) return VisiblePersonRoutePlan("화면에 확인된 사람이 없습니다.")
        var received = 0
        var tooFar = 0
        val waypoints = visible.mapNotNull { person ->
            val estimate = estimateDistance(person.box, fov)
            if (estimate != null && estimate > MAX_ESTIMATED_DISTANCE_METERS) { tooFar++; return@mapNotNull null }
            val relative = bearing(person.box.centerX, fov)
            val heading = normalize(pose.yaw + relative)
            val travel = coarseTravel(estimate)
            val destination = Destination.Coordinate(
                x = (pose.x + travel * cos(heading)).toFloat(),
                y = (pose.y + travel * sin(heading)).toFloat(),
                yaw = heading.toFloat(),
                displayName = "사람 #${person.id} 쪽 배부 지점",
            )
            val candidate = PersonDeliveryTarget(
                trackId = person.id,
                destination = destination,
                origin = pose.copy(yaw = heading.toFloat()),
                distanceMeters = estimate ?: NEAR_PERSON_METERS,
                observedAtMillis = person.lastSeenMillis,
                appearance = person.box.appearance,
            )
            if (alreadyReceived(candidate)) { received++; return@mapNotNull null }
            VisiblePersonWaypoint(person.id, relative, estimate, destination, candidate)
        }
        val ordered = nearestFirst(pose, waypoints).take(MAX_PEOPLE)
        val skipped = buildList {
            if (received > 0) add("수령 기록 ${received}명 제외")
            if (tooFar > 0) add("${MAX_ESTIMATED_DISTANCE_METERS.toInt()}m 이상 ${tooFar}명 제외")
            if (waypoints.size > MAX_PEOPLE) add("최대 ${MAX_PEOPLE}명까지")
        }.joinToString(" · ")
        val message = if (ordered.isEmpty()) "배부할 수 있는 사람이 없습니다." else
            "보이는 사람 ${ordered.size}명을 배부 경로로 지정했습니다: " + ordered.joinToString { "#${it.trackId}" }
        return VisiblePersonRoutePlan(if (skipped.isEmpty()) message else "$message ($skipped)", ordered)
    }

    /**
     * At a person stop without a range-confirmed target: face the most central person, then step
     * closer while they are still estimated beyond temi's range window.
     */
    fun nextCheckMove(
        people: List<TrackedPerson>,
        pose: RobotPose?,
        fov: CameraFov?,
        nowMillis: Long,
        stepsUsed: Int,
        maxSteps: Int,
        alreadyReceived: (PersonDeliveryTarget) -> Boolean,
    ): VisiblePersonCheckMove {
        if (fov == null || !fov.valid) return VisiblePersonCheckMove.Wait("카메라 화각 정보를 읽지 못했습니다.")
        if (pose == null || !pose.isUsable()) return VisiblePersonCheckMove.Wait("지도에서 테미의 위치를 확인하는 중입니다.")
        val person = people.filter { it.isFreshAndStable(nowMillis) && abs(it.box.centerX - .5f) <= .35f }
            .filterNot { candidate ->
                val heading = normalize(pose.yaw + bearing(candidate.box.centerX, fov))
                alreadyReceived(PersonDeliveryTarget(candidate.id, Destination.Coordinate(pose.x, pose.y, 999f, ""),
                    pose.copy(yaw = heading.toFloat()), estimateDistance(candidate.box, fov) ?: NEAR_PERSON_METERS,
                    candidate.lastSeenMillis, candidate.box.appearance))
            }
            .minByOrNull { abs(it.box.centerX - .5f) }
            ?: return VisiblePersonCheckMove.Wait("앞쪽에서 배부할 사람을 찾고 있습니다.")
        val offset = person.box.centerX - .5f
        if (abs(offset) > ALIGN_TOLERANCE) {
            val degrees = (bearing(person.box.centerX, fov) * 180 / PI).roundToInt()
                .coerceIn(-MAX_TURN_DEGREES, MAX_TURN_DEGREES)
            if (degrees != 0) return VisiblePersonCheckMove.Turn(degrees, person.id, offset)
        }
        val estimate = estimateDistance(person.box, fov)
        if (estimate != null && estimate > FAR_FOR_RANGE_METERS && stepsUsed < maxSteps) {
            val travel = coarseTravel(estimate)
            if (travel > 0) {
                val heading = pose.yaw.toDouble()
                return VisiblePersonCheckMove.Step(
                    Destination.Coordinate(
                        x = (pose.x + travel * cos(heading)).toFloat(),
                        y = (pose.y + travel * sin(heading)).toFloat(),
                        yaw = 999f,
                        displayName = "사람 #${person.id} 쪽으로 이동",
                    ),
                    person.id,
                )
            }
        }
        return VisiblePersonCheckMove.Wait("사람 #${person.id} 정면 · 테미의 거리 확인을 기다립니다.")
    }

    private fun TrackedPerson.isFreshAndStable(nowMillis: Long) =
        stable && box.valid && box.score >= PersonTracker.MIN_SCORE &&
            nowMillis - lastSeenMillis in 0..PersonApproachPlanner.MAX_FRAME_AGE_MILLIS

    /** Greedy nearest-neighbour order from the robot, so it sweeps the room instead of zig-zagging. */
    private fun nearestFirst(pose: RobotPose, waypoints: List<VisiblePersonWaypoint>): List<VisiblePersonWaypoint> {
        val remaining = waypoints.toMutableList()
        val ordered = mutableListOf<VisiblePersonWaypoint>()
        var x = pose.x.toDouble()
        var y = pose.y.toDouble()
        while (remaining.isNotEmpty()) {
            val next = remaining.minWith(compareBy<VisiblePersonWaypoint> {
                hypot(it.destination.x - x, it.destination.y - y)
            }.thenByDescending { it.bearingRadians })
            remaining.remove(next)
            ordered += next
            x = next.destination.x.toDouble()
            y = next.destination.y.toDouble()
        }
        return ordered
    }

    private fun normalize(radians: Double) = atan2(sin(radians), cos(radians))
}
