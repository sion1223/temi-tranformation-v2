package kr.hs.gwangyang.temidelivery

import kr.hs.gwangyang.temidelivery.aiguide.PcmSpeech
import kr.hs.gwangyang.temidelivery.aiguide.SpeechSynthesisGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

interface SpeechPlayer {
    suspend fun play(speech: PcmSpeech)
    fun stop()
}

/** Latest utterance wins; cancellation must also discard late HTTP completions. */
class SpeechOutputController(
    private val gateway: SpeechSynthesisGateway?,
    private val player: SpeechPlayer,
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val onError: (String) -> Unit,
    /** Reports each spoken reply: text, synthesis time, playback time, and the failure if any. */
    private val onSpoken: (text: String, synthMs: Long, playMs: Long?, error: String?) -> Unit = { _, _, _, _ -> },
) {
    private var job: Job? = null
    private var generation = 0L
    private var paused = false

    fun speak(text: String) {
        stop()
        if (paused || !enabled() || text.isBlank()) return
        if (gateway == null) { onError("Gemini 음성 출력을 사용하려면 PC 서버 연결을 켜 주세요."); return }
        val current = generation
        job = scope.launch {
            val startedAt = System.nanoTime()
            var synthMs = 0L
            try {
                val audio = gateway.synthesize(text).getOrThrow()
                synthMs = (System.nanoTime() - startedAt) / 1_000_000
                ensureActive()
                if (current == generation && !paused && enabled()) {
                    val playAt = System.nanoTime()
                    player.play(audio)
                    onSpoken(text, synthMs, (System.nanoTime() - playAt) / 1_000_000, null)
                }
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) {
                if (synthMs == 0L) synthMs = (System.nanoTime() - startedAt) / 1_000_000
                onSpoken(text, synthMs, null, error.message ?: error.javaClass.simpleName)
                if (current == generation) onError("Gemini 음성을 재생하지 못했습니다. 화면 안내를 확인해 주세요.")
            }
        }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        player.stop()
    }

    fun setPaused(value: Boolean) {
        paused = value
        if (value) stop()
    }
}
