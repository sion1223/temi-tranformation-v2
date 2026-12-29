package kr.hs.gwangyang.temidelivery

import android.content.Intent
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.roam.AutoRoamController
import org.json.JSONArray
import org.json.JSONObject

/**
 * App-level commands from the laptop (tools/temi-pc-control), run on the main thread by
 * [PcControlReceiver] while [MainActivity] is alive. Every command goes through the same
 * ViewModel/controller call as the matching on-screen button, so the app's own safety checks
 * (basket locking, mission state machine, settings validation) still apply.
 */
class PcAppCommands(
    private val viewModel: DeliveryViewModel,
    private val container: AppContainer,
    private val modeController: ModeScreenController,
    private val startDelivery: () -> Boolean,
    private val startVoice: () -> Unit,
    private val cancelVoice: () -> Unit,
    private val refreshSettingsForm: (FeatureSettings) -> Unit,
) {
    private val autoRoam: AutoRoamController get() = container.autoRoam

    fun handle(cmd: String, intent: Intent): JSONObject {
        when (cmd) {
            "state" -> return state()
            "set" -> return set(intent.text("key"), intent.getStringExtra("value"))

            // Mode screen
            "mode_stop" -> modeController.pressStop()
            "show_mode_screen" -> modeController.showModeScreen()
            "show_admin" -> modeController.openAdminScreen()

            // Patrol
            "roam_on" -> return set("autoRoamEnabled", "true")
            "roam_off" -> return set("autoRoamEnabled", "false")
            "roam_halt" -> autoRoam.halt("노트북에서 순찰을 멈췄어요")
            "roam_resume" -> autoRoam.resume()
            "roam_reload" -> autoRoam.reloadMap()

            // Delivery
            "delivery_start" -> check(startDelivery()) { "지금은 배부를 시작할 수 없습니다. 경로와 로봇 상태를 확인해 주세요." }
            "pickup" -> viewModel.confirmPickup()
            "retry" -> viewModel.retry()
            "skip" -> viewModel.skipCurrentStop()
            "return" -> viewModel.returnNow()
            "cancel" -> viewModel.cancel()
            "estop" -> viewModel.emergencyStop()
            "reset" -> viewModel.reset()
            "reload_route" -> viewModel.reloadRoute()
            "supply_guide" -> viewModel.requestSupplyGuide()

            // Voice / AI
            "voice_start" -> startVoice()
            "voice_cancel" -> cancelVoice()
            "ask" -> viewModel.askSchoolQuestion(intent.text("text", max = 300))
            "say" -> container.speechOutput.speak(intent.text("text", max = 300))
            "speech_stop" -> container.speechOutput.stop()

            // Following
            "follow" -> container.robotGateway.followMe(DeliverySpeed.SLOW)

            // Basket
            "basket_refresh" -> viewModel.refreshBasket()
            "basket_unlock" -> viewModel.requestBasketManualUnlock(intent.text("password", max = 32))
            "basket_lock" -> viewModel.requestBasketManualLock()
            "basket_safe_lock" -> viewModel.requestBasketSafeLock()

            // temi system
            "kiosk_setup" -> viewModel.requestKioskSetup().getOrThrow()
            "refresh_robot" -> viewModel.refreshRobotInfo()
            else -> error("알 수 없는 명령입니다: $cmd")
        }
        return JSONObject().put("ok", true).put("cmd", cmd)
    }

    private fun set(key: String, value: String?): JSONObject {
        requireNotNull(value) { "value 값이 없습니다." }
        val next = container.featureSettingsStore.current().with(key, value.trim())
        viewModel.saveFeatureSettings(next).getOrThrow()
        val saved = container.featureSettingsStore.current()
        refreshSettingsForm(saved)
        return JSONObject().put("ok", true).put("cmd", "set").put("key", key).put("settings", settingsJson(saved))
    }

    private fun state(): JSONObject {
        val ui = viewModel.uiState.value
        val roam = autoRoam.state.value
        val mission = ui.mission
        val json = JSONObject().put("ok", true)
            .put("mode", modeController.currentMode.name)
            .put("adminOpen", modeController.adminOpen)
            .put("robotReady", ui.robotReady)

        val stops = JSONArray()
        (mission.route ?: ui.route)?.stops?.forEachIndexed { index, stop ->
            stops.put(
                JSONObject().put("id", stop.id).put("recipient", stop.recipient).put("supply", stop.supply)
                    .put("quantity", stop.quantity).put("destination", stop.destination.label())
                    .put("current", mission.route != null && index == mission.stopIndex),
            )
        }
        json.put(
            "mission",
            JSONObject().put("phase", mission.phase.name).put("message", mission.message)
                .put("stopIndex", mission.stopIndex).put("routeName", (mission.route ?: ui.route)?.name ?: JSONObject.NULL)
                .put("stops", stops).put("routeError", ui.routeError ?: JSONObject.NULL),
        )
        json.put(
            "roam",
            JSONObject().put("phase", roam.phase.name).put("message", roam.message)
                .put("target", roam.target ?: JSONObject.NULL).put("visited", roam.visited).put("stops", roam.stops)
                .put("secondsUntilStart", roam.secondsUntilStart ?: JSONObject.NULL),
        )
        json.put(
            "voice",
            JSONObject().put("recording", ui.voiceInput.isRecording).put("transcribing", ui.voiceInput.isTranscribing)
                .put("status", ui.voiceInput.status).put("transcript", ui.voiceInput.transcript ?: JSONObject.NULL)
                .put("error", ui.voiceInput.error ?: JSONObject.NULL)
                .put("answer", ui.schoolAnswer.answer?.answer ?: JSONObject.NULL),
        )
        val basket = ui.basket
        json.put(
            "basket",
            JSONObject().put("enabled", basket.enabled).put("connection", basket.connection.name)
                .put("status", basket.featureStatus).put("door", basket.snapshot.door.name)
                .put("lock", basket.snapshot.lock.name).put("load", basket.snapshot.loadState.name)
                .put("weightGrams", basket.snapshot.weightGrams ?: JSONObject.NULL)
                .put("message", basket.actionMessage ?: basket.error ?: JSONObject.NULL),
        )
        json.put(
            "kiosk",
            JSONObject().put("selected", ui.kiosk.selectedKioskApp).put("kioskMode", ui.kiosk.kioskModeOn)
                .put("settingsPermission", ui.kiosk.settingsPermissionGranted),
        )
        json.put("settings", settingsJson(ui.featureSettings))
        return json
    }

    private fun Destination.label(): String = when (this) {
        is Destination.SavedLocation -> name
        is Destination.Coordinate -> "좌표"
    }

    private fun Intent.text(name: String, max: Int = 200): String {
        val value = getStringExtra(name)?.trim().orEmpty()
        require(value.isNotEmpty()) { "$name 값이 없습니다." }
        require(value.length <= max) { "$name 은(는) ${max}자 이하여야 합니다." }
        return value
    }

    companion object {
        fun settingsJson(s: FeatureSettings): JSONObject = JSONObject()
            .put("aiAssistantEnabled", s.aiAssistantEnabled)
            .put("speechOutputEnabled", s.speechOutputEnabled)
            .put("voiceInputEnabled", s.voiceInputEnabled)
            .put("wakeWordEnabled", s.wakeWordEnabled)
            .put("voiceActivationMode", s.voiceActivationMode.name)
            .put("keepScreenOnEnabled", s.keepScreenOnEnabled)
            .put("immersiveModeEnabled", s.immersiveModeEnabled)
            .put("blockBackEnabled", s.blockBackEnabled)
            .put("deliveryControlsEnabled", s.deliveryControlsEnabled)
            .put("autoRoamEnabled", s.autoRoamEnabled)
            .put("followPersonEnabled", s.followPersonEnabled)
            .put("headAngleHoldEnabled", s.headAngleHoldEnabled)
            .put("headAngleDegrees", s.headAngleDegrees)
            .put("personTrackingEnabled", s.personTrackingEnabled ?: JSONObject.NULL)
            .put("basketIntegrationEnabled", s.basketIntegrationEnabled)
            .put("basketBaseUrl", s.basketBaseUrl)
            .put("basketDeviceId", s.basketDeviceId)
            // The token itself never leaves temi through this channel; only whether one is set.
            .put("basketDeviceTokenSet", s.basketDeviceToken.isNotBlank())
            .put("rangeGuardEnabled", s.rangeGuardEnabled)
            .put("frontSonarOnScreen", s.frontSonarOnScreen)
    }
}

/** Returns a copy with one setting changed; the key names match [PcAppCommands.settingsJson]. */
internal fun FeatureSettings.with(key: String, value: String): FeatureSettings {
    fun bool(): Boolean = when (value.lowercase()) {
        "true", "1", "on" -> true
        "false", "0", "off" -> false
        else -> throw IllegalArgumentException("$key 는 true/false 여야 합니다.")
    }
    return when (key) {
        "aiAssistantEnabled" -> copy(aiAssistantEnabled = bool())
        "speechOutputEnabled" -> copy(speechOutputEnabled = bool())
        "voiceInputEnabled" -> copy(voiceInputEnabled = bool())
        "wakeWordEnabled" -> copy(wakeWordEnabled = bool())
        "voiceActivationMode" -> copy(
            voiceActivationMode = VoiceActivationMode.entries.firstOrNull { it.name == value }
                ?: throw IllegalArgumentException("voiceActivationMode 는 TAP_TO_TALK 또는 HOLD_TO_TALK 입니다."),
        )
        "keepScreenOnEnabled" -> copy(keepScreenOnEnabled = bool())
        "immersiveModeEnabled" -> copy(immersiveModeEnabled = bool())
        "blockBackEnabled" -> copy(blockBackEnabled = bool())
        "deliveryControlsEnabled" -> copy(deliveryControlsEnabled = bool())
        "autoRoamEnabled" -> copy(autoRoamEnabled = bool())
        "followPersonEnabled" -> copy(followPersonEnabled = bool())
        "headAngleHoldEnabled" -> copy(headAngleHoldEnabled = bool())
        "headAngleDegrees" -> copy(
            headAngleDegrees = value.toIntOrNull()?.takeIf { it in -25..55 }
                ?: throw IllegalArgumentException("headAngleDegrees 는 -25~55 사이 정수입니다."),
        )
        "personTrackingEnabled" -> copy(personTrackingEnabled = bool())
        "basketIntegrationEnabled" -> copy(basketIntegrationEnabled = bool())
        "basketBaseUrl" -> copy(basketBaseUrl = value)
        "basketDeviceId" -> copy(basketDeviceId = value)
        "basketDeviceToken" -> copy(basketDeviceToken = value)
        "rangeGuardEnabled" -> copy(rangeGuardEnabled = bool())
        "frontSonarOnScreen" -> copy(frontSonarOnScreen = bool())
        else -> throw IllegalArgumentException("알 수 없는 설정입니다: $key")
    }
}
