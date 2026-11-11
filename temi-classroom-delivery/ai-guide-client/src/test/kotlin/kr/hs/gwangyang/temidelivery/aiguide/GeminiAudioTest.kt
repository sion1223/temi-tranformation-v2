package kr.hs.gwangyang.temidelivery.aiguide

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class GeminiAudioTest {
    private fun wav(): ByteArray {
        val result = ByteArray(58)
        val bytes = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(50).put("WAVE".toByteArray())
        bytes.put("JUNK".toByteArray()).putInt(1).put(7).put(0)
        bytes.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(24000).putInt(48000).putShort(2).putShort(16)
        bytes.put("data".toByteArray()).putInt(4).put(byteArrayOf(1, 2, 3, 4))
        return result
    }
    @Test fun `decodes Gemini PCM WAV with extra padded RIFF chunks`() {
        val speech = PcmSpeechDecoder.decode(wav())
        assertEquals(24000, speech.sampleRate)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), speech.samples)
    }
    @Test fun `rejects truncated wrong rate and non PCM audio`() {
        assertThrows(IllegalArgumentException::class.java) { PcmSpeechDecoder.decode(wav().copyOf(55)) }
        val wrongRate = wav().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(34, 16000) }
        assertThrows(IllegalArgumentException::class.java) { PcmSpeechDecoder.decode(wrongRate) }
        val wrongFormat = wav().also { it[30] = 3 }
        assertThrows(IllegalArgumentException::class.java) { PcmSpeechDecoder.decode(wrongFormat) }
    }
    @Test fun `voice gateway accepts Gemini answers and rejects missing response text`() {
        val gateway = HttpVoiceRoutingGateway(SupplyGuideClientConfig(true, "http://127.0.0.1", "test"))
        val json = """{"success":true,"data":{"transcript":"안녕","destination":"assistant","model":"gemini-3.8-flash","durationMs":500,"answer":"안녕하세요."}}"""
        val route = gateway.parseRoute(json)
        assertEquals(VoiceRouteDestination.ASSISTANT, route.destination)
        assertEquals("안녕하세요.", route.answer)
        assertThrows(IllegalArgumentException::class.java) { gateway.parseRoute(json.replace("안녕하세요.", "")) }
    }

    private val voiceGateway = HttpVoiceRoutingGateway(SupplyGuideClientConfig(true, "http://127.0.0.1", "test"))
    private fun deviceRoute(command: String, destination: String = "device_command") =
        """{"success":true,"data":{"transcript":"음량 조절해","destination":"$destination","model":"gemini-3.8-flash","durationMs":500,"deviceCommand":$command}}"""

    @Test fun `voice gateway accepts typed relative absolute and mute volume commands`() {
        for (level in listOf(0, 5, 10)) {
            val route = voiceGateway.parseRoute(deviceRoute("""{"action":"volume_set","level":$level}"""))
            assertEquals(VoiceRouteDestination.DEVICE_COMMAND, route.destination)
            assertEquals(DeviceCommand(DeviceCommandAction.VOLUME_SET, level), route.deviceCommand)
        }
        assertEquals(DeviceCommand(DeviceCommandAction.VOLUME_UP),
            voiceGateway.parseRoute(deviceRoute("""{"action":"volume_up","level":null}""")).deviceCommand)
        assertEquals(DeviceCommand(DeviceCommandAction.VOLUME_DOWN),
            voiceGateway.parseRoute(deviceRoute("""{"action":"volume_down","level":null}""")).deviceCommand)
    }

    @Test fun `voice gateway rejects untrusted actions extra fields and invalid numeric values`() {
        val invalid = listOf(
            """{"action":"play_music","level":null}""", """{"action":"goTo","level":5}""",
            """{"action":"volume_up","level":1}""", """{"action":"volume_down"}""",
            """{"action":"volume_set","level":null}""", """{"action":"volume_set","level":5,"method":"goTo"}""",
        ) + listOf("-1", "11", "2.5", "\"5\"").map { """{"action":"volume_set","level":$it}""" }
        for (command in invalid) {
            assertTrue("Unexpectedly accepted $command", runCatching { voiceGateway.parseRoute(deviceRoute(command)) }.isFailure)
        }
    }

    @Test fun `voice gateway rejects missing command or command attached to another destination`() {
        assertTrue(runCatching { voiceGateway.parseRoute(deviceRoute("null")) }.isFailure)
        for (destination in listOf("robot_command", "school_assistant", "assistant", "temi_builtin")) {
            assertTrue(runCatching {
                voiceGateway.parseRoute(deviceRoute("""{"action":"volume_set","level":5}""", destination))
            }.isFailure)
        }
    }
}
