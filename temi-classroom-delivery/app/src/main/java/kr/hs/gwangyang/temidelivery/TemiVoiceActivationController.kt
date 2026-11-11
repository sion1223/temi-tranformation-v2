package kr.hs.gwangyang.temidelivery

import com.robotemi.sdk.Robot
import com.robotemi.sdk.voice.WakeupOrigin

/** Uses only temi's wake word; OVERRIDE_STT leaves recognition and routing to this app. */
class TemiVoiceActivationController(
    private val robot: Robot,
    private val onActivated: () -> Unit,
    private val onStatus: (String) -> Unit,
) : Robot.WakeupWordListener {
    private var started = false
    private var registered = false
    private var lastWakeWordEnabled: Boolean? = null

    fun start(wakeWordEnabled: Boolean) {
        val changed = !started || lastWakeWordEnabled != wakeWordEnabled
        started = true
        lastWakeWordEnabled = wakeWordEnabled
        if (wakeWordEnabled && !registered) {
            robot.addWakeupWordListener(this)
            registered = true
        } else if (!wakeWordEnabled && registered) {
            robot.removeWakeupWordListener(this)
            registered = false
        }
        if (changed) {
            onStatus(if (wakeWordEnabled) {
                "'Hey temi' 호출 또는 화면 버튼을 기다리는 중입니다. 원음은 LLM이 먼저 판단합니다."
            } else {
                "화면 버튼을 누르면 원음 LLM 라우터가 시작됩니다."
            })
        }
    }

    fun stop() {
        if (registered) robot.removeWakeupWordListener(this)
        registered = false
        started = false
        lastWakeWordEnabled = null
    }

    override fun onWakeupWord(wakeupWord: String, direction: Int, origin: WakeupOrigin) {
        if (!registered) return
        onStatus("호출어를 감지했습니다. 이제 LLM이 들을 차례입니다.")
        onActivated()
    }
}
