package kr.hs.gwangyang.temidelivery.vision

import kr.hs.gwangyang.temidelivery.domain.RobotPose
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class PersonTrackingTest {
    private val box = PersonBox(.35f, .15f, .65f, .95f, .9f)
    private val person = TrackedPerson(1, box, 0, 1_500, 7)
    private val pose = RobotPose(10f, 20f, 0f, true)
    private fun ranges(atPose: RobotPose? = pose) = listOf(900L, 1_150L, 1_400L).map {
        PersonRangeSample(true, 1.6, 0.0, it, atPose, 0)
    }
    private fun plan(people: List<TrackedPerson> = listOf(person), samples: List<PersonRangeSample> = ranges(), now: Long = 1_500L) =
        PersonApproachPlanner.plan(people, samples, now).target

    @Test fun `keeps one visual id and waits for stable observations`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        assertFalse(first.stable)
        tracker.update(listOf(box.copy(left = .36f)), 300)
        tracker.update(listOf(box), 600)
        val stable = tracker.update(listOf(box), 1_000).single()
        assertEquals(first.id, stable.id)
        assertTrue(stable.stable)
    }

    @Test fun `brief miss preserves id without returning stale boxes and long loss resets id`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        assertTrue(tracker.update(emptyList(), 300).isEmpty())
        val recovered = tracker.update(listOf(box), 600).single()
        assertEquals(first.id, recovered.id)
        assertTrue(tracker.update(emptyList(), 900).isEmpty())
        val next = tracker.update(listOf(box), 2_000).single()
        assertNotEquals(first.id, next.id)
        assertFalse(next.stable)
    }

    @Test fun `crossing or overlapping candidates lose identity stability`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        val ambiguous = tracker.update(listOf(box, box.copy(left = .4f, right = .7f)), 300)
        assertEquals(2, ambiguous.map { it.id }.distinct().size)
        assertTrue(ambiguous.none { it.id == first.id || it.stable })
    }

    @Test fun `invalid and low score boxes are discarded`() {
        val tracker = PersonTracker()
        assertTrue(tracker.update(listOf(box.copy(score = .2f), box.copy(left = Float.NaN),
            box.copy(right = -.2f), box.copy(top = -1f)), 100).isEmpty())
    }

    @Test fun `out of order camera result is not usable`() {
        val tracker = PersonTracker()
        tracker.update(listOf(box), 500)
        assertTrue(tracker.update(listOf(box), 499).isEmpty())
    }

    @Test fun `makes a short forward destination leaving 1 point 1 meters`() {
        val target = checkNotNull(plan())
        assertEquals(10.5f, target.destination.x, .001f)
        assertEquals(20f, target.destination.y, .001f)
        assertEquals(999f, target.destination.yaw, 0f)
    }

    @Test fun `uses mapped robot heading for a ninety degree heading`() {
        val target = checkNotNull(plan(samples = ranges(pose.copy(yaw = (PI / 2).toFloat()))))
        assertEquals(10f, target.destination.x, .001f)
        assertEquals(20.5f, target.destination.y, .001f)
    }

    @Test fun `no people multiple people and unstable people never create destinations`() {
        assertNull(plan(emptyList()))
        assertNull(plan(listOf(person, person.copy(id = 2))))
        assertNull(plan(listOf(person.copy(observations = 1))))
    }

    @Test fun `side background person does not become the centered range target`() {
        val side = person.copy(id = 2, box = box.copy(left = .8f, right = .99f))
        assertEquals(person.id, checkNotNull(plan(listOf(side, person))).trackId)
        val nearby = side.copy(box = box.copy(left = .43f, right = .73f))
        assertNull(plan(listOf(person, nearby)))
    }

    @Test fun `off center person remains detection only`() {
        assertNull(plan(listOf(person.copy(box = box.copy(left = .1f, right = .4f)))))
        assertNull(plan(samples = ranges().map { it.copy(angle = .03) }))
    }

    @Test fun `invalid or below threshold image result cannot trigger motion`() {
        assertNull(plan(listOf(person.copy(box = box.copy(score = .50f)))))
        assertNull(plan(listOf(person.copy(box = box.copy(score = Float.NaN)))))
        assertNull(plan(listOf(person.copy(box = box.copy(left = Float.NaN)))))
    }

    @Test fun `out of range nonfinite and missing detections cannot start`() {
        for (distance in listOf(.3, 1.2, 2.1, 5.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertNull("distance $distance", plan(samples = ranges().map { it.copy(distanceMeters = distance) }))
        }
        assertNull(plan(samples = ranges().map { it.copy(detected = false) }))
        assertNull(plan(samples = ranges().map { it.copy(angle = Double.NaN) }))
    }

    @Test fun `stale video stale range and future samples never start`() {
        assertNull(plan(listOf(person.copy(lastSeenMillis = 1)), now = 1_500))
        assertNull(plan(samples = ranges().map { it.copy(timestampMillis = 1) }))
        assertNull(plan(samples = ranges().map { it.copy(timestampMillis = 2_000) }))
    }

    @Test fun `single sample or short burst cannot establish stable range`() {
        assertNull(plan(samples = ranges().take(1)))
        assertNull(plan(samples = ranges().mapIndexed { i, sample -> sample.copy(timestampMillis = 1_400L + i) }))
    }

    @Test fun `real temi 520ms ranging cadence can establish a fresh stable target`() {
        val samples = listOf(1_900L, 2_420L, 2_940L).map { ranges().first().copy(timestampMillis = it) }
        assertNotNull(plan(listOf(person.copy(lastSeenMillis = 3_000)), samples, now = 3_000))
    }

    @Test fun `longer range history never permits a stale last reading or a missing callback`() {
        val freshPerson = listOf(person.copy(lastSeenMillis = 3_200))
        val stale = listOf(1_400L, 1_920L, 2_440L).map { ranges().first().copy(timestampMillis = it) }
        assertNull(plan(freshPerson, stale, now = 3_200))
        val interrupted = listOf(1_800L, 2_300L, 3_100L).map { ranges().first().copy(timestampMillis = it) }
        assertNull(plan(freshPerson, interrupted, now = 3_200))
    }

    @Test fun `unknown outside map and invalid poses are rejected`() {
        assertNull(plan(samples = ranges(null)))
        for (bad in listOf(pose.copy(isInMapArea = null), pose.copy(isInMapArea = false), pose.copy(x = Float.NaN))) {
            assertNull(plan(samples = ranges(bad)))
        }
    }

    @Test fun `moving robot moving person or tilted camera blocks automatic approach`() {
        assertNull(plan(samples = ranges().mapIndexed { i, r -> r.copy(pose = pose.copy(x = pose.x + i * .1f)) }))
        assertNull(plan(samples = ranges().mapIndexed { i, r -> r.copy(distanceMeters = 1.4 + i * .15) }))
        assertNull(plan(samples = ranges().map { it.copy(tiltDegrees = 10) }))
    }

    @Test fun `prestart check rejects disappeared moved different or expired target`() {
        val original = checkNotNull(plan())
        assertTrue(PersonApproachPlanner.stillMatches(original, original, 1_500))
        assertFalse(PersonApproachPlanner.stillMatches(original, null, 1_500))
        assertFalse(PersonApproachPlanner.stillMatches(original, original.copy(trackId = 2), 1_500))
        assertFalse(PersonApproachPlanner.stillMatches(original, original.copy(distanceMeters = 1.8), 1_500))
        assertFalse(PersonApproachPlanner.stillMatches(original, original.copy(origin = pose.copy(x = 11f)), 1_500))
        assertFalse(PersonApproachPlanner.stillMatches(original, original.copy(observedAtMillis = 4_000), 4_000))
    }

    @Test fun `coordinate interlock denies stale retry after camera is closed`() {
        val destination = checkNotNull(plan()).destination
        val gate = PersonNavigationGate()
        assertFalse(gate.permits(destination))
        var visible = true
        gate.allow(destination) { visible }
        assertTrue(gate.permits(destination))
        visible = false
        assertFalse(gate.permits(destination))
        visible = true
        gate.clear()
        assertFalse(gate.permits(destination))
    }

    @Test fun `interlock authorizes only matching destination and fails closed on error`() {
        val destination = checkNotNull(plan()).destination
        val gate = PersonNavigationGate()
        gate.allow(destination) { true }
        assertFalse(gate.permits(destination.copy(x = 15f)))
        gate.allow(destination) { error("camera disconnected") }
        assertFalse(gate.permits(destination))
        assertTrue(gate.permits(destination.copy(requiresVisualConfirmation = false)))
    }
}
