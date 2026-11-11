package kr.hs.gwangyang.temidelivery

import kr.hs.gwangyang.temidelivery.aiguide.PcmSpeech
import kr.hs.gwangyang.temidelivery.aiguide.SpeechSynthesisGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class SpeechStage { SILENT, MAKING_VOICE, SPEAKING }

data class SpeechActivity(val stage: SpeechStage = SpeechStage.SILENT, val text: String = "")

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
    private val mutableActivity = MutableStateFlow(SpeechActivity())

    /** What the voice is doing right now, for the mode screen. */
    val activity: StateFlow<SpeechActivity> = mutableActivity

    fun speak(text: String) {
        stop()
        if (paused || !enabled() || text.isBlank()) return
        if (gateway == null) { onError("Gemini 음성 출력을 사용하려면 PC 서버 연결을 켜 주세요."); return }
        val current = generation
        mutableActivity.value = SpeechActivity(SpeechStage.MAKING_VOICE, text)
        job = scope.launch {
            val startedAt = System.nanoTime()
            var synthMs = 0L
            try {
                val audio = gateway.synthesize(text).getOrThrow()
                synthMs = (System.nanoTime() - startedAt) / 1_000_000
                ensureActive()
                if (current == generation && !paused && enabled()) {
                    mutableActivity.value = SpeechActivity(SpeechStage.SPEAKING, text)
                    val playAt = System.nanoTime()
                    player.play(audio)
                    onSpoken(text, synthMs, (System.nanoTime() - playAt) / 1_000_000, null)
                }
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) {
                if (synthMs == 0L) synthMs = (System.nanoTime() - startedAt) / 1_000_000
                onSpoken(text, synthMs, null, error.message ?: error.javaClass.simpleName)
                if (current == generation) onError("Gemini 음성을 재생하지 못했습니다. 화면 안내를 확인해 주세요.")
            } finally {
                if (current == generation) mutableActivity.value = SpeechActivity()
            }
        }
    }

    fun stop() {
        generation++
        job?.cancel()
        job = null
        player.stop()
        mutableActivity.value = SpeechActivity()
    }

    fun setPaused(value: Boolean) {
        paused = value
        if (value) stop()
    }
}
