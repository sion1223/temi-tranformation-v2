package kr.hs.gwangyang.temidelivery

/** Reject callbacks queued before a keypad opened, even if the main thread runs them after cooldown. */
internal class KeypadVoiceGate(private val now: () -> Long) {
    var generation = 0L
        private set
    private var resumeAt = 0L
    val blocked get() = now() < resumeAt

    fun open() {
        generation++
        resumeAt = Long.MAX_VALUE
    }

    fun close() {
        resumeAt = now() + COOLDOWN_MS
    }

    fun accepts(token: Long) = token == generation && !blocked

    companion object {
        const val COOLDOWN_MS = 1_000L
    }
}
