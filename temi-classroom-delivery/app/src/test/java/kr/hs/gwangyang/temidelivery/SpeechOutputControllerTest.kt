package kr.hs.gwangyang.temidelivery

import kr.hs.gwangyang.temidelivery.aiguide.PcmSpeech
import kr.hs.gwangyang.temidelivery.aiguide.SpeechSynthesisGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SpeechOutputControllerTest {
    private class Player : SpeechPlayer {
        val heard = mutableListOf<Int>()
        var stops = 0
        override suspend fun play(speech: PcmSpeech) { heard.add(speech.samples[0].toInt()) }
        override fun stop() { stops++ }
    }
    @Test fun `late synthesis after cancellation cannot play over a new utterance`() = runBlocking {
        val oldReply = CompletableDeferred<PcmSpeech>()
        val player = Player()
        val gateway = object : SpeechSynthesisGateway {
            override suspend fun synthesize(text: String): Result<PcmSpeech> = Result.success(
                if (text == "old") withContext(NonCancellable) { oldReply.await() } else PcmSpeech(byteArrayOf(2, 0), 24000))
        }
        val errors = mutableListOf<String>()
        val output = SpeechOutputController(gateway, player, this, { true }, errors::add)
        output.speak("old"); yield()
        output.speak("new"); yield()
        oldReply.complete(PcmSpeech(byteArrayOf(1, 0), 24000)); yield(); yield()
        output.stop()
        assertEquals(listOf(2), player.heard)
        assertTrue(errors.isEmpty())
    }
    @Test fun `disabled speech and missing server never fall back to robot TTS`() = runBlocking {
        var calls = 0
        val gateway = object : SpeechSynthesisGateway {
            override suspend fun synthesize(text: String): Result<PcmSpeech> { calls++; error("unexpected") }
        }
        val player = Player()
        val output = SpeechOutputController(gateway, player, this, { false }, { error("unexpected") })
        output.speak("안내"); yield()
        assertEquals(0, calls)
        val errors = mutableListOf<String>()
        SpeechOutputController(null, player, this, { true }, errors::add).speak("안내")
        assertEquals(1, errors.size)
        assertTrue(player.heard.isEmpty())
    }
    @Test fun `recording or background pause prevents synthesis until resumed`() = runBlocking {
        var calls = 0
        val gateway = object : SpeechSynthesisGateway {
            override suspend fun synthesize(text: String): Result<PcmSpeech> {
                calls++; return Result.success(PcmSpeech(byteArrayOf(3, 0), 24000))
            }
        }
        val player = Player()
        val output = SpeechOutputController(gateway, player, this, { true }, { error(it) })
        output.setPaused(true); output.speak("녹음 중"); yield()
        assertEquals(0, calls)
        output.setPaused(false); output.speak("완료"); yield()
        assertEquals(listOf(3), player.heard)
        output.stop()
    }
}
