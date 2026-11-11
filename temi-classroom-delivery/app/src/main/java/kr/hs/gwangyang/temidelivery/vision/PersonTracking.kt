package kr.hs.gwangyang.temidelivery.vision

import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Image coordinates are normalized and refer to the same upright, unmirrored frame. */
data class PersonBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val score: Float, val appearance: List<Float> = emptyList()) {
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
    val valid get() = listOf(left, top, right, bottom, score).all { it.isFinite() } &&
        left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && right > left && bottom > top && score in 0f..1f

    fun overlap(other: PersonBox): Float {
        val intersection = max(0f, min(right, other.right) - max(left, other.left)) *
            max(0f, min(bottom, other.bottom) - max(top, other.top))
        val union = (right - left) * (bottom - top) +
            (other.right - other.left) * (other.bottom - other.top) - intersection
        return if (union > 0) intersection / union else 0f
    }
}

data class TrackedPerson(
    val id: Long,
    val box: PersonBox,
    val firstSeenMillis: Long,
    val lastSeenMillis: Long,
    val observations: Int,
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
) {
    val stable get() = observations >= 4 && lastSeenMillis - firstSeenMillis >= 1_000L
}

/** Temporary visual tracks, not identities. Ambiguous/crossing boxes lose stability. */
class PersonTracker(firstId: Long = 1L) {
    private var nextId = firstId
    private var previous = emptyList<TrackedPerson>()
    private var lastTimestamp = -1L

    @Synchronized
    fun update(detections: List<PersonBox>, nowMillis: Long): List<TrackedPerson> {
        if (nowMillis <= lastTimestamp) return emptyList()
        lastTimestamp = nowMillis
        val boxes = detections.filter { it.valid && it.score >= MIN_SCORE }.sortedByDescending { it.score }.take(10)
        val available = previous.filter { nowMillis - it.lastSeenMillis <= if (it.box.appearance.isEmpty()) 1_200L else 5_000L }.toMutableList()
        fun matches(box: PersonBox, old: TrackedPerson): Boolean {
            val age = nowMillis - old.lastSeenMillis
            val appearance = appearanceDistance(box.appearance, old.box.appearance)
            if (box.appearance.isNotEmpty() && old.box.appearance.isNotEmpty() && appearance > .3f) return false
            val seconds = (age.coerceAtMost(1_000L) / 1000f)
            val predicted = old.box.copy(left = old.box.left + old.velocityX * seconds,
                right = old.box.right + old.velocityX * seconds, top = old.box.top + old.velocityY * seconds,
                bottom = old.box.bottom + old.velocityY * seconds)
            val nearby = hypot((box.centerX - predicted.centerX).toDouble(), (box.centerY - predicted.centerY).toDouble()) <= .15
            val areaRatio = (box.right - box.left) * (box.bottom - box.top) /
                ((old.box.right - old.box.left) * (old.box.bottom - old.box.top))
            return if (age > 1_200L) nearby && areaRatio in .5f..2f && appearance <= .12f
                else box.overlap(predicted) >= .30f || (nearby && areaRatio in .65f..1.5f && appearance <= .12f)
        }
        val tracked = boxes.map { box ->
            val candidates = available.filter { matches(box, it) }
            val old = candidates.singleOrNull()?.takeIf { candidate ->
                boxes.count { matches(it, candidate) } == 1
            }
            if (old != null) {
                available.remove(old)
                val gap = nowMillis - old.lastSeenMillis
                val dt = gap.coerceAtLeast(1) / 1000f
                old.copy(box = box, lastSeenMillis = nowMillis,
                    firstSeenMillis = if (gap > 700L) nowMillis else old.firstSeenMillis,
                    observations = if (gap > 700L) 1 else old.observations + 1,
                    velocityX = ((box.centerX - old.box.centerX) / dt).coerceIn(-.3f, .3f),
                    velocityY = ((box.centerY - old.box.centerY) / dt).coerceIn(-.3f, .3f))
            } else TrackedPerson(nextId++, box, nowMillis, nowMillis, 1)
        }
        // Bridge brief detector misses without publishing a stale box as a visible person.
        // Overlapping ambiguous tracks are discarded instead of being retained as ghosts.
        previous = tracked + available.filter { old -> boxes.none { it.overlap(old.box) >= .30f } }
        return tracked
    }

    companion object { const val MIN_SCORE = 0.55f }
}

data class PersonRangeSample(
    val detected: Boolean,
    val distanceMeters: Double,
    val angle: Double,
    val timestampMillis: Long,
    val pose: RobotPose?,
    val tiltDegrees: Int,
)

data class PersonDeliveryTarget(
    val trackId: Long,
    val destination: Destination.Coordinate,
    val origin: RobotPose,
    val distanceMeters: Double,
    val observedAtMillis: Long,
    val appearance: List<Float> = emptyList(),
)

data class PersonApproachDecision(val message: String, val target: PersonDeliveryTarget? = null)

/**
 * No monocular depth guess and no undocumented SDK angle-to-map conversion.
 * Only a single centered person and near-zero SDK bearing can produce a short
 * forward approach. Noncentral/distant people remain visible detection results.
 */
object PersonApproachPlanner {
    const val STANDOFF_METERS = 1.1
    const val MAX_FRAME_AGE_MILLIS = 1_200L
    // This temi reports range about every 520ms. Three independent samples need
    // more than one second of history, while the newest reading must stay fresh.
    const val RANGE_HISTORY_MILLIS = 1_800L
    const val MAX_LATEST_RANGE_AGE_MILLIS = 650L
    const val MAX_RANGE_GAP_MILLIS = 750L

    fun plan(people: List<TrackedPerson>, ranges: List<PersonRangeSample>, nowMillis: Long): PersonApproachDecision {
        fun blocked(reason: String) = PersonApproachDecision(reason)
        if (people.isEmpty()) return blocked("사람을 찾고 있습니다.")
        val central = centralPeople(people)
        if (central.size != 1) return blocked("${people.size}명 탐지 · 자동 접근은 화면 정면 한 명일 때 가능합니다.")
        val person = central.single()
        if (nowMillis - person.lastSeenMillis !in 0..MAX_FRAME_AGE_MILLIS) return blocked("카메라 영상 갱신을 기다립니다.")
        if (!person.stable) return blocked("사람 #${person.id}의 위치를 확인하는 중입니다.")
        if (!person.box.valid || person.box.score < PersonTracker.MIN_SCORE) return blocked("사람 #${person.id}의 인식 결과를 다시 확인합니다.")
        if (abs(person.box.centerX - .5f) > .035f) return blocked("사람 #${person.id} 탐지 · 화면 중앙에 있을 때 거리를 확인합니다.")
        val recent = ranges.filter { nowMillis - it.timestampMillis in 0..RANGE_HISTORY_MILLIS }
        if (recent.size < 3 || recent.last().timestampMillis - recent.first().timestampMillis < 400L ||
            nowMillis - recent.last().timestampMillis > MAX_LATEST_RANGE_AGE_MILLIS ||
            recent.zipWithNext().any { (before, after) ->
                after.timestampMillis - before.timestampMillis !in 1..MAX_RANGE_GAP_MILLIS
            }) {
            return blocked("사람 #${person.id} 탐지 · 테미의 거리 확인을 기다립니다.")
        }
        if (recent.any { !it.detected || !it.distanceMeters.isFinite() || !it.angle.isFinite() ||
                it.distanceMeters !in 1.3..2.0 || abs(it.angle) > .025 || abs(it.tiltDegrees) > 5 }) {
            return blocked("사람 #${person.id} 탐지 · 수평 카메라 정면 1.3~2m에서 자동 접근할 수 있습니다.")
        }
        if (recent.maxOf { it.distanceMeters } - recent.minOf { it.distanceMeters } > .12) {
            return blocked("사람의 거리가 변하고 있어 기다립니다.")
        }
        val pose = recent.last().pose
        if (pose == null || !pose.isUsable()) return blocked("지도에서 테미의 위치를 확인하지 못했습니다.")
        if (recent.any { it.pose?.isCloseTo(pose, .04, .04) != true }) return blocked("테미가 정지한 뒤 위치를 확인합니다.")
        val distance = recent.map { it.distanceMeters }.average()
        val travel = distance - STANDOFF_METERS
        val destination = Destination.Coordinate(
            x = (pose.x + travel * cos(pose.yaw.toDouble())).toFloat(),
            y = (pose.y + travel * sin(pose.yaw.toDouble())).toFloat(),
            yaw = 999f,
            displayName = "사람 #${person.id} 앞 배부 지점",
            requiresVisualConfirmation = true,
        )
        return PersonApproachDecision(
            "사람 #${person.id} · 거리 %.2fm 확인 · %.2fm 접근 후 정지".format(distance, travel),
            PersonDeliveryTarget(person.id, destination, pose, distance, nowMillis, person.box.appearance),
        )
    }

    fun stillMatches(original: PersonDeliveryTarget, latest: PersonDeliveryTarget?, nowMillis: Long): Boolean =
        latest != null && original.trackId == latest.trackId &&
            nowMillis - latest.observedAtMillis in 0..MAX_FRAME_AGE_MILLIS &&
            nowMillis - original.observedAtMillis in 0..2_000L &&
            original.origin.isCloseTo(latest.origin, .05, .04) &&
            abs(original.distanceMeters - latest.distanceMeters) <= .10

    fun centralPeople(people: List<TrackedPerson>) = people.filter { abs(it.box.centerX - .5f) <= .12f }
}

internal fun RobotPose.isUsable(): Boolean =
    isInMapArea == true && x.isFinite() && y.isFinite() && yaw.isFinite()

internal fun RobotPose.isCloseTo(other: RobotPose, maxDistance: Double, maxAngle: Double): Boolean =
    isUsable() && other.isUsable() && hypot((x - other.x).toDouble(), (y - other.y).toDouble()) <= maxDistance &&
        abs(atan2(sin((yaw - other.yaw).toDouble()), cos((yaw - other.yaw).toDouble()))) <= maxAngle

/** Fail closed even when Retry/voice commands bypass the camera screen's start button. */
class PersonNavigationGate {
    private var authorized: Pair<Destination.Coordinate, () -> Boolean>? = null
    fun allow(destination: Destination.Coordinate, stillCurrent: () -> Boolean) {
        authorized = destination to stillCurrent
    }
    fun clear() { authorized = null }
    fun permits(destination: Destination.Coordinate): Boolean {
        if (!destination.requiresVisualConfirmation) return true
        val current = authorized ?: return false
        return current.first == destination && runCatching(current.second).getOrDefault(false)
    }
}
