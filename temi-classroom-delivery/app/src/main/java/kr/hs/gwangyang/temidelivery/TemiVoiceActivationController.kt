package kr.hs.gwangyang.temidelivery

import com.robotemi.sdk.Robot
import com.robotemi.sdk.listeners.OnRobotReadyListener
import com.robotemi.sdk.permission.Permission
import com.robotemi.sdk.voice.WakeupOrigin

/**
 * Uses only temi's wake word; OVERRIDE_STT leaves recognition and routing to this app.
 *
 * temi drops the wake word silently when it was switched off (toggleWakeup), when privacy mode
 * mutes the microphones, or when this app is not the selected kiosk app, so each start checks
 * those, turns the wake word back on when the app is allowed to, and writes what it found to
 * the voice log.
 */
class TemiVoiceActivationController(
    private val robot: Robot,
    private val onActivated: () -> Unit,
    private val onStatus: (String) -> Unit,
    private val log: (type: String, fields: Map<String, Any?>) -> Unit = { _, _ -> },
) : Robot.WakeupWordListener, OnRobotReadyListener {
    private var started = false
    private var registered = false
    private var lastWakeWordEnabled: Boolean? = null

    fun start(wakeWordEnabled: Boolean) {
        val changed = !started || lastWakeWordEnabled != wakeWordEnabled
        started = true
        lastWakeWordEnabled = wakeWordEnabled
        if (wakeWordEnabled && !registered) {
            robot.addWakeupWordListener(this)
            robot.addOnRobotReadyListener(this)
            registered = true
        } else if (!wakeWordEnabled && registered) {
            unregister()
        }
        if (changed) {
            onStatus(if (wakeWordEnabled) {
                "'하이 테미' 호출 또는 화면 버튼을 기다리는 중입니다. 원음은 LLM이 먼저 판단합니다."
            } else {
                "화면 버튼을 누르면 원음 LLM 라우터가 시작됩니다."
            })
            if (wakeWordEnabled && robot.isReady) ensureWakeWordWorks()
        }
    }

    fun stop() {
        if (registered) unregister()
        started = false
        lastWakeWordEnabled = null
    }

    private fun unregister() {
        robot.removeWakeupWordListener(this)
        robot.removeOnRobotReadyListener(this)
        registered = false
    }

    override fun onRobotReady(isReady: Boolean) {
        if (isReady && registered) ensureWakeWordWorks()
    }

    override fun onWakeupWord(wakeupWord: String, direction: Int, origin: WakeupOrigin) {
        log("wake", mapOf("word" to wakeupWord, "direction" to direction, "origin" to origin.name, "used" to registered))
        if (!registered) return
        onStatus("호출어를 감지했습니다. 이제 LLM이 들을 차례입니다.")
        onActivated()
    }

    private fun ensureWakeWordWorks() {
        runCatching {
            val disabled = robot.wakeupWordDisabled
            val privacy = robot.privacyMode
            val kiosk = robot.isSelectedKioskApp()
            val canChange = robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED
            val reEnabled = disabled && canChange
            if (reEnabled) robot.toggleWakeup(false)
            log("wake_check", mapOf(
                "wakeWord" to robot.wakeupWord, "wakeupDisabled" to disabled, "privacyMode" to privacy,
                "selectedKioskApp" to kiosk, "settingsPermission" to canChange, "reEnabled" to reEnabled,
            ))
            when {
                privacy -> onStatus("temi 개인정보 보호 모드가 켜져 있어 호출어를 듣지 못합니다. 화면 버튼을 눌러 주세요.")
                disabled && !canChange -> onStatus("temi 호출어가 꺼져 있습니다. temi 설정에서 켜거나 화면 버튼을 눌러 주세요.")
                reEnabled -> onStatus("꺼져 있던 temi 호출어를 다시 켰습니다. '하이 테미'라고 불러 주세요.")
                !kiosk -> onStatus("이 앱이 temi 키오스크 앱으로 선택되지 않아 호출어가 전달되지 않을 수 있습니다.")
            }
        }.onFailure { log("wake_check", mapOf("error" to (it.message ?: it.javaClass.simpleName))) }
    }
}
