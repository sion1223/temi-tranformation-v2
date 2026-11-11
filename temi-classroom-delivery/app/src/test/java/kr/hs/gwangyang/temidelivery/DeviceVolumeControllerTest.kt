package kr.hs.gwangyang.temidelivery

import kr.hs.gwangyang.temidelivery.aiguide.DeviceCommand
import kr.hs.gwangyang.temidelivery.aiguide.DeviceCommandAction
import org.junit.Assert.*
import org.junit.Test

class DeviceVolumeControllerTest {
    private class Device {
        var ready = true
        var permission = true
        var level = 5
        var readFailure = false
        var writeFailure = false
        var reads = 0
        val writes = mutableListOf<Int>()
        val controller = DeviceVolumeController(
            isReady = { ready }, canChangeSettings = { permission },
            readVolume = { reads++; check(!readFailure); level },
            writeVolume = { check(!writeFailure); writes.add(it); level = it },
        )
    }

    @Test fun `relative volume changes stay in range including unmuting from zero`() {
        val device = Device()
        assertEquals(6, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_UP)).getOrThrow())
        assertEquals(5, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_DOWN)).getOrThrow())
        device.level = 10
        assertEquals(10, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_UP)).getOrThrow())
        device.level = 0
        assertEquals(0, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_DOWN)).getOrThrow())
        assertEquals(1, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_UP)).getOrThrow())
        assertEquals(listOf(6, 5, 10, 0, 1), device.writes)
    }

    @Test fun `absolute volume and mute do not depend on a stale current volume`() {
        val device = Device().also { it.readFailure = true }
        for (level in listOf(0, 5, 10)) {
            assertEquals(level, device.controller.execute(DeviceCommand(DeviceCommandAction.VOLUME_SET, level)).getOrThrow())
        }
        assertEquals(0, device.reads)
        assertEquals(listOf(0, 5, 10), device.writes)
    }

    @Test fun `disconnected or unpermitted robot never receives a volume request`() {
        for (command in listOf(DeviceCommand(DeviceCommandAction.VOLUME_UP), DeviceCommand(DeviceCommandAction.VOLUME_SET, 0))) {
            val device = Device().also { it.ready = false }
            assertTrue(device.controller.execute(command).isFailure)
            device.ready = true
            device.permission = false
            assertTrue(device.controller.execute(command).isFailure)
            assertEquals(0, device.reads)
            assertTrue(device.writes.isEmpty())
        }
    }

    @Test fun `invalid current readings and SDK failures do not report success`() {
        val device = Device()
        val command = DeviceCommand(DeviceCommandAction.VOLUME_DOWN)
        for (level in listOf(-1, 11)) {
            device.level = level
            assertTrue(device.controller.execute(command).isFailure)
        }
        device.readFailure = true
        assertTrue(device.controller.execute(command).isFailure)
        device.readFailure = false
        device.level = 5
        device.writeFailure = true
        assertTrue(device.controller.execute(command).isFailure)
        assertTrue(device.writes.isEmpty())
    }
}
