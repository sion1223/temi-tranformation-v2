package kr.hs.gwangyang.temidelivery

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kr.hs.gwangyang.temidelivery.aiguide.PcmSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class AndroidSpeechPlayer : SpeechPlayer {
    private val lock = Any()
    private var current: AudioTrack? = null

    override suspend fun play(speech: PcmSpeech) = withContext(Dispatchers.IO) {
        val minimum = AudioTrack.getMinBufferSize(speech.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "음성 출력 장치를 준비하지 못했습니다." }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(speech.sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(minimum.coerceAtLeast(8192)).setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            currentCoroutineContext().ensureActive()
            synchronized(lock) { current = track }
            track.play()
            var offset = 0
            while (offset < speech.samples.size) {
                currentCoroutineContext().ensureActive()
                val written = track.write(speech.samples, offset, minOf(4096, speech.samples.size - offset), AudioTrack.WRITE_BLOCKING)
                check(written > 0) { "음성 재생이 중단되었습니다." }
                offset += written
            }
            while (track.playbackHeadPosition.toLong() < speech.samples.size / 2L) {
                delay(20)
            }
        } finally {
            synchronized(lock) {
                if (current === track) current = null
                runCatching { track.stop() }
                track.release()
            }
        }
    }

    override fun stop() = synchronized(lock) {
        current?.let { track -> runCatching { track.pause(); track.flush(); track.stop() } }
        current = null
    }
}
