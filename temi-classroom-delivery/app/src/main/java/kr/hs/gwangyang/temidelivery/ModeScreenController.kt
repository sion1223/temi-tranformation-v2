package kr.hs.gwangyang.temidelivery

import android.content.res.ColorStateList
import android.os.SystemClock
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kr.hs.gwangyang.temidelivery.databinding.LayoutModeScreenBinding
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.roam.AutoRoamController
import kr.hs.gwangyang.temidelivery.roam.AutoRoamState
import kr.hs.gwangyang.temidelivery.roam.RoamPhase
import kr.hs.gwangyang.temidelivery.roam.RobotMode
import kr.hs.gwangyang.temidelivery.roam.isMissionBusy
import kr.hs.gwangyang.temidelivery.roam.robotModeOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen "what is temi doing now" view drawn over the admin screen.
 *
 * The admin screen still owns pickup confirmation, so the overlay steps aside whenever a mission
 * waits for a person, and comes back two minutes after the last touch once someone opened admin.
 */
class ModeScreenController(
    private val activity: AppCompatActivity,
    private val screen: LayoutModeScreenBinding,
    private val autoRoam: AutoRoamController,
    private val viewModel: DeliveryViewModel,
    private val featureSettingsStore: FeatureSettingsStore,
    private val canStartDelivery: () -> Boolean,
    private val startDelivery: () -> Unit,
    private val startVoice: () -> Unit,
    /** Shows the password dialog; the firmware checks the password. */
    private val openBasket: () -> Unit,
) {
    private var lastBasketNotice: String? = null
    private var adminRequested = false
    private var lastTouchAt = SystemClock.elapsedRealtime()
    private var ui: DeliveryUiState? = null
    private var roam = AutoRoamState()
    private var speech = SpeechActivity()
    private var stage: VoiceStage? = null
    private var mode = RobotMode.IDLE
    private val clock = SimpleDateFormat("HH:mm", Locale.KOREA)

    private val chips by lazy {
        mapOf(
            RobotMode.IDLE to screen.chipIdle,
            RobotMode.ROAMING to screen.chipRoaming,
            RobotMode.DELIVERING to screen.chipDelivering,
            RobotMode.LISTENING to screen.chipListening,
            RobotMode.CHARGING to screen.chipCharging,
            RobotMode.STOPPED to screen.chipStopped,
        )
    }

    init {
        screen.btnModeStop.setOnClickListener { onStopPressed() }
        screen.btnModeDeliver.setOnClickListener {
            if (canStartDelivery()) {
                startDelivery()
            } else {
                Toast.makeText(activity, "지금은 배부를 시작할 수 없어요. 관리자 화면에서 확인해 주세요.", Toast.LENGTH_LONG).show()
            }
        }
        screen.btnModeRoamToggle.setOnClickListener { toggleRoam() }
        screen.btnModeVoice.setOnClickListener { startVoice() }
        screen.btnModeAdmin.setOnClickListener { openAdmin() }
        screen.btnModeBasketOpen.setOnClickListener { openBasket() }
        screen.btnModeBasketLock.setOnClickListener { viewModel.requestBasketManualLock() }
    }

    /** Every finger down anywhere in the activity. */
    fun onTouchDown() {
        lastTouchAt = SystemClock.elapsedRealtime()
        autoRoam.onUserActivity()
    }

    fun onUiState(state: DeliveryUiState) {
        ui = state
        autoRoam.setListening(state.voiceInput.isRecording || state.voiceInput.isTranscribing)
        updateVisibility()
        render()
    }

    fun onRoamState(state: AutoRoamState) {
        roam = state
        render()
    }

    fun onSpeechActivity(activity: SpeechActivity) {
        speech = activity
        render()
    }

    /** The conversation step to show; null when temi is neither hearing nor answering anyone. */
    private fun voiceStage(state: DeliveryUiState): VoiceStage? = when {
        state.voiceInput.isRecording -> VoiceStage.HEARING
        state.voiceInput.isTranscribing -> VoiceStage.THINKING
        // Delivery announcements are spoken too; those must not hide the delivery screen.
        state.mission.phase.isMissionBusy() -> null
        speech.stage == SpeechStage.MAKING_VOICE -> VoiceStage.MAKING_VOICE
        speech.stage == SpeechStage.SPEAKING -> VoiceStage.SPEAKING
        else -> null
    }

    /** Called every few seconds for the clock and the admin timeout. */
    fun onClockTick() {
        if (adminRequested && SystemClock.elapsedRealtime() - lastTouchAt >= ADMIN_TIMEOUT_MILLIS) {
            adminRequested = false
            updateVisibility()
        }
        render()
    }

    /** For laptop control (PcAppCommands): the mode the big screen shows right now. */
    val currentMode: RobotMode get() = mode
    val adminOpen: Boolean get() = adminRequested

    /** Same as pressing the big Stop/Resume button on the mode screen. */
    fun pressStop() = onStopPressed()

    fun openAdminScreen() = openAdmin()

    fun showModeScreen() {
        adminRequested = false
        updateVisibility()
        render()
    }

    private fun openAdmin() {
        adminRequested = true
        updateVisibility()
    }

    private fun updateVisibility() {
        val phase = ui?.mission?.phase
        val needsPerson = phase in ATTENTION_PHASES
        screen.root.isVisible = !adminRequested && !needsPerson
        autoRoam.setAdminOpen(adminRequested)
    }

    private fun onStopPressed() {
        val phase = ui?.mission?.phase ?: DeliveryPhase.IDLE
        if (mode == RobotMode.STOPPED) {
            if (phase == DeliveryPhase.EMERGENCY_STOPPED) viewModel.reset()
            autoRoam.resume()
        } else {
            if (phase.isMissionBusy()) viewModel.emergencyStop()
            autoRoam.halt()
        }
    }

    private fun toggleRoam() {
        val current = featureSettingsStore.current()
        viewModel.saveFeatureSettings(current.copy(autoRoamEnabled = !current.autoRoamEnabled))
            .onFailure { Toast.makeText(activity, it.message ?: "설정을 저장하지 못했어요.", Toast.LENGTH_LONG).show() }
    }

    private fun render() {
        val state = ui ?: return
        stage = voiceStage(state)
        mode = robotModeOf(state.mission.phase, stage != null, roam.phase, roam.battery?.charging == true)
        val accent = color(mode.colorRes)
        val content = content(state)

        with(screen) {
            modeSymbol.backgroundTintList = ColorStateList.valueOf(accent)
            ivModeIcon.setImageResource(mode.iconRes)
            tvModeEyebrow.setTextColor(accent)
            tvModeTitle.setText(stage?.takeIf { mode == RobotMode.LISTENING }?.titleRes ?: mode.titleRes)
            tvModeDescription.text = content.description
            tvModeProgressLabel.text = content.label
            tvModeProgressDetail.text = content.detail
            pbMode.progress = content.progress
            pbMode.progressTintList = ColorStateList.valueOf(accent)

            chips.forEach { (chipMode, chip) -> styleChip(chip, chipMode == mode) }

            tvRowNext.text = roam.nextTarget ?: "—"
            tvRowSpeed.text = speedText(roam.speed) + if (roam.obstacleNearby) " · 장애물 감지" else ""
            tvModeClock.text = clock.format(Date())
            tvModeBattery.text = roam.battery?.let {
                if (it.charging) "배터리 ${it.percent}% · 충전 중" else "배터리 ${it.percent}%"
            } ?: "배터리 —"

            val stopped = mode == RobotMode.STOPPED
            btnModeStop.setText(if (stopped) R.string.mode_action_resume else R.string.mode_action_stop)
            btnModeStop.backgroundTintList = ColorStateList.valueOf(color(if (stopped) R.color.ios_green else R.color.ios_red))
            btnModeStop.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (stopped) R.drawable.ic_mode_roaming else R.drawable.ic_mode_stopped, 0, 0, 0,
            )

            btnModeDeliver.alpha = if (canStartDelivery()) 1f else 0.4f

            btnModeVoice.isVisible = state.featureSettings.voiceInputEnabled
            val wakeWord = state.featureSettings.canListenForWakeWord
            tvVoiceHintTitle.setText(if (wakeWord) R.string.mode_voice_hint_title else R.string.mode_voice_button_title)
            tvVoiceHintBody.setText(if (wakeWord) R.string.mode_voice_hint_body else R.string.mode_voice_button_body)

            val roamOn = state.featureSettings.autoRoamEnabled
            btnModeRoamToggle.setText(if (roamOn) R.string.mode_action_roam_off else R.string.mode_action_roam_on)

            val basket = state.basket
            val basketBusy = basket.isRefreshing || basket.isActing
            btnModeBasketOpen.isVisible = basket.enabled
            btnModeBasketLock.isVisible = basket.enabled
            btnModeBasketOpen.isEnabled = !basketBusy
            btnModeBasketLock.isEnabled = !basketBusy
            btnModeBasketOpen.alpha = if (basketBusy) 0.4f else 1f
            btnModeBasketLock.alpha = if (basketBusy) 0.4f else 1f
        }
        showBasketNotice(state)
    }

    /** The admin screen shows basket results as text; here they pop up once as a toast. */
    private fun showBasketNotice(state: DeliveryUiState) {
        val basket = state.basket
        if (!basket.enabled || basket.isActing) return
        val notice = basket.error ?: basket.actionMessage
        if (notice == lastBasketNotice) return
        lastBasketNotice = notice
        if (notice != null && screen.root.isVisible) {
            Toast.makeText(activity, notice, Toast.LENGTH_LONG).show()
        }
    }

    private fun styleChip(chip: TextView, active: Boolean) {
        val fg = if (active) color(android.R.color.white) else color(R.color.ios_label_secondary)
        chip.backgroundTintList = ColorStateList.valueOf(
            if (active) color(mode.colorRes) else color(R.color.ios_fill_tertiary),
        )
        chip.setTextColor(fg)
        chip.compoundDrawableTintList = ColorStateList.valueOf(fg)
    }

    private fun content(state: DeliveryUiState): ModeContent = when (mode) {
        RobotMode.IDLE -> {
            val seconds = roam.secondsUntilStart
            if (seconds != null) {
                ModeContent(roam.message, "순찰 시작까지", "${seconds}초", percentOf(IDLE_SECONDS - seconds, IDLE_SECONDS))
            } else {
                val hint = if (state.featureSettings.canListenForWakeWord) R.string.mode_idle_call else R.string.mode_idle_touch
                ModeContent(roam.message, activity.getString(hint), "", 0)
            }
        }

        RobotMode.ROAMING -> {
            val place = roam.target ?: "다음 위치"
            val label = if (roam.phase == RoamPhase.DWELLING) "${place}에 도착했어요" else "${place}(으)로 가는 중"
            val lap = if (roam.stops > 0) roam.visited % roam.stops else 0
            ModeContent(roam.message, label, "${roam.visited}곳 들렀어요", percentOf(lap, roam.stops))
        }

        RobotMode.DELIVERING -> {
            val total = state.mission.route?.stops?.size ?: 0
            val done = state.mission.completedStopCount.coerceAtMost(total)
            val who = state.mission.currentStop?.recipient.orEmpty()
            ModeContent(state.mission.message, "배부 $done / $total", who, percentOf(done, total))
        }

        RobotMode.LISTENING -> {
            val heard = state.voiceInput.transcript?.let { "들은 말: “$it”" }.orEmpty()
            when (stage) {
                VoiceStage.THINKING -> ModeContent("들은 말을 글로 바꾸고 무엇을 할지 정하고 있어요", "잠시만 기다려 주세요", "2 / 4", 50)
                VoiceStage.MAKING_VOICE -> ModeContent(speech.text, heard.ifEmpty { "답할 목소리를 만들고 있어요" }, "3 / 4", 75)
                VoiceStage.SPEAKING -> ModeContent(speech.text, heard.ifEmpty { "temi가 말하고 있어요" }, "4 / 4", 100)
                else -> ModeContent("지금 말씀하세요. 말이 끝나면 알아서 멈춰요", "듣는 중", "1 / 4", 25)
            }
        }

        RobotMode.CHARGING -> {
            val percent = roam.battery?.percent ?: 0
            val description = if (roam.phase == RoamPhase.GOING_HOME || roam.phase == RoamPhase.CHARGING) {
                roam.message
            } else {
                "충전기에 연결되어 있어요"
            }
            ModeContent(description, "배터리", "$percent%", percent)
        }

        RobotMode.STOPPED -> {
            val description = if (roam.phase == RoamPhase.HALTED) roam.message else state.mission.message
            ModeContent(description, "‘다시 시작’을 누르면 이어서 움직여요", "", 0)
        }
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(activity, id)

    private data class ModeContent(val description: String, val label: String, val detail: String, val progress: Int)

    private companion object {
        const val ADMIN_TIMEOUT_MILLIS = 120_000L
        const val IDLE_SECONDS = 60
        val ATTENTION_PHASES = setOf(
            DeliveryPhase.WAITING_FOR_PICKUP,
            DeliveryPhase.FAILED,
            DeliveryPhase.CONFIGURATION_ERROR,
        )

        fun percentOf(part: Int, whole: Int) = if (whole <= 0) 0 else (part * 100 / whole).coerceIn(0, 100)
    }
}

private enum class VoiceStage(@StringRes val titleRes: Int) {
    HEARING(R.string.mode_title_listening),
    THINKING(R.string.mode_title_thinking),
    MAKING_VOICE(R.string.mode_title_making_voice),
    SPEAKING(R.string.mode_title_speaking),
}

@get:ColorRes
private val RobotMode.colorRes: Int
    get() = when (this) {
        RobotMode.IDLE -> R.color.ios_gray
        RobotMode.ROAMING -> R.color.ios_green
        RobotMode.DELIVERING -> R.color.ios_blue
        RobotMode.LISTENING -> R.color.ios_purple
        RobotMode.CHARGING -> R.color.ios_orange
        RobotMode.STOPPED -> R.color.ios_red
    }

@get:DrawableRes
private val RobotMode.iconRes: Int
    get() = when (this) {
        RobotMode.IDLE -> R.drawable.ic_mode_idle
        RobotMode.ROAMING -> R.drawable.ic_mode_roaming
        RobotMode.DELIVERING -> R.drawable.ic_mode_delivering
        RobotMode.LISTENING -> R.drawable.ic_mode_listening
        RobotMode.CHARGING -> R.drawable.ic_mode_charging
        RobotMode.STOPPED -> R.drawable.ic_mode_stopped
    }

@get:StringRes
private val RobotMode.titleRes: Int
    get() = when (this) {
        RobotMode.IDLE -> R.string.mode_title_idle
        RobotMode.ROAMING -> R.string.mode_title_roaming
        RobotMode.DELIVERING -> R.string.mode_title_delivering
        RobotMode.LISTENING -> R.string.mode_title_listening
        RobotMode.CHARGING -> R.string.mode_title_charging
        RobotMode.STOPPED -> R.string.mode_title_stopped
    }

private fun speedText(speed: kr.hs.gwangyang.temidelivery.domain.DeliverySpeed): String {
    val name = when (speed) {
        kr.hs.gwangyang.temidelivery.domain.DeliverySpeed.VERY_SLOW -> "아주 느리게"
        kr.hs.gwangyang.temidelivery.domain.DeliverySpeed.SLOW -> "느리게"
        kr.hs.gwangyang.temidelivery.domain.DeliverySpeed.MEDIUM -> "보통"
    }
    return "$name · ${speed.maxMetersPerSecond} m/s"
}
