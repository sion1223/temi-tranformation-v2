package kr.hs.gwangyang.temidelivery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeypadVoiceGateTest {
    @Test fun blocksUntilOneSecondAndDiscardsOldAudio() {
        var time = 0L
        val gate = KeypadVoiceGate { time }
        val stale = gate.generation
        assertTrue(gate.accepts(stale))
        gate.open()
        time += 60_000
        assertTrue(gate.blocked)
        gate.close()
        time += 999
        assertTrue(gate.blocked)
        time++
        assertTrue(gate.accepts(gate.generation))
        assertFalse(gate.accepts(stale))
    }

    @Test fun reopeningOverridesPreviousTimer() {
        var time = 0L
        val gate = KeypadVoiceGate { time }
        gate.open()
        gate.close()
        time += 500
        gate.open()
        time += 500
        assertTrue(gate.blocked)
        gate.close()
        time += 999
        assertTrue(gate.blocked)
        time++
        assertFalse(gate.blocked)
    }
}
