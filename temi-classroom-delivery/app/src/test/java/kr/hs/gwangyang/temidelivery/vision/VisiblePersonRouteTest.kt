package kr.hs.gwangyang.temidelivery.vision

import kr.hs.gwangyang.temidelivery.domain.RobotPose
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.hypot

class VisiblePersonRouteTest {
    private val fov = CameraFov(60 * PI / 180, 45 * PI / 180)
    private val pose = RobotPose(10f, 20f, 0f, true)
    private val now = 2_000L
    private fun person(id: Long, centerX: Float, top: Float, bottom: Float, seenAt: Long = now) =
        TrackedPerson(id, PersonBox(centerX - .05f, top, centerX + .05f, bottom, .9f), 0, seenAt, 8)
    private fun plan(people: List<TrackedPerson>, received: (PersonDeliveryTarget) -> Boolean = { false }) =
        VisiblePersonRoutePlanner.plan(people, pose, fov, now, received)

    @Test fun `person on the left gets a stop-short waypoint on the left facing them`() {
        val waypoint = plan(listOf(person(3, .25f, .4f, .7f))).waypoints.single()
        val estimate = waypoint.estimatedDistanceMeters!!
        val travel = hypot(waypoint.destination.x - pose.x.toDouble(), waypoint.destination.y - pose.y.toDouble())

        assertTrue(waypoint.bearingRadians > 0)
        assertEquals(16.1, Math.toDegrees(waypoint.bearingRadians), .2)
        assertTrue(waypoint.destination.y > pose.y)
        assertEquals(waypoint.bearingRadians, waypoint.destination.yaw.toDouble(), 1e-5)
        assertFalse(waypoint.destination.requiresVisualConfirmation)
        assertEquals(4.83, estimate, .02)
        assertEquals(VisiblePersonRoutePlanner.coarseTravel(estimate), travel, 1e-3)
        assertTrue(travel <= estimate / 1.5 - 1.0 + 1e-6)
    }

    @Test fun `box touching the frame edge only turns toward the person`() {
        val waypoint = plan(listOf(person(4, .7f, .2f, 1f))).waypoints.single()

        assertNull(waypoint.estimatedDistanceMeters)
        assertEquals(pose.x, waypoint.destination.x, 1e-5f)
        assertEquals(pose.y, waypoint.destination.y, 1e-5f)
        assertTrue(waypoint.destination.yaw < 0)
    }

    @Test fun `route visits nearest people first`() {
        val far = person(1, .5f, .45f, .65f)
        val near = person(2, .45f, .3f, .9f)
        val middle = person(3, .6f, .4f, .7f)

        assertEquals(listOf(2L, 3L, 1L), plan(listOf(far, near, middle)).waypoints.map { it.trackId })
    }

    @Test fun `received, too far, unstable and stale people are left out`() {
        val received = person(1, .3f, .4f, .7f)
        val tooFar = person(2, .5f, .5f, .6f)
        val unstable = person(3, .6f, .4f, .7f).copy(observations = 2)
        val stale = person(4, .7f, .4f, .7f, seenAt = now - 2_000)
        val ok = person(5, .4f, .4f, .7f)

        val result = plan(listOf(received, tooFar, unstable, stale, ok)) { it.trackId == 1L }

        assertEquals(listOf(5L), result.waypoints.map { it.trackId })
        assertTrue(result.message.contains("수령 기록 1명 제외"))
        assertTrue(result.message.contains("8m 이상 1명 제외"))
    }

    @Test fun `no camera geometry, map position or people means no route`() {
        val people = listOf(person(1, .5f, .4f, .7f))
        assertTrue(VisiblePersonRoutePlanner.plan(people, pose, null, now) { false }.waypoints.isEmpty())
        assertTrue(VisiblePersonRoutePlanner.plan(people, pose, CameraFov(.1, .1), now) { false }.waypoints.isEmpty())
        assertTrue(VisiblePersonRoutePlanner.plan(people, pose.copy(isInMapArea = false), fov, now) { false }.waypoints.isEmpty())
        assertTrue(plan(emptyList()).waypoints.isEmpty())
    }

    @Test fun `route is capped`() {
        val crowd = (1L..12L).map { person(it, .1f + it * .06f, .4f, .7f) }
        assertEquals(VisiblePersonRoutePlanner.MAX_PEOPLE, plan(crowd).waypoints.size)
    }

    @Test fun `every coarse move keeps clearance even if the estimate is 1_5x too far`() {
        var distance = 0.5
        while (distance <= VisiblePersonRoutePlanner.MAX_ESTIMATED_DISTANCE_METERS) {
            val travel = VisiblePersonRoutePlanner.coarseTravel(distance)
            assertTrue(travel == 0.0 || travel >= VisiblePersonRoutePlanner.MIN_STEP_METERS)
            assertTrue(travel <= VisiblePersonRoutePlanner.MAX_STEP_METERS)
            assertTrue("d=$distance travel=$travel", distance / 1.5 - travel >= 1.0 - 1e-9 || travel == 0.0)
            distance += .1
        }
        assertEquals(0.0, VisiblePersonRoutePlanner.coarseTravel(null), 0.0)
    }

    @Test fun `check turns toward an off-centre person, left is positive`() {
        val move = check(listOf(person(7, .3f, .4f, .7f)))

        assertTrue(move is VisiblePersonCheckMove.Turn)
        move as VisiblePersonCheckMove.Turn
        assertEquals(7L, move.trackId)
        assertEquals(13, move.degrees)
    }

    @Test fun `check steps straight ahead toward a centred far person`() {
        val move = check(listOf(person(8, .5f, .45f, .65f)))

        assertTrue(move is VisiblePersonCheckMove.Step)
        move as VisiblePersonCheckMove.Step
        assertEquals(999f, move.destination.yaw)
        assertEquals(pose.y, move.destination.y, 1e-5f)
        assertTrue(move.destination.x > pose.x)
        assertFalse(move.destination.requiresVisualConfirmation)
    }

    @Test fun `check waits for temi's range when the person is near or steps are used up`() {
        assertTrue(check(listOf(person(9, .5f, .1f, .9f))) is VisiblePersonCheckMove.Wait)
        assertTrue(check(listOf(person(9, .5f, .45f, .65f)), stepsUsed = 3) is VisiblePersonCheckMove.Wait)
    }

    @Test fun `check ignores people who already received`() {
        val served = person(1, .5f, .45f, .65f)
        val waiting = person(2, .3f, .4f, .7f)

        val move = check(listOf(served, waiting)) { it.trackId == 1L }

        assertEquals(2L, (move as VisiblePersonCheckMove.Turn).trackId)
        assertTrue(check(listOf(served)) { true } is VisiblePersonCheckMove.Wait)
    }

    private fun check(
        people: List<TrackedPerson>,
        stepsUsed: Int = 0,
        received: (PersonDeliveryTarget) -> Boolean = { false },
    ) = VisiblePersonRoutePlanner.nextCheckMove(people, pose, fov, now, stepsUsed, 3, received)
}
