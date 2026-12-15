package kr.hs.gwangyang.temidelivery

import com.robotemi.sdk.listeners.OnBeWithMeStatusChangedListener
import com.robotemi.sdk.listeners.OnDetectionStateChangedListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonFollowControllerTest {
    private var clock = 0L
    private var follows = 0
    private var stops = 0
    private val controller = PersonFollowController(
        follow = { follows++ },
        stop = { stops++ },
        onFollowing = {},
        log = { _, _ -> },
        now = { clock },
    )

    @Test
    fun `follows a person who steps up while temi is idle`() {
        controller.setAllowed(true)
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)

        assertTrue(controller.isFollowing)
        assertEquals(1, follows)
    }

    @Test
    fun `does not follow while temi is busy, but starts once it is free`() {
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)
        assertEquals(0, follows)

        controller.setAllowed(true)
        assertEquals(1, follows)
    }

    @Test
    fun `becoming busy stops the robot`() {
        controller.setAllowed(true)
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)

        controller.setAllowed(false)

        assertFalse(controller.isFollowing)
        assertEquals(1, stops)
    }

    @Test
    fun `waits before following again after losing the person`() {
        controller.setAllowed(true)
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)
        controller.onBeWithMeStatus(OnBeWithMeStatusChangedListener.ABORT)
        assertFalse(controller.isFollowing)
        assertEquals(0, stops) // temi already stopped by itself

        clock += PersonFollowController.COOLDOWN_MILLIS - 1
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)
        assertEquals(1, follows)

        clock += 1
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)
        assertEquals(2, follows)
    }

    @Test
    fun `gives up after the maximum follow time`() {
        controller.setAllowed(true)
        controller.onDetectionState(OnDetectionStateChangedListener.DETECTED)

        clock += PersonFollowController.MAX_FOLLOW_MILLIS
        controller.tick()

        assertFalse(controller.isFollowing)
        assertEquals(1, stops)
    }
}
