package kr.hs.gwangyang.temidelivery.roam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.NavigationEvent
import kr.hs.gwangyang.temidelivery.domain.NavigationStatus
import kr.hs.gwangyang.temidelivery.domain.RobotGateway
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoRoamControllerTest {
    private var clock = 0L
    private val robot = FakeRobot(listOf("home base", "배부1", "배부2"))
    private val roam = AutoRoamController(robot, now = { clock }).apply {
        setEnabled(true)
        setForeground(true)
    }

    @Test
    fun `waits for the idle delay then patrols saved locations at medium speed`() {
        clock = 59_000; roam.tick()
        assertTrue(robot.goTos.isEmpty())
        assertEquals(RoamPhase.WAITING, roam.state.value.phase)

        clock = 60_000; roam.tick()
        assertEquals(listOf("배부1"), robot.goTos)
        assertEquals(DeliverySpeed.MEDIUM, robot.lastSpeed)
        assertEquals(RoamPhase.MOVING, roam.state.value.phase)
    }

    @Test
    fun `dwells after arriving then moves on and never patrols to home base`() {
        clock = 60_000; roam.tick()
        roam.onNavigationEvent(event("배부1", NavigationStatus.COMPLETE))
        assertEquals(RoamPhase.DWELLING, roam.state.value.phase)

        clock = 74_000; roam.tick()
        assertEquals(1, robot.goTos.size)
        clock = 75_000; roam.tick()
        assertEquals(listOf("배부1", "배부2"), robot.goTos)

        roam.onNavigationEvent(event("배부2", NavigationStatus.COMPLETE))
        clock = 90_000; roam.tick()
        assertEquals(listOf("배부1", "배부2", "배부1"), robot.goTos)
    }

    @Test
    fun `touch while moving stops the robot and restarts the idle countdown`() {
        clock = 60_000; roam.tick()
        clock = 61_000; roam.onUserActivity()
        assertEquals(1, robot.stops)
        assertEquals(RoamPhase.WAITING, roam.state.value.phase)

        clock = 120_000; roam.tick()
        assertEquals(1, robot.goTos.size)
        clock = 121_000; roam.tick()
        assertEquals(2, robot.goTos.size)
    }

    @Test
    fun `a delivery mission takes over without a stop command`() {
        clock = 60_000; roam.tick()
        roam.setMissionBusy(true)
        assertEquals(0, robot.stops)
        assertEquals(RoamPhase.BLOCKED, roam.state.value.phase)
        clock = 500_000; roam.tick()
        assertEquals(1, robot.goTos.size)
    }

    @Test
    fun `listening stops patrol immediately`() {
        clock = 60_000; roam.tick()
        roam.setListening(true)
        assertEquals(1, robot.stops)
        assertEquals(RoamPhase.BLOCKED, roam.state.value.phase)
    }

    @Test
    fun `low battery sends temi to home base and waits there while charging`() {
        roam.onBattery(BatteryStatus(percent = 15, charging = false))
        clock = 10_000; roam.tick()
        assertEquals(listOf("home base"), robot.goTos)
        assertEquals(RoamPhase.GOING_HOME, roam.state.value.phase)

        roam.onNavigationEvent(event("home base", NavigationStatus.COMPLETE))
        roam.onBattery(BatteryStatus(percent = 16, charging = true))
        clock = 200_000; roam.tick()
        assertEquals(RoamPhase.CHARGING, roam.state.value.phase)
        assertEquals(1, robot.goTos.size)

        roam.onBattery(BatteryStatus(percent = 40, charging = true))
        roam.tick()
        assertEquals(listOf("home base", "배부1"), robot.goTos)
    }

    @Test
    fun `three blocked paths in a row halt patrol until someone resumes it`() {
        clock = 60_000; roam.tick()
        repeat(3) { i ->
            roam.onNavigationEvent(event(robot.goTos.last(), NavigationStatus.ABORT))
            clock += 30_000; roam.tick()
            if (i < 2) assertEquals(i + 2, robot.goTos.size)
        }
        assertEquals(RoamPhase.HALTED, roam.state.value.phase)
        assertEquals(3, robot.goTos.size)

        roam.resume()
        clock += 60_000; roam.tick()
        assertEquals(4, robot.goTos.size)
    }

    @Test
    fun `halt stops the robot and shows the stopped mode`() {
        clock = 60_000; roam.tick()
        roam.halt()
        assertEquals(1, robot.stops)
        assertEquals(
            RobotMode.STOPPED,
            robotModeOf(DeliveryPhase.IDLE, listening = false, roam = roam.state.value.phase, charging = false),
        )
    }

    @Test
    fun `events for other locations are ignored`() {
        clock = 60_000; roam.tick()
        roam.onNavigationEvent(event("교탁", NavigationStatus.COMPLETE))
        assertEquals(RoamPhase.MOVING, roam.state.value.phase)
    }

    @Test
    fun `stop beats listening beats delivery beats roaming`() {
        assertEquals(RobotMode.STOPPED, robotModeOf(DeliveryPhase.EMERGENCY_STOPPED, true, RoamPhase.MOVING, false))
        assertEquals(RobotMode.LISTENING, robotModeOf(DeliveryPhase.NAVIGATING, true, RoamPhase.MOVING, false))
        assertEquals(RobotMode.DELIVERING, robotModeOf(DeliveryPhase.NAVIGATING, false, RoamPhase.BLOCKED, false))
        assertEquals(RobotMode.ROAMING, robotModeOf(DeliveryPhase.IDLE, false, RoamPhase.DWELLING, false))
        assertEquals(RobotMode.CHARGING, robotModeOf(DeliveryPhase.IDLE, false, RoamPhase.WAITING, true))
        assertEquals(RobotMode.IDLE, robotModeOf(DeliveryPhase.COMPLETED, false, RoamPhase.WAITING, false))
    }

    @Test
    fun `outside the map temi waits instead of asking for an unreachable goTo`() {
        robot.pose = RobotPose(0f, 0f, 0f, isInMapArea = false)
        clock = 60_000; roam.tick()
        assertTrue(robot.goTos.isEmpty())
        assertEquals(null, roam.state.value.secondsUntilStart)
        assertTrue(roam.state.value.message.contains("지도 밖"))

        robot.pose = RobotPose(0f, 0f, 0f, isInMapArea = true)
        clock = 120_000; roam.tick()
        assertEquals(listOf("배부1"), robot.goTos)
    }

    @Test
    fun `temi covering the app mid-drive keeps the leg but blocks the next one`() {
        clock = 60_000; roam.tick()
        roam.setForeground(false)
        assertEquals(0, robot.stops)

        roam.onNavigationEvent(event("배부1", NavigationStatus.COMPLETE))
        clock = 200_000; roam.tick()
        assertEquals(listOf("배부1"), robot.goTos)

        roam.setForeground(true)
        clock = 260_000; roam.tick()
        assertEquals(listOf("배부1", "배부2"), robot.goTos)
    }

    @Test
    fun `a leg with no result from temi times out, stops the robot and counts as a failure`() {
        clock = 60_000; roam.tick()
        clock = 359_000; roam.tick()
        assertEquals(0, robot.stops)

        clock = 360_000; roam.tick()
        assertEquals(1, robot.stops)
        assertEquals(RoamPhase.WAITING, roam.state.value.phase)

        repeat(2) {
            clock += 60_000; roam.tick()
            clock += 300_000; roam.tick()
        }
        assertEquals(3, robot.stops)
        assertEquals(RoamPhase.HALTED, roam.state.value.phase)
    }

    @Test
    fun `re-planning mid-leg re-sends the leg slowly and keeps later legs slow for a while`() {
        clock = 60_000; roam.tick()
        assertEquals(DeliverySpeed.MEDIUM, robot.lastSpeed)
        roam.onNavigationEvent(event("배부1", NavigationStatus.GOING))
        roam.onNavigationEvent(event("배부1", NavigationStatus.CALCULATING))
        assertEquals(listOf("배부1", "배부1"), robot.goTos)
        assertEquals(DeliverySpeed.VERY_SLOW, robot.lastSpeed)
        assertTrue(roam.state.value.obstacleNearby)

        // temi may abort the goal the slow re-send replaced; that is not a failed leg.
        roam.onNavigationEvent(event("배부1", NavigationStatus.ABORT))
        assertEquals(RoamPhase.MOVING, roam.state.value.phase)

        roam.onNavigationEvent(event("배부1", NavigationStatus.COMPLETE))
        clock = 75_000; roam.tick()
        assertEquals(DeliverySpeed.VERY_SLOW, robot.lastSpeed)
        roam.onNavigationEvent(event("배부2", NavigationStatus.COMPLETE))
        clock = 90_000; roam.tick()
        assertEquals(DeliverySpeed.MEDIUM, robot.lastSpeed)
    }

    @Test
    fun `a real abort is not swallowed and slows the next leg`() {
        val slow = AutoRoamController(robot, now = { clock }, config = AutoRoamConfig(obstacleSlowMillis = 60_000)).apply {
            setEnabled(true)
            setForeground(true)
        }
        clock = 60_000; slow.tick()
        slow.onNavigationEvent(event("배부1", NavigationStatus.GOING))
        slow.onNavigationEvent(event("배부1", NavigationStatus.ABORT))
        assertEquals(1, robot.goTos.size)
        assertEquals(RoamPhase.DWELLING, slow.state.value.phase)
        clock = 90_000; slow.tick()
        assertEquals(2, robot.goTos.size)
        assertEquals(DeliverySpeed.VERY_SLOW, robot.lastSpeed)
    }

    @Test
    fun `map lap drives the planned points in order without dwelling and loops`() {
        val job = Job()
        val lap = listOf(LoopWaypoint(1f, 1f, 0f), LoopWaypoint(2f, 1f, 0f), LoopWaypoint(2f, 2f, 0f))
        val mapRoam = AutoRoamController(robot, now = { clock }, loopLoader = { lap }).apply {
            start(CoroutineScope(Dispatchers.Unconfined + job))
            setEnabled(true)
            setForeground(true)
        }
        try {
            clock = 60_000; mapRoam.tick()
            assertEquals(listOf("(1.0,1.0)"), robot.goTos)
            assertEquals("순찰 지점 1/3", mapRoam.state.value.target)

            // goToPosition events carry no saved-location name.
            mapRoam.onNavigationEvent(event("", NavigationStatus.COMPLETE))
            clock = 60_500; mapRoam.tick()
            assertEquals(listOf("(1.0,1.0)", "(2.0,1.0)"), robot.goTos)

            mapRoam.onNavigationEvent(event("", NavigationStatus.ABORT))
            clock = 63_500; mapRoam.tick()
            mapRoam.onNavigationEvent(event("", NavigationStatus.COMPLETE))
            clock = 64_000; mapRoam.tick()
            assertEquals(listOf("(1.0,1.0)", "(2.0,1.0)", "(2.0,2.0)", "(1.0,1.0)"), robot.goTos)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `an unreadable map falls back to saved locations`() {
        val job = Job()
        val mapRoam = AutoRoamController(robot, now = { clock }, loopLoader = { null }).apply {
            start(CoroutineScope(Dispatchers.Unconfined + job))
            setEnabled(true)
            setForeground(true)
        }
        try {
            clock = 60_000; mapRoam.tick()
            assertEquals(listOf("배부1"), robot.goTos)
        } finally {
            job.cancel()
        }
    }

    private fun event(location: String, status: NavigationStatus) = NavigationEvent(location, status, 0, "")

    private class FakeRobot(locations: List<String>) : RobotGateway {
        val goTos = mutableListOf<String>()
        var lastSpeed: DeliverySpeed? = null
        var stops = 0
        var pose: RobotPose? = null
        override val isReady = MutableStateFlow(true)
        override val savedLocations = MutableStateFlow(locations)
        override val navigationEvents: Flow<NavigationEvent> = emptyFlow()
        override fun refreshRobotState() = Unit
        override fun currentPose(): RobotPose? = pose
        override fun navigateTo(destination: Destination, speed: DeliverySpeed, highAccuracyArrival: Boolean) {
            goTos += when (destination) {
                is Destination.SavedLocation -> destination.name
                is Destination.Coordinate -> "(${destination.x},${destination.y})"
            }
            lastSpeed = speed
        }
        override fun stopMovement() { stops += 1 }
        override fun followMe(speed: DeliverySpeed) = Unit
        override fun speak(text: String) = Unit
        override fun startDefaultNlu(text: String) = Unit
    }
}
