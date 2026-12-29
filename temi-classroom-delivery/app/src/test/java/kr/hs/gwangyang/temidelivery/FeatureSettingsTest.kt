package kr.hs.gwangyang.temidelivery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureSettingsTest {
    @Test
    fun `defaults keep features available with hands free temi voice mode`() {
        val settings = FeatureSettings()

        assertTrue(settings.aiAssistantEnabled)
        assertTrue(settings.speechOutputEnabled)
        assertTrue(settings.voiceInputEnabled)
        assertTrue(settings.canListenForWakeWord)
        assertTrue(settings.keepScreenOnEnabled)
        assertTrue(settings.immersiveModeEnabled)
        assertTrue(settings.blockBackEnabled)
        assertTrue(settings.deliveryControlsEnabled)
        assertFalse(settings.basketIntegrationEnabled)
        assertEquals("http://192.168.105.177", settings.basketBaseUrl)
        assertEquals("basket-01", settings.basketDeviceId)
        assertEquals(VoiceActivationMode.TAP_TO_TALK, settings.voiceActivationMode)
        assertFalse(settings.followPersonEnabled)
        assertEquals(20_000L, MAX_VOICE_RECORDING_MILLIS)
    }

    @Test
    fun `wake word can be disabled independently of the voice button`() {
        for (mode in VoiceActivationMode.entries) {
            val manual = FeatureSettings(voiceActivationMode = mode, wakeWordEnabled = false)
            assertTrue(manual.voiceInputEnabled)
            assertFalse(manual.canListenForWakeWord)
            val handsFree = manual.copy(wakeWordEnabled = true)
            assertTrue(handsFree.canListenForWakeWord)
            assertFalse(handsFree.copy(voiceInputEnabled = false).canListenForWakeWord)
        }
    }

    @Test
    fun `unknown or retired voice mode falls back to tapping the screen`() {
        assertEquals(
            VoiceActivationMode.TAP_TO_TALK,
            VoiceActivationMode.fromStoredValue("future-mode"),
        )
        assertEquals(
            VoiceActivationMode.TAP_TO_TALK,
            VoiceActivationMode.fromStoredValue("TEMI_WAKE_WORD"),
        )
    }

    @Test
    fun `Arduino runtime settings normalize URL and map to basket config`() {
        val config = FeatureSettings(
            basketIntegrationEnabled = true,
            basketBaseUrl = "  http://192.168.4.1/  ",
            basketDeviceId = " basket-01 ",
            basketDeviceToken = " local-token ",
        ).toBasketClientConfig()

        assertTrue(config.enabled)
        assertEquals("http://192.168.4.1", config.baseUrl)
        assertEquals("basket-01", config.expectedDeviceId)
        assertEquals("local-token", config.deviceToken)
    }

    @Test
    fun `legacy basket endpoint migrates without changing custom endpoints`() {
        assertEquals(
            DEFAULT_BASKET_BASE_URL,
            migrateLegacyBasketBaseUrl("http://192.168.104.252/"),
        )
        assertEquals(
            "http://192.168.4.1",
            migrateLegacyBasketBaseUrl("http://192.168.4.1"),
        )
    }
}
