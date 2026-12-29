package kr.hs.gwangyang.temidelivery.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeGuardedRobotGatewayTest {
    private var clock = 10_000L
    private val robot = FakeRobot()
    private var halts = 0
    private var screenLevel = true
    private val guard = RangeGuardedRobotGateway(
        delegate = robot,
        now = { clock },
        haltWheels = { halts += 1 },
        frontSensorAimed = { screenLevel },
    )
    private val forwarded = mutableListOf<NavigationEvent>()
    private val classroom = Destination.SavedLocation("1-1")

    init {
        guard.start(CoroutineScope(Dispatchers.Unconfined))
        CoroutineScope(Dispatchers.Unconfined).launch { guard.navigationEvents.collect { forwarded += it } }
        guard.setEnabled(true)
    }

    @Test
    fun `clear path sends the goal to temi`() {
        read(front = 2_000)

        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = true)

        assertEquals(listOf(classroom), robot.goals)
        assertNull(guard.state.value.pausedBy)
    }

    @Test
    fun `front obstacle stops temi, hides its abort and re-sends the goal once clear`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = true)

        advance(100)
        read(front = 380)
        assertEquals(1, halts)
        assertEquals(RangeBlock.FRONT, guard.state.value.pausedBy)
        assertEquals(listOf(RangeBlock.FRONT.spoken), robot.spoken)

        robot.emit(NavigationEvent("1-1", NavigationStatus.ABORT, 0, "stopped"))
        assertTrue(forwarded.isEmpty())

        // Just past the stop distance is not enough: the release distance is farther.
        advance(100)
        read(front = 500)
        advance(2_000)
        read(front = 500)
        assertEquals(1, robot.goals.size)

        advance(100)
        read(front = 1_500)
        advance(1_000)
        read(front = 1_500)
        assertEquals(1, robot.goals.size)
        advance(600)
        read(front = 1_500)

        assertEquals(listOf(classroom, classroom), robot.goals)
        assertNull(guard.state.value.pausedBy)
        assertTrue(forwarded.isEmpty())
    }

    @Test
    fun `stop distance grows with speed`() {
        read(front = 500)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        assertEquals(1, robot.goals.size)

        guard.navigateTo(classroom, DeliverySpeed.MEDIUM, highAccuracyArrival = false)

        assertEquals(1, robot.goals.size)
        assertEquals(RangeBlock.FRONT, guard.state.value.pausedBy)
        assertEquals(1, halts)
    }

    @Test
    fun `side sensor too close stops temi`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        read(front = 2_000, right = 90)

        assertEquals(1, halts)
        assertEquals(RangeBlock.RIGHT, guard.state.value.pausedBy)
    }

    @Test
    fun `no sensor data holds the goal instead of driving blind`() {
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        assertTrue(robot.goals.isEmpty())
        assertEquals(0, halts)
        assertEquals(RangeBlock.SENSOR_LOST, guard.state.value.pausedBy)

        read(front = 2_000)
        advance(1_600)
        read(front = 2_000)

        assertEquals(listOf(classroom), robot.goals)
    }

    @Test
    fun `readings that stop arriving stop temi`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        advance(1_200)
        guard.onReading(null)

        assertEquals(1, halts)
        assertEquals(RangeBlock.SENSOR_LOST, guard.state.value.pausedBy)
    }

    @Test
    fun `a sensor that never reported counts as lost`() {
        guard.onReading(
            RangeReading(
                front = RangeSample(2_000, 50),
                left = RangeSample(null, null),
                right = RangeSample(2_000, 50),
                receivedAtMillis = clock,
            ),
        )

        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        assertTrue(robot.goals.isEmpty())
        assertEquals(RangeBlock.SENSOR_LOST, guard.state.value.pausedBy)
    }

    @Test
    fun `way blocked too long reports an abort for the leg`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        read(front = 200)

        advance(30_000)
        read(front = 200)

        assertEquals(1, forwarded.size)
        val abort = forwarded.single()
        assertEquals(NavigationStatus.ABORT, abort.status)
        assertEquals("1-1", abort.location)
        assertEquals(RANGE_GUARD_ABORT_ID, abort.descriptionId)
        assertFalse(guard.state.value.guarding)

        advance(5_000)
        read(front = 2_000)
        assertEquals(1, robot.goals.size)
    }

    @Test
    fun `arrival ends guarding so a person stepping up does not stop temi`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        robot.emit(NavigationEvent("1-1", NavigationStatus.COMPLETE, 0, ""))

        read(front = 100)

        assertEquals(0, halts)
        assertEquals(1, forwarded.size)
        assertTrue(robot.spoken.isEmpty())
    }

    @Test
    fun `a stop during a hold cancels the re-send`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        read(front = 200)

        guard.stopMovement()
        advance(5_000)
        read(front = 2_000)

        assertEquals(1, robot.goals.size)
        assertEquals(1, robot.stops)
    }

    @Test
    fun `front is ignored on the last steps to a person`() {
        val person = Destination.Coordinate(1f, 0f, 0f, displayName = "사람 앞")
        robot.pose = RobotPose(0.6f, 0f, 0f, isInMapArea = true)
        read(front = 2_000)
        guard.navigateTo(person, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        read(front = 250)

        assertEquals(0, halts)

        read(front = 250, left = 80)
        assertEquals(1, halts)
        assertEquals(RangeBlock.LEFT, guard.state.value.pausedBy)
    }

    @Test
    fun `disabled guard passes goals through without sensors`() {
        guard.setEnabled(false)

        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        robot.emit(NavigationEvent("1-1", NavigationStatus.ABORT, 0, "blocked"))

        assertEquals(listOf(classroom), robot.goals)
        assertEquals(1, forwarded.size)
    }

    @Test
    fun `turning the guard off releases a held goal`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)
        read(front = 200)

        guard.setEnabled(false)

        assertEquals(listOf(classroom, classroom), robot.goals)
        assertNull(guard.state.value.pausedBy)
    }

    @Test
    fun `a tilted screen holds the goal until it is level again`() {
        screenLevel = false
        read(front = 2_000)

        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        assertTrue(robot.goals.isEmpty())
        assertEquals(RangeBlock.FRONT_AIMING, guard.state.value.pausedBy)
        assertTrue(guard.state.value.guarding)

        screenLevel = true
        read(front = 2_000)
        advance(1_600)
        read(front = 2_000)

        assertEquals(listOf(classroom), robot.goals)
        assertNull(guard.state.value.pausedBy)
    }

    @Test
    fun `a screen tilting while driving stops temi`() {
        read(front = 2_000)
        guard.navigateTo(classroom, DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        screenLevel = false
        advance(100)
        read(front = 2_000)

        assertEquals(1, halts)
        assertEquals(RangeBlock.FRONT_AIMING, guard.state.value.pausedBy)
    }

    @Test
    fun `screen angle does not matter on the last steps to a person`() {
        screenLevel = false
        robot.pose = RobotPose(1.0f, 1.0f, 0f, true)
        read(front = 2_000)

        guard.navigateTo(Destination.Coordinate(1.2f, 1.0f, 0f, "학생"), DeliverySpeed.VERY_SLOW, highAccuracyArrival = false)

        assertEquals(1, robot.goals.size)
    }

    @Test
    fun `follow starts when the sensors are clear`() {
        read(front = 600)

        guard.followMe(DeliverySpeed.SLOW)

        assertEquals(1, robot.follows)
        assertTrue(guard.state.value.followGuarding)
        assertTrue(guard.isGuarding)
    }

    @Test
    fun `follow is refused without sensor data`() {
        val failure = runCatching { guard.followMe(DeliverySpeed.SLOW) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(0, robot.follows)
        assertEquals(listOf(RangeBlock.SENSOR_LOST.followSpoken), robot.spoken)
    }

    @Test
    fun `follow ignores the person at a normal distance but stops when about to touch`() {
        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)

        read(front = 450)
        assertEquals(0, halts)

        read(front = 250)
        assertEquals(1, halts)
        assertEquals(listOf(RangeBlock.FRONT.followSpoken), robot.spoken)
        assertFalse(guard.state.value.followGuarding)

        // Ended, not held: a clear way does not restart the follow by itself.
        advance(5_000)
        read(front = 2_000)
        assertEquals(1, robot.follows)
        assertEquals(1, halts)
    }

    @Test
    fun `follow stops when a side gets too close`() {
        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)

        read(front = 2_000, left = 100)

        assertEquals(1, halts)
        assertEquals(listOf(RangeBlock.LEFT.followSpoken), robot.spoken)
    }

    @Test
    fun `follow stops when readings stop arriving`() {
        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)

        advance(1_200)
        guard.onReading(null)

        assertEquals(1, halts)
        assertEquals(listOf(RangeBlock.SENSOR_LOST.followSpoken), robot.spoken)
    }

    @Test
    fun `follow skips the front sensor while the screen looks at the person`() {
        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)

        screenLevel = false
        read(front = 100)
        assertEquals(0, halts)

        read(front = 100, right = 80)
        assertEquals(1, halts)
    }

    @Test
    fun `stop and disabling end follow guarding`() {
        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)
        guard.stopMovement()
        read(front = 100)
        assertEquals(0, halts)

        read(front = 2_000)
        guard.followMe(DeliverySpeed.SLOW)
        guard.setEnabled(false)
        read(front = 100)
        assertEquals(0, halts)
        assertFalse(guard.state.value.followGuarding)
    }

    @Test
    fun `disabled guard follows without sensors`() {
        guard.setEnabled(false)

        guard.followMe(DeliverySpeed.SLOW)

        assertEquals(1, robot.follows)
    }

    private fun advance(millis: Long) {
        clock += millis
    }

    private fun read(front: Int, left: Int = 2_000, right: Int = 2_000) {
        guard.onReading(
            RangeReading(
                front = RangeSample(front, 50),
                left = RangeSample(left, 50),
                right = RangeSample(right, 50),
                receivedAtMillis = clock,
            ),
        )
    }

    private class FakeRobot : RobotGateway {
        private val events = MutableSharedFlow<NavigationEvent>(extraBufferCapacity = 16)
        override val isReady = MutableStateFlow(true)
        override val savedLocations = MutableStateFlow(listOf("1-1"))
        override val navigationEvents: Flow<NavigationEvent> = events
        val goals = mutableListOf<Destination>()
        val spoken = mutableListOf<String>()
        var stops = 0
        var follows = 0
        var pose: RobotPose? = null

        fun emit(event: NavigationEvent) {
            check(events.tryEmit(event))
        }

        override fun refreshRobotState() = Unit

        override fun currentPose(): RobotPose? = pose

        override fun navigateTo(destination: Destination, speed: DeliverySpeed, highAccuracyArrival: Boolean) {
            goals += destination
        }

        override fun stopMovement() {
            stops += 1
        }

        override fun followMe(speed: DeliverySpeed) {
            follows += 1
        }

        override fun speak(text: String) {
            spoken += text
        }

        override fun startDefaultNlu(text: String) = Unit
    }
}
