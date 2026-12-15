package kr.hs.gwangyang.temidelivery.vision

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.robotemi.sdk.Robot
import com.robotemi.sdk.constants.Mode
import com.robotemi.sdk.listeners.OnDetectionDataChangedListener
import com.robotemi.sdk.model.DetectionData
import com.robotemi.sdk.permission.Permission
import kr.hs.gwangyang.temidelivery.AppContainer
import kr.hs.gwangyang.temidelivery.DeliveryViewModel
import kr.hs.gwangyang.temidelivery.R
import kr.hs.gwangyang.temidelivery.databinding.LayoutPersonDetectionBinding
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.domain.DeliverySnapshot
import kr.hs.gwangyang.temidelivery.domain.DeliveryStateMachine
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import kr.hs.gwangyang.temidelivery.isVisiblePersonStop
import kotlin.math.abs

/** Main-thread owner of camera lifetime, SDK ranging and the opt-in automatic approach. */
class PersonDetectionController(
    private val context: Context,
    private val binding: LayoutPersonDetectionBinding,
    private val container: AppContainer,
    private val viewModel: DeliveryViewModel,
    private val requestCameraPermission: () -> Unit,
) : OnDetectionDataChangedListener {
    private val robot = Robot.getInstance()
    private val main = Handler(Looper.getMainLooper())
    private var camera: PersonCamera? = null
    /** The person-finding camera owns temi's detection mode and turns while it runs. */
    val cameraActive: Boolean get() = camera != null
    private var frame: PersonFrame? = null
    private val ranges = ArrayDeque<PersonRangeSample>()
    private var armed = false
    private var originalTracking: Boolean? = null
    private var originalDetection: Boolean? = null
    private var originalTilt: Int? = null
    private var target: PersonDeliveryTarget? = null
    private var guarded: PersonDeliveryTarget? = null
    private var guardedStopId: String? = null
    /** True while a route stop is being refined toward a person (faults fall back instead of e-stopping). */
    private var routeAdjust = false
    private var autoStarted = false
    private var autoStartBlocked = false
    private var checkStopId: String? = null
    private var approachStartedAt = 0L
    private var lastTargetSeenAt = 0L
    private var cameraStartedAt = 0L
    private var lastLogAt = 0L
    private var rangeStatus = ""
    private var cameraGeneration = 0L
    /** Delivery button pressed: wait for a level camera, then turn the visible people into the route. */
    private var routeScanStartedAt = 0L
    private var routeScanLevelAt = 0L
    /** Turn/step bookkeeping while a visible-person stop looks for its person. */
    private var alignStopId: String? = null
    private var alignStepCount = -1
    private var alignTurns = 0
    private var lastAlignMoveAt = 0L
    private var lastTurn: VisiblePersonCheckMove.Turn? = null
    private val watchdog = object : Runnable {
        override fun run() {
            if (camera == null) return
            tick()
            main.postDelayed(this, 250L)
        }
    }

    init {
        binding.btnPersonCamera.setOnClickListener {
            autoStarted = false
            if (camera != null) stopCamera("사람 찾기를 껐습니다.")
            else if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestCameraPermission()
            } else startCamera()
        }
        binding.btnPersonAutoDelivery.setOnClickListener {
            if (armed) { armed = false; render(); return@setOnClickListener }
            if (!canStartMission()) return@setOnClickListener
            armed = true
            binding.tvPersonStatus.text = "자동 배부 대기 중 · 정면 한 명의 위치와 거리를 확인합니다."
            tick()
        }
        binding.btnPersonNewRound.setOnClickListener {
            if (!canStartMission()) return@setOnClickListener
            androidx.appcompat.app.AlertDialog.Builder(context).setTitle("새 배부 회차")
                .setMessage("현재 수령 기록 "+container.personReceipts.count+"건을 초기화하고 새 회차를 시작할까요? 지도나 학급이 바뀌었을 때도 새 회차를 시작하세요.")
                .setNegativeButton("취소", null).setPositiveButton("새 회차 시작") { _, _ ->
                    if (canStartMission() && !armed) {
                        runCatching { container.personReceipts.newRound() }.onFailure {
                            binding.tvPersonStatus.text = "수령 기록을 초기화하지 못했습니다."
                        }.onSuccess { tick() }
                    }
                }.show()
        }
        binding.btnPersonStop.setOnClickListener {
            armed = false
            guarded = null
            viewModel.emergencyStop()
            stopCamera("긴급 정지했습니다. 새 작업을 준비한 뒤 다시 시작해 주세요.", restoreTracking = false)
        }
    }

    fun startCamera() {
        if (camera != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showPermissionDenied(); return
        }
        if (runCatching { robot.getMode() == Mode.PRIVACY }.getOrDefault(false)) {
            binding.tvPersonStatus.text = "테미 프라이버시 모드에서는 사람 찾기를 켤 수 없습니다."
            return
        }
        frame = null
        ranges.clear()
        target = null
        guarded = null
        armed = false
        cameraStartedAt = SystemClock.elapsedRealtime()
        container.headControl.controller.setPaused(kr.hs.gwangyang.temidelivery.HEAD_PAUSE_PERSON_CAMERA, true)
        rangeStatus = runCatching {
            check(robot.isReady) { "테미 연결 대기 · 카메라 탐지만 가능합니다." }
            check(robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED) {
                "테미 Settings 권한이 없어 카메라 탐지만 가능합니다."
            }
            check(robot.getMode() == Mode.DEFAULT) { "테미 기본 모드에서 거리를 확인할 수 있습니다." }
            originalTracking = robot.trackUserOn
            originalDetection = robot.detectionModeOn
            robot.trackUserOn = false
            robot.addOnDetectionDataChangedListener(this)
            if (container.deliveryCoordinator.state.value.phase in setOf(
                    DeliveryPhase.IDLE, DeliveryPhase.COMPLETED, DeliveryPhase.CANCELLED, DeliveryPhase.CONFIGURATION_ERROR)) {
                originalTilt = robot.getPosition().tiltAngle
                robot.tiltAngle(0, .25f)
            }
            robot.setDetectionModeOn(true, 2.0f)
            "테미 거리 감지 준비"
        }.getOrElse { it.message.orEmpty() }
        val generation = ++cameraGeneration
        camera = PersonCamera(context, container.personTracker, onFrame = { next ->
            if (generation != cameraGeneration) return@PersonCamera
            frame = next
            binding.personPreview.showFrame(next)
            tick()
        }, onError = { error ->
            if (generation == cameraGeneration) stopCamera(error, restoreTracking = false)
        }).also { it.start() }
        binding.tvPersonStatus.text = "카메라와 사람 탐지 모델을 준비하고 있습니다…"
        render()
        main.post(watchdog)
    }

    /**
     * Delivery button: the people on camera right now become the route, nearest first.
     * With nobody visible (or no usable camera geometry) the saved route starts as before.
     */
    fun startVisiblePeopleDelivery() {
        if (!canStartMission() || routeScanStartedAt != 0L) return
        armed = false
        if (camera == null) {
            startCamera()
            if (camera == null) {
                viewModel.startDelivery(adjustToPerson = true)
                return
            }
            autoStarted = true
        }
        routeScanStartedAt = SystemClock.elapsedRealtime()
        routeScanLevelAt = 0L
        runCatching { if (abs(robot.getPosition().tiltAngle) > 3) robot.tiltAngle(0, .25f) }
        binding.tvPersonStatus.text = "배부 경로를 만들기 위해 보이는 사람을 확인하는 중입니다…"
        render()
        tick()
    }

    fun showPermissionDenied() {
        binding.tvPersonStatus.setText(R.string.person_camera_permission_denied)
    }

    override fun onDetectionDataChanged(detectionData: DetectionData) {
        val observedAt = SystemClock.elapsedRealtime()
        main.post {
            if (camera == null) return@post
            val position = runCatching { robot.getPosition() }.getOrNull()
            val sample = PersonRangeSample(detectionData.isDetected, detectionData.distance, detectionData.angle, observedAt,
                position?.let { RobotPose(it.x, it.y, it.yaw, it.isInMapArea) }, position?.tiltAngle ?: 999)
            ranges.addLast(sample)
            while (ranges.size > 100 || (ranges.firstOrNull()?.timestampMillis ?: observedAt) < observedAt - PersonApproachPlanner.RANGE_HISTORY_MILLIS) {
                ranges.removeFirst()
            }
        }
    }

    fun onMissionChanged() {
        if (!canStartMission()) armed = false
        val mission = container.deliveryCoordinator.state.value
        val routeWantsCamera = mission.route?.adjustToPerson == true &&
            mission.phase in setOf(DeliveryPhase.NAVIGATING, DeliveryPhase.WAITING_FOR_PICKUP, DeliveryPhase.RETURNING)
        if (!routeWantsCamera) autoStartBlocked = false
        if (routeWantsCamera && camera == null && !autoStartBlocked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
            autoStarted = camera != null
            autoStartBlocked = camera == null
        } else if (!routeWantsCamera && autoStarted && camera != null && guarded == null && routeScanStartedAt == 0L &&
            mission.phase != DeliveryPhase.NAVIGATING && mission.phase != DeliveryPhase.WAITING_FOR_PICKUP
        ) {
            stopCamera("배부가 끝나 자동으로 켠 사람 찾기를 껐습니다.")
            return
        }
        if (camera != null) tick() else render()
    }

    private fun tick() {
        if (camera == null) return
        val now = SystemClock.elapsedRealtime()
        if (runCatching { robot.getMode() == Mode.PRIVACY }.getOrDefault(false)) {
            stopCamera("테미 프라이버시 모드로 전환되어 사람 찾기를 껐습니다.", restoreTracking = false)
            return
        }
        if (frame == null && now - cameraStartedAt > 15_000L) {
            stopCamera("카메라 영상을 받지 못했습니다. 사람 찾기를 다시 켜 주세요.", restoreTracking = false)
            return
        }
        val people = frame?.people.orEmpty()
        val decision = PersonApproachPlanner.plan(people, ranges.toList(), now)
        target = decision.target?.takeUnless { container.personReceipts.blocks(it) }
        val mission = container.deliveryCoordinator.state.value
        val active = guarded
        if (active != null && mission.currentStop?.id == guardedStopId && mission.phase == DeliveryPhase.NAVIGATING) {
            if (approachStartedAt == 0L) approachStartedAt = now
            val seen = PersonApproachPlanner.centralPeople(people).singleOrNull()?.takeIf { it.id == active.trackId }
            if (seen != null && now - seen.lastSeenMillis in 0..PersonApproachPlanner.MAX_FRAME_AGE_MILLIS) {
                lastTargetSeenAt = seen.lastSeenMillis
            }
            val position = runCatching { container.robotGateway.currentPose() }.getOrNull()
            val tilt = runCatching { robot.getPosition().tiltAngle }.getOrDefault(999)
            val fault = when {
                !robot.isReady -> "테미 연결이 끊겨 접근을 중단했습니다."
                now - lastTargetSeenAt > 1_200L -> "배부할 사람을 놓쳐 접근을 중단했습니다."
                position?.isCloseTo(active.origin, active.distanceMeters - PersonApproachPlanner.STANDOFF_METERS + .15, .18) != true ->
                    "테미 위치·방향이 접근 범위를 벗어나 정지했습니다."
                abs(tilt) > 5 -> "카메라 각도가 바뀌어 접근을 중단했습니다."
                now - approachStartedAt > 20_000L -> "사람에게 접근하는 시간이 초과되어 정지했습니다."
                else -> null
            }
            if (fault != null) {
                guarded = null
                if (routeAdjust) {
                    // A route stop refinement stops in place and offers pickup there instead of aborting the mission.
                    routeAdjust = false
                    guardedStopId = null
                    container.personNavigationGate.clear()
                    viewModel.cancelPersonAdjustment(fault)
                    binding.tvPersonStatus.text = fault
                    render()
                    return
                }
                viewModel.emergencyStop()
                stopCamera(fault, restoreTracking = false)
                return
            }
            binding.tvPersonStatus.text = "사람 #${active.trackId} 앞 배부 지점으로 접근 중 · 사람을 계속 확인합니다."
        } else {
            if (active != null && (mission.currentStop?.id == guardedStopId || now - active.observedAtMillis > 3_000L)) {
                guarded = null
                guardedStopId = null
                routeAdjust = false
            }
            if (frame != null) binding.tvPersonStatus.text = (if (armed) "자동 배부 대기 · " else "") + decision.message
            if (decision.target?.let { container.personReceipts.blocks(it) } == true) {
                binding.tvPersonStatus.text = "수령 기록과 일치하는 대상입니다. 다음 사람 또는 새 배부 회차를 확인해 주세요."
            }
            if (container.personReceipts.needsReset) {
                binding.tvPersonStatus.text = "수령 기록을 읽지 못했습니다. 확인 후 새 배부 회차를 시작해 주세요."
            }
        }
        val range = ranges.lastOrNull()?.takeIf { it.detected && now - it.timestampMillis < 1_000L }
        binding.tvPersonTelemetry.text = "${people.size}명 · 처리 ${frame?.processingMillis ?: 0}ms · " +
            (range?.let { "테미 거리 %.2fm / 각도 %.3f".format(it.distanceMeters, it.angle) } ?: rangeStatus) +
            " · 번호는 현재 화면의 임시 추적 번호입니다."
        if (now - lastLogAt > 2_000L && frame != null) {
            lastLogAt = now
            Log.i(PersonCamera.TAG, "people=${people.size} ids=${people.map { it.id }} processingMs=${frame?.processingMillis} inferenceMs=${frame?.inferenceMillis} " +
                "range=${range?.distanceMeters} angle=${range?.angle} eligible=${target != null} armed=$armed " +
                "sampleAges=${ranges.map { now - it.timestampMillis }} reason=${decision.message}")
        }
        if (guarded == null && mission.phase == DeliveryPhase.WAITING_FOR_PICKUP && mission.personCheckPending) {
            val stopId = mission.currentStop?.id
            if (stopId != null && stopId != checkStopId) {
                checkStopId = stopId
                // The planner needs a level camera; the head-hold controller is paused while the camera runs.
                runCatching { robot.tiltAngle(0, .25f) }
            }
            binding.tvPersonStatus.text = "배부 지점 도착 · 앞에 있는 사람을 확인합니다. " + decision.message
            if (stopId != null) target?.let { candidate ->
                guarded = candidate
                guardedStopId = stopId
                routeAdjust = true
                approachStartedAt = 0L
                lastTargetSeenAt = now
                val stillVisible = {
                    camera != null && PersonApproachPlanner.stillMatches(candidate,
                        PersonApproachPlanner.plan(frame?.people.orEmpty(), ranges.toList(), SystemClock.elapsedRealtime()).target,
                        SystemClock.elapsedRealtime())
                }
                container.personNavigationGate.allow(candidate.destination, stillVisible)
                viewModel.adjustToPerson(candidate.destination)
                if (container.deliveryCoordinator.state.value.personAdjustment == null) {
                    container.personNavigationGate.clear()
                    guarded = null
                    guardedStopId = null
                    routeAdjust = false
                } else {
                    viewModel.rememberPersonForStop(stopId, candidate)
                }
            }
            if (guarded == null && stopId?.isVisiblePersonStop() == true) {
                handleVisiblePersonCheck(now, mission, people)
            }
        }
        if (routeScanStartedAt != 0L) handleRouteScan(now)
        if (armed && canStartMission()) target?.let { candidate ->
            armed = false
            guarded = candidate
            guardedStopId = candidate.stopId
            routeAdjust = false
            approachStartedAt = 0L
            lastTargetSeenAt = now
            val stillVisible = {
                camera != null && PersonApproachPlanner.stillMatches(candidate,
                    PersonApproachPlanner.plan(frame?.people.orEmpty(), ranges.toList(), SystemClock.elapsedRealtime()).target,
                    SystemClock.elapsedRealtime())
            }
            container.personNavigationGate.allow(candidate.destination, stillVisible)
            viewModel.startDetectedDelivery(candidate, stillVisible).onFailure {
                container.personNavigationGate.clear()
                guarded = null
                binding.tvPersonStatus.text = it.message ?: "사람 배부를 시작하지 못했습니다."
            }
        }
        render()
    }

    private fun handleRouteScan(now: Long) {
        if (!canStartMission()) {
            routeScanStartedAt = 0L
            return
        }
        if (routeScanLevelAt == 0L) {
            val tilt = runCatching { robot.getPosition().tiltAngle }.getOrDefault(999)
            when {
                abs(tilt) <= 5 -> routeScanLevelAt = now
                now - routeScanStartedAt > ROUTE_SCAN_LEVEL_TIMEOUT_MILLIS -> {
                    finishRouteScan(null, "카메라를 정면으로 맞추지 못했습니다.")
                    return
                }
                else -> {
                    binding.tvPersonStatus.text = "카메라를 정면으로 맞추는 중입니다…"
                    return
                }
            }
        }
        // Use only frames taken after the head is level, with time for tracks to become stable.
        val latest = frame
        if (latest == null || latest.capturedAtMillis < routeScanLevelAt + ROUTE_SCAN_SETTLE_MILLIS ||
            now - routeScanLevelAt < ROUTE_SCAN_MILLIS
        ) {
            if (now - routeScanStartedAt > ROUTE_SCAN_TIMEOUT_MILLIS) {
                finishRouteScan(null, "카메라 영상을 받지 못했습니다.")
            } else {
                binding.tvPersonStatus.text = "배부 경로를 만들기 위해 보이는 사람을 확인하는 중입니다… " +
                    "(${latest?.people.orEmpty().count { it.stable }}명 확인)"
            }
            return
        }
        val pose = runCatching { container.robotGateway.currentPose() }.getOrNull()
        val plan = VisiblePersonRoutePlanner.plan(latest.people, pose, latest.fov, now, container.personReceipts::blocks)
        finishRouteScan(plan, plan.message)
    }

    private fun finishRouteScan(plan: VisiblePersonRoutePlan?, message: String) {
        routeScanStartedAt = 0L
        routeScanLevelAt = 0L
        val waypoints = plan?.waypoints.orEmpty()
        if (waypoints.isEmpty()) {
            binding.tvPersonStatus.text = "$message 저장된 배부 경로로 시작합니다."
            viewModel.startDelivery(adjustToPerson = true)
            return
        }
        Log.i(PersonCamera.TAG, "visible-person route " + waypoints.joinToString { waypoint ->
            "#${waypoint.trackId} bearing=%.1f° distance=%s".format(
                Math.toDegrees(waypoint.bearingRadians),
                waypoint.estimatedDistanceMeters?.let { "%.2fm".format(it) } ?: "near",
            )
        })
        viewModel.startVisiblePeopleDelivery(waypoints)
            .onSuccess { binding.tvPersonStatus.text = message }
            .onFailure { binding.tvPersonStatus.text = it.message ?: "보이는 사람 배부를 시작하지 못했습니다." }
    }

    /**
     * A visible-person stop without a range-confirmed target yet: turn to face the most central
     * person, step closer while they are still far, then let [PersonApproachPlanner] finish.
     */
    private fun handleVisiblePersonCheck(now: Long, mission: DeliverySnapshot, people: List<TrackedPerson>) {
        val stopId = mission.currentStop?.id ?: return
        if (alignStopId != stopId || alignStepCount != mission.personStepCount) {
            // New stop, or just arrived from a step: let the robot settle before judging the image.
            alignStopId = stopId
            alignStepCount = mission.personStepCount
            alignTurns = 0
            lastTurn = null
            lastAlignMoveAt = now
        }
        val latest = frame ?: return
        if (now - lastAlignMoveAt < ALIGN_SETTLE_MILLIS || latest.capturedAtMillis < lastAlignMoveAt + ALIGN_SETTLE_MILLIS) return
        val pose = runCatching { container.robotGateway.currentPose() }.getOrNull()
        val move = VisiblePersonRoutePlanner.nextCheckMove(
            people, pose, latest.fov, now, mission.personStepCount, DeliveryStateMachine.MAX_PERSON_STEPS,
            container.personReceipts::blocks,
        )
        when (move) {
            is VisiblePersonCheckMove.Turn -> {
                val previous = lastTurn
                if (previous != null && previous.trackId == move.trackId && abs(move.offset) > abs(previous.offset) + .05f) {
                    // The person moved further off-centre after a turn: never keep turning the wrong way.
                    Log.w(PersonCamera.TAG, "turn moved person away: before=${previous.offset} after=${move.offset} degrees=${previous.degrees}")
                    viewModel.finishPersonCheck()
                    binding.tvPersonStatus.text = "회전 후 사람이 화면 중앙에서 더 벗어나 정렬을 멈췄습니다. 현재 위치에서 배부합니다."
                    return
                }
                if (alignTurns >= MAX_ALIGN_TURNS) {
                    binding.tvPersonStatus.text = "사람 #${move.trackId} 쪽으로 정렬하지 못했습니다. 잠시 후 현재 위치에서 배부합니다."
                    return
                }
                alignTurns++
                lastTurn = move
                lastAlignMoveAt = now
                runCatching { robot.turnBy(move.degrees, ALIGN_TURN_SPEED) }.onFailure {
                    viewModel.finishPersonCheck()
                    binding.tvPersonStatus.text = "사람 쪽으로 회전하지 못해 현재 위치에서 배부합니다."
                    return
                }
                binding.tvPersonStatus.text = "사람 #${move.trackId} 쪽으로 ${abs(move.degrees)}° 돌아봅니다."
            }
            is VisiblePersonCheckMove.Step -> {
                lastAlignMoveAt = now
                viewModel.stepTowardPerson(move.destination)
                binding.tvPersonStatus.text = "사람 #${move.trackId}이(가) 아직 멀어 조금 더 다가갑니다."
            }
            is VisiblePersonCheckMove.Wait -> binding.tvPersonStatus.text = "배부 지점 도착 · ${move.message}"
        }
    }

    fun stopCamera(message: String = "화면을 벗어나 사람 찾기를 중지했습니다.", restoreTracking: Boolean = true) {
        routeScanStartedAt = 0L
        routeScanLevelAt = 0L
        alignStopId = null
        armed = false
        target = null
        val active = guarded
        guarded = null
        guardedStopId = null
        routeAdjust = false
        autoStarted = false
        checkStopId = null
        container.personNavigationGate.clear()
        if (active != null) viewModel.emergencyStop()
        ++cameraGeneration
        camera?.close()
        camera = null
        frame = null
        ranges.clear()
        main.removeCallbacks(watchdog)
        runCatching { robot.removeOnDetectionDataChangedListener(this) }
        runCatching {
            originalDetection?.let { robot.detectionModeOn = it }
            if (restoreTracking && active == null && container.deliveryCoordinator.state.value.phase in setOf(
                    DeliveryPhase.IDLE, DeliveryPhase.COMPLETED, DeliveryPhase.CANCELLED, DeliveryPhase.CONFIGURATION_ERROR)) {
                if (!container.featureSettingsStore.current().headAngleHoldEnabled) {
                    originalTilt?.let { robot.tiltAngle(it, .25f) }
                }
                originalTracking?.let { robot.trackUserOn = it }
            }
        }
        originalDetection = null
        originalTracking = null
        originalTilt = null
        container.headControl.controller.setPaused(kr.hs.gwangyang.temidelivery.HEAD_PAUSE_PERSON_CAMERA, false)
        binding.personPreview.showFrame(null)
        binding.tvPersonStatus.text = message
        render()
    }

    private fun canStartMission(): Boolean {
        val ui = viewModel.uiState.value
        return ui.featureSettings.deliveryControlsEnabled && ui.robotReady && ui.route != null &&
            !ui.basket.isActing && !ui.basket.isRefreshing && container.deliveryCoordinator.state.value.phase in setOf(
                DeliveryPhase.IDLE, DeliveryPhase.COMPLETED, DeliveryPhase.CANCELLED, DeliveryPhase.CONFIGURATION_ERROR)
    }

    private fun render() {
        binding.btnPersonNewRound.isEnabled = canStartMission() && !armed
        binding.btnPersonCamera.setText(if (camera == null) R.string.person_camera_on else R.string.person_camera_off)
        binding.btnPersonAutoDelivery.setText(if (armed) R.string.person_auto_cancel else R.string.person_auto_start)
        binding.btnPersonAutoDelivery.isEnabled = camera != null && (armed || canStartMission())
        binding.personPreview.isVisible = camera != null
        binding.tvPersonTelemetry.isVisible = camera != null
    }
}

val PersonDeliveryTarget.stopId get() = "detected-person-$observedAtMillis-$trackId"

private const val ROUTE_SCAN_LEVEL_TIMEOUT_MILLIS = 5_000L
/** Tracks need four observations over one second before they count as stable. */
private const val ROUTE_SCAN_SETTLE_MILLIS = 1_200L
private const val ROUTE_SCAN_MILLIS = 2_500L
private const val ROUTE_SCAN_TIMEOUT_MILLIS = 15_000L
private const val ALIGN_SETTLE_MILLIS = 2_000L
private const val MAX_ALIGN_TURNS = 4
private const val ALIGN_TURN_SPEED = .5f
