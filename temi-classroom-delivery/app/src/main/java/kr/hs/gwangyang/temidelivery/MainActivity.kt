package kr.hs.gwangyang.temidelivery

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import android.os.SystemClock
import com.robotemi.sdk.Robot
import com.robotemi.sdk.listeners.OnBeWithMeStatusChangedListener
import com.robotemi.sdk.listeners.OnDetectionStateChangedListener
import com.robotemi.sdk.permission.Permission
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.roam.RoamPhase
import kr.hs.gwangyang.temidelivery.roam.isMissionBusy
import kr.hs.gwangyang.temidelivery.aiguide.SupplyGuideSource
import kr.hs.gwangyang.temidelivery.basket.BasketConnectionState
import kr.hs.gwangyang.temidelivery.databinding.ActivityMainBinding
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.domain.FailureTarget
import kr.hs.gwangyang.temidelivery.domain.RangeGuardState
import kr.hs.gwangyang.temidelivery.domain.RangeSample
import kr.hs.gwangyang.temidelivery.vision.PersonDetectionController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.system.exitProcess

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var kioskBackCallback: OnBackPressedCallback
    private lateinit var personDetectionController: PersonDetectionController
    private lateinit var modeController: ModeScreenController
    private var pcCommandHandler: ((String, android.content.Intent) -> org.json.JSONObject)? = null
    private val autoRoam get() = (application as TemiDeliveryApplication).container.autoRoam
    private val recorder by lazy { Pcm16WavRecorder() }
    /** Always-on listener for "테미야"; temi's own wake word engine never opens the microphone. */
    private val ambientRecorder by lazy { Pcm16WavRecorder(maximumDurationMillis = AMBIENT_CLIP_MILLIS, ambient = true) }
    private var lastAmbientWanted: Boolean? = null
    private var voiceBusy = false
    /** A person stepping up in front of an idle temi is followed; "테미야" starts a voice turn. */
    private val personFollow by lazy {
        val container = (application as TemiDeliveryApplication).container
        PersonFollowController(
            follow = { container.robotGateway.followMe(DeliverySpeed.SLOW) },
            stop = { container.robotGateway.stopMovement() },
            onFollowing = { autoRoam.onUserActivity() },
            log = container.voiceLog::record,
            now = SystemClock::elapsedRealtime,
        )
    }
    private val followDetectionListener = object : OnDetectionStateChangedListener {
        override fun onDetectionStateChanged(state: Int) {
            runOnUiThread { personFollow.onDetectionState(state) }
        }
    }
    private val followStatusListener = object : OnBeWithMeStatusChangedListener {
        override fun onBeWithMeStatusChanged(status: String) {
            runOnUiThread { personFollow.onBeWithMeStatus(status) }
        }
    }
    private var detectionModeWasOn: Boolean? = null
    private var currentSettings = FeatureSettings()
    private var voiceRoutingAvailable = false
    private var settingsFormInitialized = false
    private var shownBasketUrl: String? = null
    private var basketPasswordDialog: AlertDialog? = null
    private var pickupKeypad = false
    private val keypadVoice = KeypadVoiceGate(SystemClock::elapsedRealtime)
    private var basketPasswordPromptedStopId: String? = null
    private var activityStarted = false
    private var startAfterPermission = false
    private var lastRenderedTranscript: String? = null
    private var lastAutoRoamSetting: Boolean? = null
    private val headController get() = (application as TemiDeliveryApplication).container.headControl.controller

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && startAfterPermission) startMicrophoneRecording()
        if (!granted) {
            viewModel.reportVoiceError(IllegalStateException(getString(R.string.voice_permission_denied)))
        }
        startAfterPermission = false
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (::personDetectionController.isInitialized) {
            if (granted && activityStarted) personDetectionController.startCamera()
            else if (!granted) personDetectionController.showPermissionDenied()
        }
    }

    private val viewModel: DeliveryViewModel by viewModels {
        DeliveryViewModel.Factory((application as TemiDeliveryApplication).container)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        personDetectionController = PersonDetectionController(this, binding.personDetection,
            (application as TemiDeliveryApplication).container, viewModel,
            requestCameraPermission = { cameraPermission.launch(Manifest.permission.CAMERA) })

        kioskBackCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // temi Kiosk owns the home screen. Consume Back while it is active.
            }
        }
        onBackPressedDispatcher.addCallback(this, kioskBackCallback)

        binding.spinnerVoiceMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf(
                getString(R.string.voice_mode_tap),
                getString(R.string.voice_mode_hold),
            ),
        )

        binding.btnRefresh.setOnClickListener { viewModel.refreshRobotInfo() }
        binding.etHeadAngle.setText((application as TemiDeliveryApplication).container
            .featureSettingsStore.current().headAngleDegrees.toString())
        binding.btnHoldHeadAngle.setOnClickListener {
            val degrees = binding.etHeadAngle.text?.toString()?.trim()?.toIntOrNull()
            if (degrees == null || degrees !in MIN_HEAD_ANGLE..MAX_HEAD_ANGLE) {
                binding.etHeadAngle.error = getString(R.string.head_angle_invalid)
            } else {
                showHeadControlResult(headController.applyAngle(degrees))
            }
        }
        binding.btnReleaseHeadAngle.setOnClickListener { headController.releaseAngle() }
        binding.btnUseCurrentHeadAngle.setOnClickListener {
            headController.state.value.currentAngle?.let { binding.etHeadAngle.setText(it.toString()) }
        }
        binding.btnTogglePersonTracking.setOnClickListener {
            headController.state.value.tracking?.let {
                showHeadControlResult(headController.setPersonTracking(!it))
            }
        }
        binding.btnFeatureSettings.setOnClickListener {
            binding.groupFeatureSettings.isVisible = !binding.groupFeatureSettings.isVisible
        }
        binding.btnSaveFeatureSettings.setOnClickListener { saveFeatureSettings() }
        binding.btnKioskSetup.setOnClickListener {
            viewModel.requestKioskSetup()
                .onFailure { error -> showKioskSetupFailure(error) }
                .onSuccess { viewModel.refreshRobotInfo() }
        }
        binding.btnKillApp.setOnClickListener { killAppImmediately() }
        binding.btnAskSchool.setOnClickListener {
            viewModel.askSchoolQuestion(binding.etSchoolQuestion.text?.toString().orEmpty())
        }
        binding.btnRefreshBasket.setOnClickListener { viewModel.refreshBasket() }
        binding.btnBasketUnlock.setOnClickListener { showBasketPasswordDialog() }
        binding.btnBasketSafeLock.setOnClickListener { viewModel.requestBasketSafeLock() }
        binding.btnBasketManualOpen.setOnClickListener {
            showBasketPasswordDialog(viewModel::requestBasketManualUnlock)
        }
        binding.btnBasketManualLock.setOnClickListener { viewModel.requestBasketManualLock() }
        binding.btnVoiceQuestion.setOnClickListener {
            when (currentSettings.voiceActivationMode) {
                VoiceActivationMode.TAP_TO_TALK -> {
                    if (recorder.isRecording) stopMicrophoneRecording()
                    else requestMicrophoneStart(resumeAfterPermission = true)
                }

                VoiceActivationMode.HOLD_TO_TALK -> Unit
            }
        }
        binding.btnVoiceQuestion.setOnTouchListener { view, event ->
            if (currentSettings.voiceActivationMode != VoiceActivationMode.HOLD_TO_TALK) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    requestMicrophoneStart(resumeAfterPermission = false)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (recorder.isRecording) stopMicrophoneRecording()
                    view.performClick()
                    true
                }
                else -> true
            }
        }
        binding.btnStart.setOnClickListener {
            // With camera permission the people visible right now become the route; with nobody
            // visible the saved stops run, each briefly looking for one person ahead.
            if (checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                personDetectionController.startVisiblePeopleDelivery()
            } else {
                viewModel.startDelivery(adjustToPerson = false)
            }
        }
        binding.btnExplainSupply.setOnClickListener { viewModel.requestSupplyGuide() }
        binding.btnConfirmPickup.setOnClickListener { viewModel.confirmPickup() }
        binding.btnRetry.setOnClickListener { viewModel.retry() }
        binding.btnSkip.setOnClickListener { viewModel.skipCurrentStop() }
        binding.btnReturn.setOnClickListener { viewModel.returnNow() }
        binding.btnCancel.setOnClickListener { viewModel.cancel() }
        binding.btnEmergencyStop.setOnClickListener { viewModel.emergencyStop() }
        binding.btnReset.setOnClickListener { viewModel.reset() }

        val container = (application as TemiDeliveryApplication).container
        modeController = ModeScreenController(
            activity = this,
            screen = binding.modeScreen,
            autoRoam = container.autoRoam,
            viewModel = viewModel,
            featureSettingsStore = container.featureSettingsStore,
            canStartDelivery = { binding.btnStart.isEnabled },
            startDelivery = { binding.btnStart.performClick() },
            startVoice = { requestMicrophoneStart(resumeAfterPermission = true) },
            openBasket = { showBasketPasswordDialog(viewModel::requestBasketManualUnlock) },
        )
        binding.btnShowModeScreen.setOnClickListener { modeController.showModeScreen() }

        val pcCommands = PcAppCommands(
            viewModel = viewModel,
            container = container,
            modeController = modeController,
            startDelivery = {
                binding.btnStart.isEnabled.also { enabled -> if (enabled) binding.btnStart.performClick() }
            },
            startVoice = { requestMicrophoneStart(resumeAfterPermission = true) },
            cancelVoice = {
                if (recorder.isRecording) recorder.cancel()
                viewModel.cancelPendingVoiceResponse()
                viewModel.updateVoiceStatus("노트북에서 음성 입력을 취소했습니다.")
            },
            refreshSettingsForm = { populateSettingsForm(it) },
        )
        pcCommandHandler = pcCommands::handle
        container.pcCommandHandler = pcCommandHandler

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::render) }
                launch { headController.state.collect(::renderHeadControl) }
                launch { autoRoam.state.collect(modeController::onRoamState) }
                launch { container.rangeGuard.state.collect(::renderRangeGuard) }
                launch {
                    container.speechOutput.activity.collect {
                        modeController.onSpeechActivity(it)
                        updatePersonFollow()
                        updateAmbientListening()
                    }
                }
                launch {
                    while (true) {
                        modeController.onClockTick()
                        updatePersonFollow()
                        updateAmbientListening()
                        personFollow.tick()
                        delay(MODE_CLOCK_TICK_MILLIS)
                    }
                }
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && ::modeController.isInitialized) modeController.onTouchDown()
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        (application as TemiDeliveryApplication).container.speechOutput.setPaused(false)
        applyFeatureSettings(currentSettings)
        viewModel.refreshRobotInfo()
        headController.setForeground(true)
        autoRoam.setForeground(true)
        startPersonFollowDetection()
    }

    override fun onStop() {
        activityStarted = false
        viewModel.cancelPendingVoiceResponse()
        (application as TemiDeliveryApplication).container.speechOutput.setPaused(true)
        personDetectionController.stopCamera()
        headController.setForeground(false)
        autoRoam.setForeground(false)
        stopPersonFollowDetection()
        if (ambientRecorder.isRecording) ambientRecorder.cancel()
        val wasRecording = recorder.isRecording
        recorder.cancel()
        if (wasRecording) viewModel.updateVoiceStatus("녹음을 취소했습니다.")
        super.onStop()
    }

    override fun onDestroy() {
        val container = (application as TemiDeliveryApplication).container
        if (container.pcCommandHandler === pcCommandHandler) container.pcCommandHandler = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyScreenPolicy(currentSettings)
    }

    @Suppress("DEPRECATION")
    private fun applyScreenPolicy(settings: FeatureSettings) {
        if (settings.keepScreenOnEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        window.decorView.systemUiVisibility = if (settings.immersiveModeEnabled) {
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun applyFeatureSettings(settings: FeatureSettings) {
        if (!settings.speechOutputEnabled) (application as TemiDeliveryApplication).container.speechOutput.stop()
        if (
            recorder.isRecording &&
            (!settings.voiceInputEnabled || settings.voiceActivationMode != currentSettings.voiceActivationMode)
        ) {
            recorder.cancel()
            (application as TemiDeliveryApplication).container.speechOutput.setPaused(false)
            viewModel.updateVoiceStatus("음성 입력 방식이 바뀌어 녹음을 취소했습니다.")
        }
        currentSettings = settings
        applyScreenPolicy(settings)
        kioskBackCallback.isEnabled = settings.blockBackEnabled
        updatePersonFollow()
        updateAmbientListening()
    }

    private fun populateSettingsForm(settings: FeatureSettings) = with(binding) {
        switchAiAssistant.isChecked = settings.aiAssistantEnabled
        switchSpeechOutput.isChecked = settings.speechOutputEnabled
        switchVoiceInput.isChecked = settings.voiceInputEnabled
        switchWakeWord.isChecked = settings.wakeWordEnabled
        switchKeepScreenOn.isChecked = settings.keepScreenOnEnabled
        switchImmersive.isChecked = settings.immersiveModeEnabled
        switchBlockBack.isChecked = settings.blockBackEnabled
        switchDeliveryControls.isChecked = settings.deliveryControlsEnabled
        switchAutoRoam.isChecked = settings.autoRoamEnabled
        switchFollowPerson.isChecked = settings.followPersonEnabled
        switchBasketIntegration.isChecked = settings.basketIntegrationEnabled
        switchRangeGuard.isChecked = settings.rangeGuardEnabled
        switchFrontSonarOnScreen.isChecked = settings.frontSonarOnScreen
        spinnerVoiceMode.setSelection(settings.voiceActivationMode.ordinal)
        etBasketUrl.setText(settings.basketBaseUrl)
        shownBasketUrl = settings.basketBaseUrl
        etBasketDeviceId.setText(settings.basketDeviceId)
        etBasketToken.setText(settings.basketDeviceToken)
        settingsFormInitialized = true
    }

    private fun saveFeatureSettings() {
        val mode = VoiceActivationMode.entries.getOrElse(binding.spinnerVoiceMode.selectedItemPosition) {
            VoiceActivationMode.TAP_TO_TALK
        }
        val settings = (application as TemiDeliveryApplication).container.featureSettingsStore.current().copy(
            aiAssistantEnabled = binding.switchAiAssistant.isChecked,
            speechOutputEnabled = binding.switchSpeechOutput.isChecked,
            voiceInputEnabled = binding.switchVoiceInput.isChecked,
            wakeWordEnabled = binding.switchWakeWord.isChecked,
            voiceActivationMode = mode,
            keepScreenOnEnabled = binding.switchKeepScreenOn.isChecked,
            immersiveModeEnabled = binding.switchImmersive.isChecked,
            blockBackEnabled = binding.switchBlockBack.isChecked,
            deliveryControlsEnabled = binding.switchDeliveryControls.isChecked,
            autoRoamEnabled = binding.switchAutoRoam.isChecked,
            followPersonEnabled = binding.switchFollowPerson.isChecked,
            basketIntegrationEnabled = binding.switchBasketIntegration.isChecked,
            basketBaseUrl = binding.etBasketUrl.text?.toString().orEmpty(),
            basketDeviceId = binding.etBasketDeviceId.text?.toString().orEmpty(),
            basketDeviceToken = binding.etBasketToken.text?.toString().orEmpty(),
            rangeGuardEnabled = binding.switchRangeGuard.isChecked,
            frontSonarOnScreen = binding.switchFrontSonarOnScreen.isChecked,
        )
        viewModel.saveFeatureSettings(settings)
            .onSuccess {
                applyFeatureSettings(settings)
                Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
            }
            .onFailure { error ->
                AlertDialog.Builder(this)
                    .setTitle(R.string.feature_settings)
                    .setMessage(getString(R.string.settings_failed, error.message ?: error.javaClass.simpleName))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
    }

    private fun renderRangeGuard(state: RangeGuardState) {
        val reading = state.reading
        val values = when {
            !state.enabled -> getString(R.string.range_status_off)
            reading == null -> getString(R.string.range_status_waiting)
            else -> getString(
                R.string.range_status_values,
                reading.front.label(),
                reading.left.label(),
                reading.right.label(),
            )
        }
        val paused = state.pausedBy
        binding.tvRangeStatus.text = if (paused == null) {
            values
        } else {
            getString(R.string.range_status_paused, paused.spoken, (state.pausedForMillis / 1_000).toInt())
        }
    }

    private fun RangeSample.label(): String = distanceMm?.let { "${it / 10}cm" } ?: "—"

    private fun showHeadControlResult(result: Result<Unit>) {
        result.onFailure { error ->
            AlertDialog.Builder(this)
                .setTitle(R.string.head_control_title)
                .setMessage(error.message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun renderHeadControl(state: HeadControlState) = with(binding) {
        tvHeadControlStatus.text = getString(
            R.string.head_status_format,
            state.currentAngle?.let { "$it°" } ?: "—",
            if (state.holdEnabled) "${state.targetAngle}°" else getString(R.string.head_hold_off),
            state.status,
        )
        btnHoldHeadAngle.isEnabled = state.canControl
        btnReleaseHeadAngle.isEnabled = state.holdEnabled
        btnUseCurrentHeadAngle.isEnabled = state.currentAngle != null
        btnTogglePersonTracking.isEnabled = state.canControl && state.tracking != null
        btnTogglePersonTracking.setText(when (state.tracking) {
            true -> R.string.person_tracking_turn_off
            false -> R.string.person_tracking_turn_on
            null -> R.string.person_tracking_waiting
        })
    }

    private fun requestMicrophoneStart(resumeAfterPermission: Boolean) {
        if (keypadVoice.blocked) return
        if (!currentSettings.voiceInputEnabled || !voiceRoutingAvailable || recorder.isRecording) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            startAfterPermission = resumeAfterPermission
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startMicrophoneRecording()
    }

    /**
     * Following is only allowed while temi is idle in front of nobody's task: no mission, no voice
     * turn or speech, no admin screen, no person-finding camera, and not heading home to charge.
     */
    private fun updatePersonFollow() {
        if (!::personDetectionController.isInitialized) return
        val container = (application as TemiDeliveryApplication).container
        val roamPhase = autoRoam.state.value.phase
        val allowed = activityStarted && currentSettings.followPersonEnabled &&
            !container.deliveryCoordinator.state.value.phase.isMissionBusy() &&
            !recorder.isRecording && !voiceBusy &&
            container.speechOutput.activity.value.stage == SpeechStage.SILENT &&
            !autoRoam.adminScreenOpen && !personDetectionController.cameraActive &&
            roamPhase != RoamPhase.GOING_HOME && roamPhase != RoamPhase.CHARGING && roamPhase != RoamPhase.HALTED
        personFollow.setAllowed(allowed)
    }

    /**
     * Overhears for "테미야" whenever temi is idle and silent, whatever the button mode: only an
     * utterance that opens with the call word is acted on (see DeliveryViewModel.checkAmbientVoice).
     */
    private fun updateAmbientListening() {
        val container = (application as TemiDeliveryApplication).container
        val speechOutput = container.speechOutput
        val wanted = activityStarted && !keypadVoice.blocked && currentSettings.canListenForWakeWord && voiceRoutingAvailable &&
            !recorder.isRecording && !voiceBusy && speechOutput.activity.value.stage == SpeechStage.SILENT &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (wanted != lastAmbientWanted) {
            lastAmbientWanted = wanted
            container.voiceLog.record("ambient_state", mapOf(
                "listening" to wanted, "started" to activityStarted, "voiceInput" to currentSettings.voiceInputEnabled,
                "wakeWord" to currentSettings.wakeWordEnabled,
                "routing" to voiceRoutingAvailable, "buttonRecording" to recorder.isRecording, "voiceBusy" to voiceBusy,
                "speech" to speechOutput.activity.value.stage.name,
            ))
        }
        if (!wanted) {
            if (ambientRecorder.isRecording) ambientRecorder.cancel()
            return
        }
        if (ambientRecorder.isRecording) return
        val generation = keypadVoice.generation
        ambientRecorder.start { result ->
            if (!keypadVoice.accepts(generation)) return@start
            result.onSuccess(viewModel::checkAmbientVoice)
            // A microphone error waits for the next clock tick instead of retrying in a tight loop.
            if (result.isSuccess || result.exceptionOrNull() is NoSpeechException) {
                updateAmbientListening()
            } else {
                container.voiceLog.record("ambient_error", mapOf(
                    "error" to (result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }),
                ))
            }
        }.onFailure {
            container.voiceLog.record("ambient_error", mapOf(
                "error" to "start: ${it.message ?: it.javaClass.simpleName}",
            ))
        }
    }

    /** temi's detection mode tells the app when someone stands in front (needs the Settings permission). */
    private fun startPersonFollowDetection() {
        val robot = Robot.getInstance()
        robot.addOnDetectionStateChangedListener(followDetectionListener)
        robot.addOnBeWithMeStatusChangedListener(followStatusListener)
        runCatching {
            check(robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED) { "temi Settings 권한이 없습니다." }
            if (detectionModeWasOn == null) detectionModeWasOn = robot.detectionModeOn
            robot.setDetectionModeOn(true, PersonFollowController.DETECTION_DISTANCE_METERS)
        }.onFailure {
            (application as TemiDeliveryApplication).container.voiceLog.record("follow", mapOf(
                "event" to "detection_unavailable", "error" to (it.message ?: it.javaClass.simpleName),
            ))
        }
        updatePersonFollow()
    }

    private fun stopPersonFollowDetection() {
        personFollow.setAllowed(false)
        val robot = Robot.getInstance()
        robot.removeOnDetectionStateChangedListener(followDetectionListener)
        robot.removeOnBeWithMeStatusChangedListener(followStatusListener)
        detectionModeWasOn?.let { wasOn -> runCatching { if (!wasOn) robot.setDetectionModeOn(false, PersonFollowController.DETECTION_DISTANCE_METERS) } }
        detectionModeWasOn = null
    }

    private fun startMicrophoneRecording() {
        if (keypadVoice.blocked) return
        if (ambientRecorder.isRecording) ambientRecorder.cancel()
        viewModel.cancelPendingVoiceResponse()
        val speechOutput = (application as TemiDeliveryApplication).container.speechOutput
        speechOutput.setPaused(true)
        val generation = keypadVoice.generation
        recorder.start { result ->
            if (!keypadVoice.accepts(generation)) return@start
            if (!activityStarted) return@start
            speechOutput.setPaused(false)
            result.onSuccess(viewModel::routeVoice)
                .onFailure(viewModel::reportVoiceError)
        }.onSuccess {
            viewModel.updateVoiceStatus(getString(R.string.voice_recording), recording = true)
        }.onFailure { speechOutput.setPaused(false); viewModel.reportVoiceError(it) }
    }

    private fun stopMicrophoneRecording() {
        if (keypadVoice.blocked) return
        (application as TemiDeliveryApplication).container.speechOutput.setPaused(false)
        recorder.stop()
            .onSuccess(viewModel::routeVoice)
            .onFailure(viewModel::reportVoiceError)
    }

    private fun killAppImmediately() {
        binding.btnKillApp.isEnabled = false

        // Robot stop and Kiosk release are best-effort. Neither is allowed to keep
        // the administrator inside the app when an immediate process kill was requested.
        runCatching { viewModel.prepareForAppKill() }
        runCatching { finishAndRemoveTask() }

        android.os.Process.killProcess(android.os.Process.myPid())
        exitProcess(0)
    }

    private fun showBasketPasswordDialog(
        onSubmit: ((String) -> Unit)? = null,
    ) {
        if (basketPasswordDialog != null) return
        pickupKeypad = onSubmit == null
        keypadVoice.open()
        startAfterPermission = false
        updateAmbientListening()
        recorder.cancel()
        if (activityStarted) (application as TemiDeliveryApplication).container.speechOutput.setPaused(false)
        viewModel.cancelVoiceForKeypad()
        val keypad = BasketKeypad(this)
        basketPasswordDialog = AlertDialog.Builder(this)
            .setTitle(R.string.basket_password_title)
            .setView(keypad.view)
            .setPositiveButton(R.string.basket_password_open) { _, _ ->
                (onSubmit ?: viewModel::requestBasketUnlock)(keypad.text)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                basketPasswordDialog = null
                keypadVoice.close()
                lifecycleScope.launch {
                    delay(KeypadVoiceGate.COOLDOWN_MS)
                    updateAmbientListening()
                }
            }
            .show()
    }

    private fun showKioskSetupFailure(error: Throwable) {
        AlertDialog.Builder(this)
            .setTitle(R.string.kiosk_setup_failed_title)
            .setMessage(
                getString(
                    R.string.kiosk_setup_failed_message,
                    error.message ?: error.javaClass.simpleName,
                ),
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun render(ui: DeliveryUiState) = with(binding) {
        voiceRoutingAvailable = ui.voiceRoutingEnabled
        applyFeatureSettings(ui.featureSettings)
        if (!settingsFormInitialized) populateSettingsForm(ui.featureSettings)
        // BasketAddressWatcher may move the basket address; keep the form in step so saving
        // the settings later does not write the old address back.
        val savedBasketUrl = ui.featureSettings.basketBaseUrl
        if (savedBasketUrl != shownBasketUrl && !etBasketUrl.hasFocus()) {
            etBasketUrl.setText(savedBasketUrl)
            shownBasketUrl = savedBasketUrl
        }

        tvRobotConnection.text = if (ui.robotReady) {
            getString(R.string.robot_connected)
        } else {
            getString(R.string.robot_waiting)
        }
        tvRobotConnection.setTextColor(
            ContextCompat.getColor(
                this@MainActivity,
                if (ui.robotReady) R.color.status_ok else R.color.status_warning,
            ),
        )

        tvMissionPhase.text = ui.mission.phase.toKoreanLabel()
        tvMissionMessage.text = ui.routeError ?: ui.mission.message

        tvKioskStatus.text = when {
            ui.kiosk.error != null -> getString(R.string.kiosk_status_error, ui.kiosk.error)
            !ui.kiosk.sdkReady -> getString(R.string.kiosk_status_waiting)
            !ui.kiosk.selectedKioskApp -> getString(R.string.kiosk_setup_required)
            !ui.kiosk.settingsPermissionGranted -> getString(R.string.kiosk_permission_required)
            !ui.kiosk.kioskModeOn -> getString(R.string.kiosk_disabled)
            else -> getString(R.string.kiosk_enabled)
        }
        btnKioskSetup.isVisible = ui.kiosk.sdkReady &&
            (!ui.kiosk.selectedKioskApp || !ui.kiosk.settingsPermissionGranted)

        val aiAssistantVisible = ui.featureSettings.aiAssistantEnabled
        groupSchoolAssistant.isVisible = aiAssistantVisible || ui.featureSettings.voiceInputEnabled
        tvSchoolAssistantTitle.isVisible = aiAssistantVisible
        tvSchoolAssistantDescription.isVisible = aiAssistantVisible
        groupSchoolQuestion.isVisible = aiAssistantVisible
        tvSchoolAnswer.isVisible = aiAssistantVisible
        etSchoolQuestion.isEnabled = ui.guideFeatureEnabled && !ui.schoolAnswer.isLoading
        btnAskSchool.isEnabled = ui.guideFeatureEnabled && !ui.schoolAnswer.isLoading
        tvSchoolAnswer.text = when {
            !ui.guideFeatureEnabled -> ui.guideFeatureStatus
            ui.schoolAnswer.isLoading -> getString(R.string.school_answer_loading)
            ui.schoolAnswer.error != null ->
                getString(R.string.school_answer_error_format, ui.schoolAnswer.error)
            ui.schoolAnswer.answer != null -> formatSchoolAnswer(ui.schoolAnswer.answer)
            else -> getString(R.string.school_answer_ready)
        }

        groupVoiceInput.isVisible = ui.featureSettings.voiceInputEnabled
        btnVoiceQuestion.isEnabled = ui.voiceRoutingEnabled && !ui.voiceInput.isTranscribing
        btnVoiceQuestion.text = when {
            ui.voiceInput.isRecording -> getString(R.string.voice_question_stop)
            ui.featureSettings.voiceActivationMode == VoiceActivationMode.HOLD_TO_TALK ->
                getString(R.string.voice_question_hold)
            else -> getString(R.string.voice_question_start)
        }
        tvVoiceStatus.text = when {
            ui.voiceInput.error != null -> "음성 입력 오류: ${ui.voiceInput.error}"
            !ui.voiceRoutingEnabled -> ui.voiceRoutingStatus
            ui.voiceInput.warning != null -> "${ui.voiceInput.status}\n주의: ${ui.voiceInput.warning}"
            else -> ui.voiceInput.status
        }
        tvContactCard.isVisible = ui.featureSettings.voiceInputEnabled && ui.voiceInput.contactCard != null
        tvContactCard.text = ui.voiceInput.contactCard.orEmpty()
        ui.voiceInput.transcript
            ?.takeIf { !ui.voiceInput.handledAsCommand && it != lastRenderedTranscript }
            ?.let { transcript ->
            lastRenderedTranscript = transcript
            etSchoolQuestion.setText(transcript)
            etSchoolQuestion.setSelection(transcript.length)
        }

        val basketBusy = ui.basket.isRefreshing || ui.basket.isActing
        btnRefreshBasket.isEnabled = ui.basket.enabled && !basketBusy
        btnBasketSafeLock.isEnabled = ui.basket.enabled && !basketBusy
        btnBasketManualOpen.isEnabled = ui.basket.enabled && !basketBusy
        btnBasketManualLock.isEnabled = ui.basket.enabled && !basketBusy
        tvBasketStatus.text = when {
            !ui.basket.enabled -> ui.basket.featureStatus
            ui.basket.isRefreshing -> getString(R.string.basket_loading)
            ui.basket.isActing -> ui.basket.actionMessage ?: getString(R.string.basket_loading)
            ui.basket.error != null -> getString(R.string.basket_error_format, ui.basket.error)
            ui.basket.actionMessage != null -> ui.basket.actionMessage
            ui.basket.connection == BasketConnectionState.READY -> buildString {
                appendLine(getString(R.string.basket_connected, ui.basket.snapshot.deviceId))
                append(
                    getString(
                        R.string.basket_state_format,
                        ui.basket.snapshot.door.name,
                        ui.basket.snapshot.lock.name,
                        ui.basket.snapshot.sensor.name,
                        ui.basket.snapshot.loadState.name,
                    ),
                )
                ui.basket.snapshot.weightGrams?.let {
                    append(" · ${getString(R.string.basket_weight_format, it)}")
                }
            }
            else -> getString(R.string.basket_connection_format, ui.basket.connection.name)
        }

        val route = ui.mission.route?.takeIf { it.stops.firstOrNull()?.id?.startsWith("detected-person-") == true }
            ?: ui.route
        tvRoute.text = when {
            ui.isLoadingRoute -> "배부 경로를 읽는 중입니다."
            route == null -> "배부 경로를 불러오지 못했습니다."
            else -> buildString {
                appendLine(route.name)
                route.stops.forEachIndexed { index, stop ->
                    append("${index + 1}. ${stop.destination.displayName} · ${stop.recipient} · ")
                    appendLine("${stop.supply} ${stop.quantity}개")
                }
                append("복귀: ${route.returnDestination.displayName} · 속도: ${route.speed}")
            }
        }

        val total = ui.mission.route?.stops?.size ?: route?.stops?.size ?: 0
        val completed = ui.mission.completedStopCount.coerceAtMost(total)
        tvProgress.text = getString(R.string.progress_format, completed, total)

        tvSavedLocations.text = if (ui.savedLocations.isEmpty()) {
            "저장 위치 없음 (또는 로봇 연결 대기 중)"
        } else {
            ui.savedLocations.joinToString(separator = " · ")
        }

        tvCurrentPose.text = ui.currentPose?.let { pose ->
            String.format(
                Locale.US,
                "현재 좌표  x=%.3f, y=%.3f, yaw=%.3f rad, 지도 내부=%s",
                pose.x,
                pose.y,
                pose.yaw,
                pose.isInMapArea?.toString() ?: "unknown",
            )
        } ?: "현재 좌표를 읽으려면 temi 연결 후 새로고침을 누르세요."

        val phase = ui.mission.phase
        val currentStop = ui.mission.currentStop
        btnBasketUnlock.isVisible = ui.basket.enabled && phase == DeliveryPhase.WAITING_FOR_PICKUP
        btnBasketUnlock.isEnabled = !basketBusy &&
            ui.basket.missionStopId == currentStop?.id &&
            ui.basket.unlockedStopId != currentStop?.id
        // The basket no longer opens by itself on arrival: ask for the password once per stop.
        val passwordPromptStopId = currentStop?.id?.takeIf {
            btnBasketUnlock.isVisible && btnBasketUnlock.isEnabled && !ui.mission.personCheckPending
        }
        if (phase != DeliveryPhase.WAITING_FOR_PICKUP) {
            basketPasswordPromptedStopId = null
            if (pickupKeypad) basketPasswordDialog?.dismiss()
        } else if (passwordPromptStopId != null && passwordPromptStopId != basketPasswordPromptedStopId) {
            basketPasswordPromptedStopId = passwordPromptStopId
            showBasketPasswordDialog()
        }
        val hasGuideItem = phase == DeliveryPhase.WAITING_FOR_PICKUP &&
            !currentStop?.guideItemId.isNullOrBlank()
        groupAiGuide.isVisible = hasGuideItem && ui.featureSettings.aiAssistantEnabled
        if (hasGuideItem) {
            tvGuideItemName.text = getString(R.string.ai_guide_item_format, currentStop.supply)
            val guide = ui.guide.takeIf { it.stopId == currentStop.id }
            btnExplainSupply.isEnabled = ui.guideFeatureEnabled && guide?.isLoading != true
            btnExplainSupply.text = if (guide?.explanation == null) {
                getString(R.string.explain_supply)
            } else {
                getString(R.string.explain_supply_again)
            }
            tvAiGuideStatus.text = when {
                !ui.guideFeatureEnabled -> ui.guideFeatureStatus
                guide == null -> getString(R.string.ai_guide_ready)
                guide.isLoading -> getString(R.string.ai_guide_loading)
                guide.error != null -> getString(R.string.ai_guide_error_format, guide.error)
                guide.explanation != null -> buildString {
                    val sourceLabel = when (guide.source) {
                        SupplyGuideSource.GEMINI -> guide.model ?: "Gemini"
                        SupplyGuideSource.NVIDIA_NIM ->
                            guide.model ?: "NVIDIA NIM · DeepSeek V4 Flash"
                        SupplyGuideSource.LUNA -> guide.model ?: "Luna"
                        SupplyGuideSource.TEACHER_FALLBACK -> "선생님 입력 대체 안내"
                        SupplyGuideSource.LOCAL_DEVICE -> "로봇 내장 승인 자료 안내"
                        null -> "안내"
                    }
                    appendLine(sourceLabel)
                    append(guide.explanation)
                    guide.warning?.let { append("\n\n주의: $it") }
                }
                else -> getString(R.string.ai_guide_ready)
            }
        }

        val deliveryEnabled = ui.featureSettings.deliveryControlsEnabled
        groupMissionOverview.isVisible = deliveryEnabled
        groupPrimaryActions.isVisible = deliveryEnabled
        groupSecondaryActions.isVisible = deliveryEnabled
        val canStart = deliveryEnabled && ui.robotReady && route != null &&
            phase.canStartMission() && !basketBusy
        btnStart.isEnabled = canStart
        personDetectionController.onMissionChanged()
        btnConfirmPickup.isVisible = phase == DeliveryPhase.WAITING_FOR_PICKUP
        btnConfirmPickup.isEnabled = !basketBusy && !ui.mission.personCheckPending &&
            (!ui.basket.enabled || ui.basket.unlockedStopId == currentStop?.id)
        btnRetry.isVisible = phase == DeliveryPhase.FAILED &&
            ui.mission.failure?.target != FailureTarget.NONE
        btnRetry.isEnabled = !basketBusy
        btnSkip.isVisible = phase == DeliveryPhase.WAITING_FOR_PICKUP ||
            (phase == DeliveryPhase.FAILED &&
                ui.mission.failure?.target == FailureTarget.CURRENT_STOP)
        btnSkip.isEnabled = !basketBusy
        btnReturn.isVisible = phase.isControllable() && ui.mission.route != null
        btnReturn.isEnabled = !basketBusy
        btnCancel.isVisible = phase.isControllable()
        btnCancel.isEnabled = !basketBusy
        btnEmergencyStop.isEnabled = phase.isControllable() || ui.basket.isActing
        btnReset.isVisible = phase in setOf(
            DeliveryPhase.COMPLETED,
            DeliveryPhase.CONFIGURATION_ERROR,
            DeliveryPhase.CANCELLED,
            DeliveryPhase.EMERGENCY_STOPPED,
        )
        btnReset.isEnabled = !basketBusy

        groupFailure.isVisible = phase == DeliveryPhase.FAILED ||
            phase == DeliveryPhase.CONFIGURATION_ERROR
        tvFailure.text = ui.mission.failure?.let { failure ->
            buildString {
                append(failure.description)
                failure.descriptionId?.let { append(" (코드 $it)") }
            }
        }.orEmpty()

        // The mode toggle on the overlay saves settings directly; keep the admin switch in step.
        if (lastAutoRoamSetting != ui.featureSettings.autoRoamEnabled) {
            lastAutoRoamSetting = ui.featureSettings.autoRoamEnabled
            switchAutoRoam.isChecked = ui.featureSettings.autoRoamEnabled
        }
        modeController.onUiState(ui)
        voiceBusy = ui.voiceInput.isRecording || ui.voiceInput.isTranscribing
        updatePersonFollow()
        updateAmbientListening()
    }

    private fun DeliveryPhase.toKoreanLabel() = when (this) {
        DeliveryPhase.IDLE -> "대기"
        DeliveryPhase.NAVIGATING -> "학생에게 이동 중"
        DeliveryPhase.WAITING_FOR_PICKUP -> "수령 확인 대기"
        DeliveryPhase.RETURNING -> "복귀 중"
        DeliveryPhase.COMPLETED -> "배부 완료"
        DeliveryPhase.FAILED -> "이동 실패"
        DeliveryPhase.CONFIGURATION_ERROR -> "설정 확인 필요"
        DeliveryPhase.CANCELLED -> "작업 취소됨"
        DeliveryPhase.EMERGENCY_STOPPED -> "긴급 정지"
    }

    private fun DeliveryPhase.isActive() = this == DeliveryPhase.NAVIGATING ||
        this == DeliveryPhase.WAITING_FOR_PICKUP || this == DeliveryPhase.RETURNING

    private fun DeliveryPhase.canStartMission() = this == DeliveryPhase.IDLE ||
        this == DeliveryPhase.COMPLETED || this == DeliveryPhase.CANCELLED ||
        this == DeliveryPhase.CONFIGURATION_ERROR

    private fun DeliveryPhase.isControllable() = isActive() || this == DeliveryPhase.FAILED ||
        this == DeliveryPhase.EMERGENCY_STOPPED

    private companion object {
        const val MODE_CLOCK_TICK_MILLIS = 5_000L
        const val AMBIENT_CLIP_MILLIS = 12_000L
    }
}
