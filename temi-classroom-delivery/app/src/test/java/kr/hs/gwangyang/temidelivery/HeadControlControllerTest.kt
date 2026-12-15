package kr.hs.gwangyang.temidelivery

import org.junit.Assert.*
import org.junit.Test

class HeadControlControllerTest {
    private class FakeRobot : HeadControlRobot {
        var data = HeadRobotSnapshot(true, true, 0, true, true, false)
        var failReads = false
        var ignoreTracking = false
        var deferModeChange = false
        val commands = mutableListOf<String>()
        override fun snapshot(): HeadRobotSnapshot {
            check(!failReads) { "connection lost" }
            return data
        }
        override fun setPersonTracking(enabled: Boolean): Boolean {
            if (data.greetMode) {
                commands += "leave-greet"
                if (deferModeChange) return false
                data = data.copy(greetMode = false)
            }
            commands += "track:$enabled"
            if (!ignoreTracking) data = data.copy(tracking = enabled, detection = enabled)
            return true
        }
        override fun tiltTo(degrees: Int) { commands += "tilt:$degrees" }
    }

    private class Fixture(initial: FeatureSettings = FeatureSettings()) {
        val robot = FakeRobot()
        var settings = initial
        var now = 0L
        var emergency = false
        val controller = HeadControlController(robot, { settings }, { settings = it }, { now }, { emergency })
        init { controller.setForeground(true) }
        fun tickAt(time: Long) { now = time; controller.tick() }
        fun tiltCount() = robot.commands.count { it.startsWith("tilt:") }
    }

    @Test fun `first launch reads existing tracking without changing robot`() {
        val f = Fixture()
        assertTrue(f.robot.commands.isEmpty())
        assertTrue(f.controller.state.value.tracking == true)
        assertNull(f.settings.personTrackingEnabled)
        assertFalse(f.settings.headAngleHoldEnabled)
    }

    @Test fun `apply turns off tracking before moving and preserves other settings`() {
        val f = Fixture(FeatureSettings(speechOutputEnabled = false, basketDeviceId = "custom-box"))
        assertTrue(f.controller.applyAngle(25).isSuccess)
        assertEquals(listOf("track:false", "tilt:25"), f.robot.commands)
        assertTrue(f.settings.headAngleHoldEnabled)
        assertEquals(25, f.settings.headAngleDegrees)
        assertFalse(f.settings.personTrackingEnabled!!)
        assertFalse(f.settings.speechOutputEnabled)
        assertEquals("custom-box", f.settings.basketDeviceId)
        assertEquals(0, f.controller.state.value.currentAngle)
        assertTrue(f.controller.state.value.status.contains("이동 중"))
    }

    @Test fun `out of range and missing permission cannot change settings or move`() {
        val f = Fixture()
        assertTrue(f.controller.applyAngle(-31).isFailure)
        assertTrue(f.controller.applyAngle(51).isFailure)
        f.robot.data = f.robot.data.copy(settingsAllowed = false)
        assertTrue(f.controller.applyAngle(20).isFailure)
        assertTrue(f.controller.setPersonTracking(false).isFailure)
        assertTrue(f.robot.commands.isEmpty())
        assertEquals(FeatureSettings(), f.settings)
    }

    @Test fun `tracking rejected by launcher prevents tilt and reports actual state`() {
        val f = Fixture()
        f.robot.ignoreTracking = true
        f.controller.applyAngle(20)
        assertEquals(0, f.tiltCount())
        assertTrue(f.controller.state.value.tracking == true)
        assertTrue(f.controller.state.value.status.contains("해제되지"))
        f.tickAt(10_000)
        assertEquals(listOf("track:false"), f.robot.commands)
    }

    @Test fun `stable angle does not receive repeated movement commands`() {
        val f = Fixture()
        f.controller.applyAngle(25)
        f.robot.data = f.robot.data.copy(angle = 23)
        f.tickAt(1_000)
        f.tickAt(5_000)
        assertEquals(1, f.tiltCount())
        assertTrue(f.controller.state.value.status.contains("유지 중"))
        f.robot.data = f.robot.data.copy(angle = 20)
        f.tickAt(6_000)
        assertEquals(2, f.tiltCount())
    }

    @Test fun `corrections are rate limited and stop when feedback never reaches target`() {
        val f = Fixture()
        f.controller.applyAngle(30)
        f.tickAt(2_999)
        assertEquals(1, f.tiltCount())
        f.tickAt(3_000)
        f.tickAt(6_000)
        f.tickAt(9_000)
        f.tickAt(12_000)
        f.tickAt(30_000)
        assertEquals(4, f.tiltCount())
        assertTrue(f.controller.state.value.status.contains("보정을 중단"))
        f.controller.setForeground(false)
        f.controller.setForeground(true)
        assertEquals(4, f.tiltCount())
        assertTrue(f.controller.applyAngle(20).isSuccess)
        assertEquals(5, f.tiltCount())
    }

    @Test fun `stop remains latched across ticks foreground changes and unrelated settings`() {
        val f = Fixture()
        f.controller.applyAngle(25)
        f.controller.pauseAfterStop()
        f.tickAt(5_000)
        f.settings = f.settings.copy(speechOutputEnabled = false)
        f.controller.setForeground(false)
        f.controller.setForeground(true)
        f.tickAt(10_000)
        assertEquals(1, f.tiltCount())
        assertTrue(f.controller.state.value.status.contains("정지 명령"))
        assertTrue(f.controller.applyAngle(25).isSuccess)
        assertEquals(2, f.tiltCount())
    }

    @Test fun `emergency blocks applying and tracking on but permits tracking off`() {
        val f = Fixture()
        f.emergency = true
        assertTrue(f.controller.applyAngle(20).isFailure)
        assertTrue(f.controller.setPersonTracking(true).isFailure)
        assertTrue(f.controller.setPersonTracking(false).isSuccess)
        assertEquals(listOf("track:false"), f.robot.commands)
        assertFalse(f.settings.headAngleHoldEnabled)
    }

    @Test fun `background charging and other robot actions suppress corrections`() {
        val f = Fixture()
        f.controller.applyAngle(-20)
        f.controller.setForeground(false)
        f.tickAt(4_000)
        assertEquals(1, f.tiltCount())
        f.robot.data = f.robot.data.copy(charging = true)
        f.controller.setForeground(true)
        f.tickAt(8_000)
        assertEquals(1, f.tiltCount())
        assertTrue(f.controller.applyAngle(20).isFailure)
        f.robot.data = f.robot.data.copy(charging = false)
        f.controller.setPaused("따라가기 중", true)
        f.controller.setPaused("로봇 들림", true)
        f.tickAt(12_000)
        f.controller.setPaused("따라가기 중", false)
        f.tickAt(16_000)
        assertEquals(1, f.tiltCount())
        f.controller.setPaused("로봇 들림", false)
        f.tickAt(20_000)
        assertEquals(2, f.tiltCount())
    }

    @Test fun `tracking on releases hold and tracking off never resumes an old hold`() {
        val f = Fixture()
        f.controller.applyAngle(20)
        assertTrue(f.controller.setPersonTracking(true).isSuccess)
        assertFalse(f.settings.headAngleHoldEnabled)
        assertTrue(f.controller.state.value.tracking == true)
        f.tickAt(6_000)
        assertEquals(1, f.tiltCount())
        assertTrue(f.controller.setPersonTracking(false).isSuccess)
        f.tickAt(10_000)
        assertEquals(1, f.tiltCount())
        assertFalse(f.settings.headAngleHoldEnabled)
        assertFalse(f.controller.state.value.tracking!!)
    }

    @Test fun `release stops future corrections without starting tracking`() {
        val f = Fixture()
        f.controller.applyAngle(20)
        f.controller.releaseAngle()
        f.tickAt(10_000)
        assertEquals(listOf("track:false", "tilt:20"), f.robot.commands)
        assertFalse(f.settings.headAngleHoldEnabled)
    }

    @Test fun `lost connection and invalid feedback never become a zero degree reading`() {
        val f = Fixture()
        f.controller.applyAngle(20)
        f.robot.failReads = true
        f.tickAt(5_000)
        assertEquals(1, f.tiltCount())
        assertNull(f.controller.state.value.currentAngle)
        assertFalse(f.controller.state.value.canControl)
        f.robot.failReads = false
        f.robot.data = f.robot.data.copy(angle = null)
        f.tickAt(10_000)
        assertEquals(1, f.tiltCount())
        f.robot.data = f.robot.data.copy(angle = 999)
        f.tickAt(15_000)
        assertEquals(1, f.tiltCount())
    }

    @Test fun `saved hold waits for connection and foreground before restoration`() {
        val robot = FakeRobot().apply { data = HeadRobotSnapshot() }
        var settings = FeatureSettings(headAngleHoldEnabled = true, headAngleDegrees = 15, personTrackingEnabled = false)
        val controller = HeadControlController(robot, { settings }, { settings = it }, { 0L })
        controller.tick()
        assertTrue(robot.commands.isEmpty())
        controller.setForeground(true)
        assertTrue(robot.commands.isEmpty())
        robot.data = HeadRobotSnapshot(true, true, 0, true, true, false)
        controller.tick()
        assertEquals(listOf("track:false", "tilt:15"), robot.commands)
    }

    @Test fun `greet mode exits before applying tracking or tilt`() {
        val f = Fixture()
        f.robot.data = f.robot.data.copy(greetMode = true)
        assertTrue(f.controller.applyAngle(20).isSuccess)
        assertEquals(listOf("leave-greet", "track:false", "tilt:20"), f.robot.commands)
    }

    @Test fun `asynchronous mode switch waits without sending tilt`() {
        val f = Fixture()
        f.robot.data = f.robot.data.copy(greetMode = true)
        f.robot.deferModeChange = true
        f.controller.applyAngle(20)
        f.tickAt(1_000)
        assertEquals(0, f.tiltCount())
        assertTrue(f.controller.state.value.status.contains("준비하는 중"))
        f.robot.data = f.robot.data.copy(greetMode = false)
        f.tickAt(2_000)
        assertEquals(1, f.tiltCount())
        assertEquals("track:false", f.robot.commands[f.robot.commands.lastIndex - 1])
    }

    @Test fun `failed mode switch times out and external greet mode suspends hold`() {
        val f = Fixture()
        f.robot.data = f.robot.data.copy(greetMode = true)
        f.robot.deferModeChange = true
        f.controller.applyAngle(20)
        f.tickAt(5_000)
        val countAtTimeout = f.robot.commands.size
        f.tickAt(10_000)
        assertEquals(countAtTimeout, f.robot.commands.size)
        assertEquals(0, f.tiltCount())
        f.robot.deferModeChange = false
        f.controller.applyAngle(20)
        assertEquals(1, f.tiltCount())
        f.robot.data = f.robot.data.copy(greetMode = true, tracking = false, detection = false)
        f.tickAt(15_000)
        assertEquals(1, f.tiltCount())
    }
    @Test fun `navigation does not move the screen unless the front sensor is on it`() {
        val f = Fixture()
        f.robot.data = f.robot.data.copy(angle = 20)
        f.controller.setNavigating(true)
        f.tickAt(5_000)
        assertEquals(0, f.tiltCount())
    }

    @Test fun `screen is held level while navigating with the front sensor on it`() {
        val f = Fixture(FeatureSettings(frontSonarOnScreen = true))
        f.robot.data = f.robot.data.copy(angle = 20)
        // None of these may keep a new trip from looking ahead.
        f.controller.pauseAfterStop()
        f.controller.setForeground(false)
        f.controller.setPaused(HEAD_PAUSE_HOME_BASE, true)
        f.controller.setPaused(HEAD_PAUSE_PERSON_CAMERA, true)

        f.controller.setNavigating(true)

        assertEquals(listOf("tilt:0"), f.robot.commands)
        assertFalse(f.settings.headAngleHoldEnabled)
        f.robot.data = f.robot.data.copy(angle = 1)
        f.tickAt(1_000)
        assertTrue(f.controller.state.value.status.contains("0° 고정"))

        f.controller.setNavigating(false)
        f.robot.data = f.robot.data.copy(angle = 20)
        f.tickAt(10_000)
        assertEquals(1, f.tiltCount())
    }

    @Test fun `level hold waits during emergency stop and when the robot is lifted`() {
        val f = Fixture(FeatureSettings(frontSonarOnScreen = true))
        f.robot.data = f.robot.data.copy(angle = 20)
        f.emergency = true
        f.controller.setNavigating(true)
        f.emergency = false
        f.controller.setPaused("로봇 들림", true)
        f.tickAt(5_000)
        assertEquals(0, f.tiltCount())
        f.controller.setPaused("로봇 들림", false)
        f.tickAt(6_000)
        assertEquals(1, f.tiltCount())
    }

    @Test fun `level hold gives up after repeated misses and retries on the next trip`() {
        val f = Fixture(FeatureSettings(frontSonarOnScreen = true))
        f.robot.data = f.robot.data.copy(angle = 20)
        f.controller.setNavigating(true)
        for (t in 1..20) f.tickAt(t * 1_000L)
        assertEquals(4, f.tiltCount())
        assertTrue(f.controller.state.value.status.contains("맞추지 못해"))

        f.controller.setNavigating(false)
        f.controller.setNavigating(true)
        assertEquals(5, f.tiltCount())
    }
}
