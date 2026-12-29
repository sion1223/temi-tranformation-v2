package kr.hs.gwangyang.temidelivery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kr.hs.gwangyang.temidelivery.aiguide.AiRobotCommand
import kr.hs.gwangyang.temidelivery.aiguide.RobotCommandAction
import kr.hs.gwangyang.temidelivery.aiguide.SchoolAnswer
import kr.hs.gwangyang.temidelivery.aiguide.SchoolContactDirectory
import kr.hs.gwangyang.temidelivery.aiguide.SupplyGuideClientBundle
import kr.hs.gwangyang.temidelivery.aiguide.SupplyGuideSource
import kr.hs.gwangyang.temidelivery.aiguide.VoiceRoute
import kr.hs.gwangyang.temidelivery.aiguide.VoiceRouteDestination
import kr.hs.gwangyang.temidelivery.basket.BasketConnectionState
import kr.hs.gwangyang.temidelivery.basket.BasketMissionController
import kr.hs.gwangyang.temidelivery.basket.BasketMissionStop
import kr.hs.gwangyang.temidelivery.basket.BasketSnapshot
import kr.hs.gwangyang.temidelivery.domain.DeliveryCoordinator
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.domain.DeliveryRoute
import kr.hs.gwangyang.temidelivery.domain.DeliveryRouteRepository
import kr.hs.gwangyang.temidelivery.domain.DeliverySnapshot
import kr.hs.gwangyang.temidelivery.domain.DeliveryStop
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.vision.PersonDeliveryTarget
import kr.hs.gwangyang.temidelivery.vision.VisiblePersonWaypoint
import kr.hs.gwangyang.temidelivery.vision.stopId
import kr.hs.gwangyang.temidelivery.domain.FailureTarget
import kr.hs.gwangyang.temidelivery.domain.HandleVoiceCommandUseCase
import kr.hs.gwangyang.temidelivery.domain.RobotGateway
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import kr.hs.gwangyang.temidelivery.domain.VoiceCommandInterpretation
import kr.hs.gwangyang.temidelivery.domain.VoiceCommandResult
import kr.hs.gwangyang.temidelivery.domain.VoiceRobotCommand
import kr.hs.gwangyang.temidelivery.data.KioskGateway
import kr.hs.gwangyang.temidelivery.data.KioskState
import kr.hs.gwangyang.temidelivery.roam.isMissionBusy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

class DeliveryViewModel(
    private val personReceiptLedger: kr.hs.gwangyang.temidelivery.vision.PersonReceiptLedger,
    private val coordinator: DeliveryCoordinator,
    private val routeRepository: DeliveryRouteRepository,
    private val robotGateway: RobotGateway,
    private val supplyGuideClient: SupplyGuideClientBundle,
    private val kioskGateway: KioskGateway,
    private val basketClient: RuntimeBasketClient,
    private val featureSettingsStore: FeatureSettingsStore,
    private val handleVoiceCommand: HandleVoiceCommandUseCase,
    private val deviceVolumeController: DeviceVolumeController,
    private val voiceLog: VoiceLog? = null,
) : ViewModel() {
    private val routeLoad = MutableStateFlow(RouteLoadState(isLoading = true))
    private val currentPose = MutableStateFlow<RobotPose?>(null)
    private val kioskState = MutableStateFlow(KioskState())
    private val guideLoad = MutableStateFlow(SupplyGuideUiState())
    private val schoolAnswerLoad = MutableStateFlow(SchoolAnswerUiState())
    private val basketRefresh = MutableStateFlow(BasketRefreshState())
    private val basketAction = MutableStateFlow(BasketActionState())
    private val basketMission = MutableStateFlow(BasketMissionUiState())
    private val voiceInput = MutableStateFlow(VoiceInputUiState())
    private var guideRequestJob: Job? = null
    private var schoolAnswerRequestJob: Job? = null
    private var basketRefreshJob: Job? = null
    private var basketActionJob: Job? = null
    private var voiceRoutingJob: Job? = null
    private val ambientVoiceJobs = mutableListOf<Job>()
    private var guideRequestGeneration = 0L
    private var schoolAnswerRequestGeneration = 0L
    private var voiceRoutingGeneration = 0L
    private var activeBasketMissionController: BasketMissionController? = null
    private var basketSafetyStopRequested = false
    private var pendingPersonTarget: PersonDeliveryTarget? = null
    /** Range-confirmed person per visible-person stop, recorded once pickup is confirmed. */
    private val personRouteTargets = mutableMapOf<String, PersonDeliveryTarget>()
    private val personReceipts = mutableSetOf<String>()
    val receivedPersonStopIds: Set<String> get() = personReceipts.toSet()

    private val coreUiState = combine(
        routeLoad,
        coordinator.state,
        robotGateway.isReady,
        robotGateway.savedLocations,
        currentPose,
    ) { route, mission, robotReady, locations, pose ->
        DeliveryUiState(
            isLoadingRoute = route.isLoading,
            route = route.route,
            routeError = route.error,
            mission = mission,
            robotReady = robotReady,
            savedLocations = locations,
            currentPose = pose,
            guideFeatureEnabled = supplyGuideClient.enabled,
            guideFeatureStatus = supplyGuideClient.statusMessage,
            voiceRoutingEnabled = supplyGuideClient.voiceRoutingEnabled,
            voiceRoutingStatus = supplyGuideClient.voiceRoutingStatusMessage,
        )
    }

    private val baseUiState = combine(
        coreUiState,
        kioskState,
        featureSettingsStore.settings,
    ) { core, kiosk, settings ->
        val aiEnabled = settings.aiAssistantEnabled && supplyGuideClient.enabled
        core.copy(
            kiosk = kiosk,
            featureSettings = settings,
            guideFeatureEnabled = aiEnabled,
            guideFeatureStatus = when {
                !settings.aiAssistantEnabled -> "AI 담당자·물품 안내가 기능 설정에서 꺼져 있습니다."
                else -> supplyGuideClient.statusMessage
            },
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val basketUiState = basketClient.bundle.flatMapLatest { activeClient ->
        combine(
            activeClient.gateway.connectionState,
            activeClient.gateway.status,
            basketRefresh,
            basketAction,
            basketMission,
        ) { connection, snapshot, refresh, action, mission ->
            BasketUiState(
                enabled = activeClient.enabled,
                featureStatus = activeClient.statusMessage,
                connection = connection,
                snapshot = snapshot,
                isRefreshing = refresh.isLoading,
                isActing = action.isLoading,
                actionMessage = action.message,
                error = action.error ?: refresh.error,
                missionStopId = mission.activeStopId,
                unlockedStopId = mission.unlockedStopId,
            )
        }
    }

    val uiState: StateFlow<DeliveryUiState> = combine(
        baseUiState,
        guideLoad,
        schoolAnswerLoad,
        basketUiState,
        voiceInput,
    ) { base, guide, schoolAnswer, basket, voice ->
        base.copy(
            guide = guide,
            schoolAnswer = schoolAnswer,
            basket = basket,
            voiceInput = voice,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DeliveryUiState(
            guideFeatureEnabled = supplyGuideClient.enabled &&
                featureSettingsStore.current().aiAssistantEnabled,
            guideFeatureStatus = supplyGuideClient.statusMessage,
            voiceRoutingEnabled = supplyGuideClient.voiceRoutingEnabled,
            voiceRoutingStatus = supplyGuideClient.voiceRoutingStatusMessage,
            featureSettings = featureSettingsStore.current(),
        ),
    )

    init {
        reloadRoute()
        refreshRobotInfo()
        viewModelScope.launch {
            robotGateway.isReady.collect {
                kioskState.value = withContext(Dispatchers.IO) { kioskGateway.readState() }
            }
        }
        viewModelScope.launch {
            var observedWaitingStopId: String? = null
            var observedPersonCheckStopId: String? = null
            coordinator.state.collect { snapshot ->
                // The camera gets a short window to find a person ahead; without one we deliver here.
                val personCheckStopId = snapshot.currentStop?.id
                    ?.takeIf { snapshot.phase == DeliveryPhase.WAITING_FOR_PICKUP && snapshot.personCheckPending }
                if (personCheckStopId == null) {
                    observedPersonCheckStopId = null
                } else if (personCheckStopId != observedPersonCheckStopId) {
                    observedPersonCheckStopId = personCheckStopId
                    viewModelScope.launch {
                        // Person-route stops may need to turn toward the person first.
                        delay(if (personCheckStopId.isVisiblePersonStop()) VISIBLE_PERSON_CHECK_TIMEOUT_MILLIS else PERSON_CHECK_TIMEOUT_MILLIS)
                        val current = coordinator.state.value
                        if (current.personCheckPending && current.currentStop?.id == personCheckStopId) {
                            coordinator.finishPersonCheck()
                        }
                    }
                }
                // Ask for the basket password only once the robot has settled at its final spot;
                // the screen opens the password prompt and the basket stays locked until then.
                val waitingStopId = snapshot.currentStop?.id
                    ?.takeIf { snapshot.phase == DeliveryPhase.WAITING_FOR_PICKUP && !snapshot.personCheckPending }
                if (waitingStopId == null) {
                    observedWaitingStopId = null
                } else if (waitingStopId != observedWaitingStopId) {
                    observedWaitingStopId = waitingStopId
                    if (
                        basketClient.current().enabled &&
                        activeBasketMissionController != null &&
                        !basketAction.value.isLoading
                    ) {
                        basketAction.value = BasketActionState(
                            message = "비밀번호를 입력하면 바구니가 열립니다.",
                        )
                    }
                }

                if (
                    snapshot.phase in setOf(DeliveryPhase.CANCELLED, DeliveryPhase.EMERGENCY_STOPPED) &&
                    activeBasketMissionController != null
                ) {
                    secureActiveBasket("temi 배부 작업 중단")
                }
            }
        }
    }

    fun reloadRoute() {
        viewModelScope.launch {
            routeLoad.value = RouteLoadState(isLoading = true)
            routeRepository.loadConfiguredRoute()
                .onSuccess { routeLoad.value = RouteLoadState(route = it) }
                .onFailure {
                    routeLoad.value = RouteLoadState(
                        error = it.message ?: "배부 경로 파일을 읽지 못했습니다.",
                    )
                }
        }
    }

    fun refreshRobotInfo() {
        viewModelScope.launch(Dispatchers.IO) {
            robotGateway.refreshRobotState()
            currentPose.value = robotGateway.currentPose()
            kioskState.value = kioskGateway.readState()
        }
        refreshBasket()
    }

    fun requestKioskSetup(): Result<Unit> {
        val result = kioskGateway.requestSetup()
        refreshRobotInfo()
        return result
    }

    /** [adjustToPerson]: at each saved stop, look briefly for one person ahead and move up to them. */
    fun startDelivery(adjustToPerson: Boolean = false) {
        val route = routeLoad.value.route ?: return
        startDeliveryRoute(route.copy(adjustToPerson = adjustToPerson))
    }

    fun adjustToPerson(destination: kr.hs.gwangyang.temidelivery.domain.Destination.Coordinate) =
        coordinator.adjustToPerson(destination)

    fun cancelPersonAdjustment(reason: String) = coordinator.cancelPersonAdjustment(reason)

    fun stepTowardPerson(destination: kr.hs.gwangyang.temidelivery.domain.Destination.Coordinate) =
        coordinator.stepTowardPerson(destination)

    fun finishPersonCheck() = coordinator.finishPersonCheck()

    /** The person a visible-person stop actually delivered to, for the duplicate-receipt ledger. */
    fun rememberPersonForStop(stopId: String, target: PersonDeliveryTarget) {
        if (stopId.isVisiblePersonStop()) personRouteTargets[stopId] = target
    }

    /** Delivery button with people on camera: each visible person becomes one stop, nearest first. */
    fun startVisiblePeopleDelivery(waypoints: List<VisiblePersonWaypoint>): Result<Unit> = runCatching {
        check(featureSettingsStore.current().deliveryControlsEnabled) { "배부 기능이 꺼져 있습니다." }
        check(waypoints.isNotEmpty()) { "배부할 사람이 없습니다." }
        val configured = checkNotNull(routeLoad.value.route) { "배부할 물품과 복귀 지점을 먼저 확인해 주세요." }
        val item = checkNotNull(configured.stops.firstOrNull()) { "배부할 물품이 설정되지 않았습니다." }
        val route = configured.copy(
            name = "보이는 사람 순서 배부",
            stops = waypoints.map { waypoint ->
                item.copy(
                    id = "$VISIBLE_PERSON_STOP_PREFIX${waypoint.receiptCandidate.observedAtMillis}-${waypoint.trackId}",
                    destination = waypoint.destination,
                    recipient = "사람 #${waypoint.trackId}",
                )
            },
            speed = DeliverySpeed.VERY_SLOW,
            adjustToPerson = true,
        )
        pendingPersonTarget = null
        personRouteTargets.clear()
        startDeliveryRoute(route)
    }

    fun startDetectedDelivery(target: PersonDeliveryTarget, stillVisible: () -> Boolean): Result<Unit> = runCatching {
        check(featureSettingsStore.current().deliveryControlsEnabled) { "배부 기능이 꺼져 있습니다." }
        check(stillVisible()) { "사람의 위치가 바뀌었습니다. 다시 감지해 주세요." }
        val configured = checkNotNull(routeLoad.value.route) { "배부할 물품과 복귀 지점을 먼저 확인해 주세요." }
        val item = checkNotNull(configured.stops.firstOrNull()) { "배부할 물품이 설정되지 않았습니다." }
        val route = configured.copy(
            name = "사람 찾아 수업용품 배부",
            stops = listOf(item.copy(id = target.stopId, destination = target.destination, recipient = "사람 #${target.trackId}")),
            speed = DeliverySpeed.VERY_SLOW,
        )
        check(!personReceiptLedger.blocks(target)) { "수령 기록이 있는 대상입니다. 새 배부 회차인지 확인해 주세요." }
        pendingPersonTarget = target
        startDeliveryRoute(route, stillVisible)
    }

    private fun startDeliveryRoute(route: DeliveryRoute, startGuard: () -> Boolean = { true }) {
        if (!featureSettingsStore.current().deliveryControlsEnabled) return
        if (basketAction.value.isLoading || coordinator.state.value.phase !in setOf(
                DeliveryPhase.IDLE, DeliveryPhase.COMPLETED, DeliveryPhase.CANCELLED, DeliveryPhase.CONFIGURATION_ERROR)) return
        clearGuide()
        val activeClient = basketClient.current()
        if (!activeClient.enabled) {
            if (!startGuard()) return
            activeBasketMissionController = null
            basketMission.value = BasketMissionUiState()
            coordinator.start(route)
            return
        }
        val firstStop = route.stops.firstOrNull() ?: return
        val controller = BasketMissionController(activeClient.gateway)
        basketSafetyStopRequested = false
        launchBasketAction("바구니 상태 확인 후 첫 배부 지점을 준비하는 중입니다…") {
            controller.prepare(firstStop.toBasketMissionStop()).getOrThrow()
            if (basketSafetyStopRequested) {
                controller.safeState("바구니 준비 중 요청된 긴급 정지").getOrThrow()
                activeBasketMissionController = null
                basketSafetyStopRequested = false
                syncBasketMissionState(null)
                return@launchBasketAction "긴급 정지 요청에 따라 배부를 시작하지 않고 바구니를 잠갔습니다."
            }
            if (!startGuard()) {
                controller.safeState("배부 대상의 위치 확인 만료").getOrThrow()
                activeBasketMissionController = null
                syncBasketMissionState(null)
                return@launchBasketAction "사람의 위치가 바뀌어 출발하지 않았습니다. 다시 감지해 주세요."
            }
            activeBasketMissionController = controller
            syncBasketMissionState(controller)

            coordinator.start(route)
            if (coordinator.state.value.phase == DeliveryPhase.CONFIGURATION_ERROR) {
                controller.safeState("temi 배부 시작 설정 오류").getOrThrow()
                activeBasketMissionController = null
                basketSafetyStopRequested = false
                syncBasketMissionState(null)
                "바구니를 다시 안전 잠금 상태로 전환했습니다."
            } else {
                "첫 배부 지점 바구니 준비를 확인했습니다."
            }
        }
    }

    fun requestSupplyGuide() {
        val snapshot = coordinator.state.value
        val stop = snapshot.currentStop
        if (snapshot.phase != DeliveryPhase.WAITING_FOR_PICKUP || snapshot.personCheckPending || stop == null) return
        val itemId = stop.guideItemId
        if (itemId.isNullOrBlank()) {
            guideLoad.value = SupplyGuideUiState(
                stopId = stop.id,
                error = "이 배부 물품에는 guideItemId가 설정되지 않았습니다.",
            )
            return
        }
        if (!isAiAssistantAvailable()) {
            guideLoad.value = SupplyGuideUiState(
                stopId = stop.id,
                error = supplyGuideClient.statusMessage,
            )
            return
        }

        guideRequestJob?.cancel()
        val generation = ++guideRequestGeneration
        guideLoad.value = SupplyGuideUiState(stopId = stop.id, isLoading = true)
        guideRequestJob = viewModelScope.launch {
            supplyGuideClient.gateway.explain(itemId).fold(
                onSuccess = { guide ->
                    if (generation != guideRequestGeneration || !isStillWaitingAt(stop.id)) return@fold
                    val ttsError = speakIfEnabled(guide.explanation)
                    guideLoad.value = SupplyGuideUiState(
                        stopId = stop.id,
                        explanation = guide.explanation,
                        source = guide.source,
                        model = guide.model,
                        warning = listOfNotNull(
                            guide.warning,
                            ttsError?.let { "화면에는 표시했지만 temi 음성 출력에 실패했습니다." },
                        ).joinToString(" ").ifBlank { null },
                    )
                },
                onFailure = { error ->
                    if (generation != guideRequestGeneration || !isStillWaitingAt(stop.id)) return@fold
                    guideLoad.value = SupplyGuideUiState(
                        stopId = stop.id,
                        error = error.message ?: "AI 사용법 설명을 가져오지 못했습니다.",
                    )
                },
            )
        }
    }

    fun askSchoolQuestion(question: String) {
        schoolAnswerRequestJob?.cancel()
        schoolAnswerRequestJob = null
        val generation = ++schoolAnswerRequestGeneration
        val normalizedQuestion = question.trim()
        if (normalizedQuestion.isEmpty()) {
            schoolAnswerLoad.value = SchoolAnswerUiState(error = "찾고 싶은 선생님의 업무나 과목을 입력해 주세요.")
            return
        }
        if (normalizedQuestion.length > 300) {
            schoolAnswerLoad.value = SchoolAnswerUiState(error = "질문은 300자 이하여야 합니다.")
            return
        }
        if (!isAiAssistantAvailable()) {
            schoolAnswerLoad.value = SchoolAnswerUiState(error = supplyGuideClient.statusMessage)
            return
        }

        schoolAnswerLoad.value = SchoolAnswerUiState(isLoading = true)
        schoolAnswerRequestJob = viewModelScope.launch {
            val startedAt = System.nanoTime()
            val result = supplyGuideClient.schoolAnswerGateway.answer(normalizedQuestion)
            voiceLog?.record("school_answer", mapOf(
                "question" to normalizedQuestion,
                "answer" to result.getOrNull()?.answer,
                "warning" to result.getOrNull()?.warning,
                "error" to result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName },
                "ms" to (System.nanoTime() - startedAt) / 1_000_000,
            ))
            result.fold(
                onSuccess = { received ->
                    if (generation != schoolAnswerRequestGeneration) return@fold
                    // A PC-server or model answer carries no phone lines; add them from the bundled guide.
                    val answer = if (received.contacts.isEmpty()) {
                        received.copy(contacts = supplyGuideClient.contactDirectory.find(normalizedQuestion))
                    } else received
                    schoolAnswerLoad.value = SchoolAnswerUiState(answer = answer)
                    val ttsError = speakIfEnabled(answer.answer)
                    schoolAnswerLoad.value = SchoolAnswerUiState(
                        answer = answer.copy(
                            warning = listOfNotNull(
                                answer.warning,
                                ttsError?.let { "화면에는 표시했지만 temi 음성 출력에 실패했습니다." },
                            ).joinToString(" ").ifBlank { null },
                        ),
                    )
                },
                onFailure = { error ->
                    if (generation != schoolAnswerRequestGeneration) return@fold
                    schoolAnswerLoad.value = SchoolAnswerUiState(
                        error = error.message ?: "학교 담당자 안내를 가져오지 못했습니다.",
                    )
                },
            )
        }
    }

    fun refreshBasket() {
        val activeClient = basketClient.current()
        if (!activeClient.enabled || basketAction.value.isLoading) {
            basketRefresh.value = BasketRefreshState()
            return
        }
        basketRefreshJob?.cancel()
        basketRefresh.value = BasketRefreshState(isLoading = true)
        basketRefreshJob = viewModelScope.launch {
            activeClient.gateway.refresh().fold(
                onSuccess = { basketRefresh.value = BasketRefreshState() },
                onFailure = { error ->
                    basketRefresh.value = BasketRefreshState(
                        error = error.message ?: "바구니 상태를 가져오지 못했습니다.",
                    )
                },
            )
        }
    }

    fun cancelVoiceForKeypad() {
        cancelPendingVoiceResponse()
        val input = voiceInput.value
        if (input.isRecording || input.isTranscribing) voiceInput.value = VoiceInputUiState()
    }

    fun cancelPendingVoiceResponse() {
        voiceRoutingGeneration++
        voiceRoutingJob?.cancel()
        voiceRoutingJob = null
        ambientVoiceJobs.forEach { it.cancel() }
        ambientVoiceJobs.clear()
    }

    /**
     * Speech overheard without a button press. Only an utterance that opens with the call word is
     * acted on (and saved); anything else is dropped, keeping just its text for tuning the matcher.
     */
    fun checkAmbientVoice(wavBytes: ByteArray) {
        if (!featureSettingsStore.current().canListenForWakeWord) return
        // Listening continues while a clip is checked, so a second check may overlap; more than
        // that means a noisy room, where dropping clips beats queueing stale ones.
        ambientVoiceJobs.removeAll { !it.isActive }
        if (ambientVoiceJobs.size >= MAX_AMBIENT_CHECKS) return
        val generation = voiceRoutingGeneration
        val audioMs = ((wavBytes.size - 44).coerceAtLeast(0) / 32).toLong()
        val startedAt = System.nanoTime()
        ambientVoiceJobs += viewModelScope.launch {
            val checkJob = coroutineContext.job
            val result = supplyGuideClient.voiceRoutingGateway.routeWavIfCalled(wavBytes)
            val totalMs = (System.nanoTime() - startedAt) / 1_000_000
            if (!checkJob.isActive || generation != voiceRoutingGeneration) return@launch
            val error = result.exceptionOrNull()
            when {
                error is kr.hs.gwangyang.temidelivery.aiguide.NotCalledException ->
                    // Bystanders' conversations are not kept: the opening few characters are enough
                    // to see how a missed "테미야" was spelled.
                    voiceLog?.record("ambient_ignored", mapOf("audioMs" to audioMs,
                        "opening" to error.transcript.take(IGNORED_OPENING_CHARS), "totalMs" to totalMs))
                error != null -> {
                    voiceLog?.record("ambient_error", mapOf("audioMs" to audioMs,
                        "error" to (error.message ?: error.javaClass.simpleName), "totalMs" to totalMs))
                }
                else -> {
                    val route = result.getOrThrow()
                    voiceRoutingGeneration++ // other overheard clips still being checked are now stale
                    holdStillWhileThinking("call_word")
                    val id = voiceLog?.saveRecording(wavBytes)
                    handleVoiceRoute(route)
                    logVoice(id, audioMs, totalMs, result, superseded = false, calledBy = "call_word")
                }
            }
        }
    }

    /**
     * temi stands still while it works out an answer: a follow or a voice-started trip stops here,
     * and patrol and person-follow already yield while a voice turn is busy. A delivery mission is
     * left alone, because stopping its goTo would fail the mission ("멈춰" stops it on purpose).
     */
    private fun holdStillWhileThinking(calledBy: String) {
        if (coordinator.state.value.phase.isMissionBusy()) return
        val error = runCatching { robotGateway.stopMovement() }.exceptionOrNull()
        voiceLog?.record("think_stop", mapOf(
            "calledBy" to calledBy,
            "error" to error?.let { it.message ?: it.javaClass.simpleName },
        ))
    }

    private fun logVoice(
        recordingId: String?, audioMs: Long, totalMs: Long, result: Result<VoiceRoute>, superseded: Boolean, calledBy: String,
    ) {
        val route = result.getOrNull()
        val shown = voiceInput.value
        voiceLog?.record("voice", mapOf(
            "id" to recordingId,
            "wav" to recordingId?.let { "$it.wav" },
            "calledBy" to calledBy,
            "audioMs" to audioMs,
            "transcript" to route?.transcript,
            "model" to route?.model,
            "transcribeMs" to route?.transcribeMs,
            "routeMs" to route?.routeMs,
            "totalMs" to totalMs,
            "destination" to route?.destination?.name,
            "answer" to route?.answer,
            "deviceCommand" to route?.deviceCommand?.let { "${it.action} ${it.level ?: ""}".trim() },
            "warning" to route?.warning,
            "error" to result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName },
            "shownStatus" to if (superseded) null else shown.status,
            "shownError" to if (superseded) null else shown.error,
            "superseded" to superseded.takeIf { it },
        ))
    }

    /** @param calledBy "button", or "wake_word" when Porcupine heard "테미야" and [wavBytes] is the command after it. */
    fun routeVoice(wavBytes: ByteArray, calledBy: String = "button") {
        ambientVoiceJobs.forEach { it.cancel() }
        ambientVoiceJobs.clear()
        voiceRoutingJob?.cancel()
        voiceRoutingJob = null
        val generation = ++voiceRoutingGeneration
        val settings = featureSettingsStore.current()
        if (!settings.voiceInputEnabled) {
            voiceInput.value = VoiceInputUiState(error = "음성 입력이 기능 설정에서 꺼져 있습니다.")
            return
        }
        if (!supplyGuideClient.voiceRoutingEnabled) {
            voiceInput.value = VoiceInputUiState(error = supplyGuideClient.voiceRoutingStatusMessage)
            return
        }

        voiceInput.value = VoiceInputUiState(
            isTranscribing = true,
            status = "LLM이 원음을 듣고 처리 경로를 판단하는 중입니다…",
        )
        holdStillWhileThinking(calledBy)
        val recordingId = voiceLog?.saveRecording(wavBytes)
        val audioMs = ((wavBytes.size - 44).coerceAtLeast(0) / 32).toLong() // 16 kHz mono PCM16
        val startedAt = System.nanoTime()
        voiceRoutingJob = viewModelScope.launch {
            val result = supplyGuideClient.voiceRoutingGateway.routeWav(wavBytes)
            val totalMs = (System.nanoTime() - startedAt) / 1_000_000
            val superseded = generation != voiceRoutingGeneration
            result.fold(
                onSuccess = { route -> if (!superseded) handleVoiceRoute(route) },
                onFailure = { error ->
                    if (!superseded) voiceInput.value = VoiceInputUiState(
                        error = error.message ?: "LLM이 음성 처리 경로를 결정하지 못했습니다.",
                    )
                },
            )
            logVoice(recordingId, audioMs, totalMs, result, superseded, calledBy = calledBy)
        }
    }

    fun updateVoiceStatus(status: String, recording: Boolean = false) {
        voiceInput.value = voiceInput.value.copy(
            isRecording = recording,
            isTranscribing = false,
            status = status,
            error = null,
        )
    }

    fun reportVoiceError(error: Throwable) {
        voiceInput.value = VoiceInputUiState(
            error = error.message ?: "음성 입력을 시작하지 못했습니다.",
        )
    }

    fun saveFeatureSettings(settings: FeatureSettings): Result<Unit> {
        val validation = basketClient.validate(settings)
        if (validation.isFailure) return validation
        if (settings.rangeGuardEnabled && !settings.basketIntegrationEnabled) {
            return Result.failure(
                IllegalStateException("초음파 장애물 감지는 ESP32/Arduino 바구니 연동을 켜야 쓸 수 있어요."),
            )
        }
        val currentSettings = featureSettingsStore.current()
        val basketSettingsChanged = !currentSettings.hasSameBasketSettings(settings)
        if (basketSettingsChanged && basketAction.value.isLoading) {
            return Result.failure(IllegalStateException("바구니 명령 처리 중에는 연결 설정을 바꿀 수 없습니다."))
        }
        if (basketSettingsChanged && activeBasketMissionController != null) {
            return Result.failure(IllegalStateException("진행 중인 배부를 안전하게 종료한 뒤 바구니 설정을 바꿔 주세요."))
        }
        if (basketSettingsChanged) {
            basketRefreshJob?.cancel()
            basketRefresh.value = BasketRefreshState()
            basketAction.value = BasketActionState()
        }
        featureSettingsStore.save(settings)
        if (currentSettings.canListenForWakeWord && !settings.canListenForWakeWord) {
            ambientVoiceJobs.forEach { it.cancel() }
            ambientVoiceJobs.clear()
            if (voiceInput.value.isTranscribing && voiceRoutingJob?.isActive != true) {
                voiceInput.value = VoiceInputUiState()
            }
        }
        if (basketSettingsChanged) basketClient.apply(settings)
        if (!settings.aiAssistantEnabled) {
            guideRequestJob?.cancel()
            schoolAnswerRequestJob?.cancel()
            clearGuide()
            schoolAnswerLoad.value = SchoolAnswerUiState()
            voiceInput.value = VoiceInputUiState(
                status = if (settings.voiceInputEnabled) {
                    "학교 AI 안내는 꺼져 있습니다. 원음 라우터의 안전 명령과 temi 기본 기능은 사용할 수 있습니다."
                } else {
                    "AI 안내와 음성 입력이 꺼져 있습니다."
                },
            )
        }
        if (!settings.voiceInputEnabled) {
            voiceRoutingJob?.cancel()
            voiceRoutingJob = null
            voiceRoutingGeneration += 1
            voiceInput.value = VoiceInputUiState(status = "음성 입력이 꺼져 있습니다.")
        }
        if (basketSettingsChanged && settings.basketIntegrationEnabled) {
            refreshBasket()
        }
        return Result.success(Unit)
    }

    /** The basket firmware verifies [password]; the app only forwards what was typed. */
    fun requestBasketUnlock(password: String) {
        val snapshot = coordinator.state.value
        val stop = snapshot.currentStop
        if (snapshot.phase != DeliveryPhase.WAITING_FOR_PICKUP || snapshot.personCheckPending || stop == null) return
        if (!basketClient.current().enabled) return
        if (password.isEmpty()) {
            basketAction.value = BasketActionState(error = "바구니 비밀번호를 입력해 주세요.")
            return
        }
        val controller = activeBasketMissionController
        if (controller == null) {
            basketAction.value = BasketActionState(
                error = "이 배부 지점에 대해 준비된 바구니 작업이 없습니다.",
            )
            return
        }
        launchBasketAction("바구니 상태를 다시 확인하고 잠금을 해제하는 중입니다…") {
            controller.unlock(stop.toBasketMissionStop(), password).getOrThrow()
            syncBasketMissionState(controller)
            "${stop.destination.displayName} 바구니 잠금이 해제되었습니다."
        }
    }

    fun requestBasketSafeLock() {
        val activeClient = basketClient.current()
        if (!activeClient.enabled || basketAction.value.isLoading) return
        val controller = activeBasketMissionController
        if (controller != null && coordinator.state.value.phase.isBasketMissionControllable()) {
            clearGuide()
            coordinator.cancel()
        }
        basketSafetyStopRequested = true
        launchBasketAction(
            progressMessage = "Arduino 바구니를 안전 잠금 상태로 전환하는 중입니다…",
            ensureTerminalSafety = false,
        ) {
            if (controller == null) {
                activeClient.gateway.safeState("temi 앱에서 요청한 수동 안전 잠금").getOrThrow()
            } else {
                controller.safeState("temi 앱에서 요청한 수동 안전 잠금").getOrThrow()
                activeBasketMissionController = null
                syncBasketMissionState(null)
            }
            basketSafetyStopRequested = false
            "Arduino 바구니를 안전 잠금 상태로 전환했습니다."
        }
    }

    /**
     * Opens the basket from the screen without a delivery (replaces the serial "u"/BOOT path).
     * The firmware checks [password] and keeps the basket open until [requestBasketManualLock].
     */
    fun requestBasketManualUnlock(password: String) {
        val activeClient = basketClient.current()
        if (!activeClient.enabled || basketAction.value.isLoading) return
        if (password.isEmpty()) {
            basketAction.value = BasketActionState(error = "바구니 비밀번호를 입력해 주세요.")
            return
        }
        launchBasketAction("비밀번호를 확인하고 바구니를 여는 중입니다…") {
            activeClient.gateway.manualUnlock(password).getOrThrow()
            "바구니가 열렸습니다. 다 쓰면 '바구니 잠그기'를 눌러 주세요."
        }
    }

    fun requestBasketManualLock() {
        val activeClient = basketClient.current()
        if (!activeClient.enabled || basketAction.value.isLoading) return
        launchBasketAction("바구니를 잠그는 중입니다…") {
            activeClient.gateway.manualLock().getOrThrow()
            "바구니를 잠갔습니다."
        }
    }

    fun confirmPickup() {
        clearGuide()
        val snapshot = coordinator.state.value
        val stop = snapshot.currentStop
        if (snapshot.phase != DeliveryPhase.WAITING_FOR_PICKUP || snapshot.personCheckPending || stop == null) return
        if (!basketClient.current().enabled) {
            confirmPickupAndRememberPerson()
            return
        }
        val controller = activeBasketMissionController
        if (controller == null) {
            basketAction.value = BasketActionState(error = "준비된 바구니 작업이 없어 다음 지점으로 이동하지 않습니다.")
            return
        }
        val nextStop = snapshot.route?.stops?.getOrNull(snapshot.stopIndex + 1)
        launchBasketAction("문 닫힘과 잠금을 확인한 뒤 다음 지점을 준비하는 중입니다…") {
            personTargetFor(stop.id)?.let { personReceiptLedger.record(it) }
            controller.completePickup(
                currentStop = stop.toBasketMissionStop(),
                nextStop = nextStop?.toBasketMissionStop(),
            ).getOrThrow()
            syncBasketMissionState(controller.takeIf(BasketMissionController::hasActiveMission))
            if (!controller.hasActiveMission) {
                activeBasketMissionController = null
            }
            if (basketSafetyStopRequested) {
                return@launchBasketAction "긴급 정지 요청에 따라 다음 지점으로 이동하지 않습니다."
            }
            confirmPickupAndRememberPerson()
            if (nextStop == null) {
                "마지막 지점의 바구니 잠금을 확인했습니다."
            } else {
                "바구니 잠금과 다음 배부 지점 준비를 확인했습니다."
            }
        }
    }

    private fun confirmPickupAndRememberPerson() {
        val before = coordinator.state.value
        val stopId = before.currentStop?.id ?: return
        if (before.phase == DeliveryPhase.WAITING_FOR_PICKUP) {
            val saved = runCatching {
                personTargetFor(stopId)?.let { personReceiptLedger.record(it) }
            }
            if (saved.isFailure) {
                voiceInput.value = VoiceInputUiState(error = "수령 기록을 저장하지 못했습니다. 수령 확인을 다시 눌러 주세요.")
                return
            }
        }
        coordinator.confirmPickup()
        if (before.phase == DeliveryPhase.WAITING_FOR_PICKUP && stopId.startsWith("detected-person-") &&
            coordinator.state.value.phase != DeliveryPhase.WAITING_FOR_PICKUP) personReceipts.add(stopId)
    }

    private fun personTargetFor(stopId: String): PersonDeliveryTarget? =
        pendingPersonTarget?.takeIf { it.stopId == stopId } ?: personRouteTargets[stopId]

    fun retry() {
        clearGuide()
        coordinator.retry()
    }

    fun skipCurrentStop() {
        clearGuide()
        val snapshot = coordinator.state.value
        val canSkip = snapshot.phase == DeliveryPhase.WAITING_FOR_PICKUP ||
            (snapshot.phase == DeliveryPhase.FAILED && snapshot.failure?.target == FailureTarget.CURRENT_STOP)
        if (!canSkip) return
        val stop = snapshot.currentStop ?: return
        if (!basketClient.current().enabled) {
            coordinator.skipCurrentStop()
            return
        }
        val controller = activeBasketMissionController
        if (controller == null) {
            basketAction.value = BasketActionState(error = "준비된 바구니 작업이 없어 현재 지점을 건너뛰지 않습니다.")
            return
        }
        val nextStop = snapshot.route?.stops?.getOrNull(snapshot.stopIndex + 1)
        launchBasketAction("바구니를 잠그고 현재 지점을 건너뛸 준비를 하는 중입니다…") {
            controller.skipStop(
                currentStop = stop.toBasketMissionStop(),
                nextStop = nextStop?.toBasketMissionStop(),
            ).getOrThrow()
            syncBasketMissionState(controller.takeIf(BasketMissionController::hasActiveMission))
            if (!controller.hasActiveMission) {
                activeBasketMissionController = null
            }
            if (basketSafetyStopRequested) {
                return@launchBasketAction "긴급 정지 요청에 따라 다음 지점으로 이동하지 않습니다."
            }
            coordinator.skipCurrentStop()
            "바구니 안전 상태를 확인하고 현재 지점을 건너뛰었습니다."
        }
    }

    fun returnNow() {
        clearGuide()
        val controller = activeBasketMissionController
        if (controller == null) {
            coordinator.returnNow()
            return
        }
        basketSafetyStopRequested = false
        launchBasketAction("복귀 전에 바구니를 안전 잠금 상태로 전환하는 중입니다…") {
            controller.safeState("temi 즉시 복귀").getOrThrow()
            activeBasketMissionController = null
            syncBasketMissionState(null)
            if (basketSafetyStopRequested) {
                return@launchBasketAction "긴급 정지 요청에 따라 복귀 이동을 시작하지 않습니다."
            }
            coordinator.returnNow()
            basketSafetyStopRequested = false
            "바구니 안전 잠금을 확인하고 복귀를 시작했습니다."
        }
    }

    fun cancel() {
        clearGuide()
        basketSafetyStopRequested = true
        coordinator.cancel()
        secureActiveBasket("temi 배부 작업 취소")
    }

    fun prepareForAppKill() {
        clearGuide()
        schoolAnswerRequestJob?.cancel()
        schoolAnswerRequestJob = null
        schoolAnswerRequestGeneration += 1
        voiceRoutingJob?.cancel()
        voiceRoutingJob = null
        voiceRoutingGeneration += 1
        AppKillCoordinator(
            stopRobot = coordinator::stopForAppKill,
            kioskGateway = kioskGateway,
        ).prepareForAppKill()
    }

    fun emergencyStop() {
        clearGuide()
        basketSafetyStopRequested = true
        coordinator.emergencyStop()
        secureActiveBasket("temi 긴급 정지")
    }

    fun reset() {
        clearGuide()
        coordinator.reset()
    }

    override fun onCleared() {
        guideRequestJob?.cancel()
        schoolAnswerRequestJob?.cancel()
        basketRefreshJob?.cancel()
        basketActionJob?.cancel()
        voiceRoutingJob?.cancel()
        super.onCleared()
    }

    private fun launchBasketAction(
        progressMessage: String,
        ensureTerminalSafety: Boolean = true,
        action: suspend () -> String,
    ) {
        if (basketAction.value.isLoading) return
        basketRefreshJob?.cancel()
        basketRefresh.value = BasketRefreshState()
        basketAction.value = BasketActionState(
            isLoading = true,
            message = progressMessage,
        )
        basketActionJob = viewModelScope.launch {
            try {
                basketAction.value = BasketActionState(message = action())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Throwable) {
                basketAction.value = BasketActionState(
                    error = cause.message ?: "Arduino 바구니 명령을 처리하지 못했습니다.",
                )
            }
            if (
                ensureTerminalSafety &&
                coordinator.state.value.phase in setOf(
                    DeliveryPhase.CANCELLED,
                    DeliveryPhase.EMERGENCY_STOPPED,
                ) &&
                activeBasketMissionController != null
            ) {
                secureActiveBasket("temi 배부 작업 중단")
            }
        }
    }

    private fun secureActiveBasket(reason: String) {
        val controller = activeBasketMissionController ?: return
        launchBasketAction(
            progressMessage = "중단된 작업의 바구니를 안전 잠금 상태로 전환하는 중입니다…",
            ensureTerminalSafety = false,
        ) {
            controller.safeState(reason).getOrThrow()
            if (activeBasketMissionController === controller) {
                activeBasketMissionController = null
                basketSafetyStopRequested = false
                syncBasketMissionState(null)
            }
            "중단된 작업의 바구니를 안전 잠금 상태로 전환했습니다."
        }
    }

    private fun syncBasketMissionState(controller: BasketMissionController?) {
        basketMission.value = if (controller == null || !controller.hasActiveMission) {
            BasketMissionUiState()
        } else {
            BasketMissionUiState(
                activeStopId = controller.activeStopId,
                unlockedStopId = controller.activeStopId.takeIf {
                    controller.isCurrentStopUnlocked
                },
            )
        }
    }

    private fun isStillWaitingAt(stopId: String): Boolean {
        val current = coordinator.state.value
        return current.phase == DeliveryPhase.WAITING_FOR_PICKUP && current.currentStop?.id == stopId
    }

    private fun clearGuide() {
        guideRequestJob?.cancel()
        guideRequestJob = null
        guideRequestGeneration += 1
        guideLoad.value = SupplyGuideUiState()
    }

    private fun isAiAssistantAvailable(): Boolean =
        featureSettingsStore.current().aiAssistantEnabled && supplyGuideClient.enabled

    private fun handleVoiceRoute(route: VoiceRoute) {
        val normalized = route.transcript.trim()
        if (normalized.isEmpty()) return
        val recognizedState = VoiceInputUiState(
            transcript = normalized,
            model = route.model,
            warning = route.warning,
            status = "원음 LLM 라우팅 완료 · ${route.durationMs}ms",
        )

        // A robot command the AI returned is run as given; no phrase list is consulted.
        val aiCommand = route.robotCommand
            ?.takeIf { route.destination == VoiceRouteDestination.ROBOT_COMMAND }
            ?.toVoiceRobotCommand()
        if (aiCommand != null) {
            if (aiCommand != VoiceRobotCommand.StopMovement && rejectWhileBasketOpen(recognizedState, route)) return
            renderVoiceCommandResult(
                handleVoiceCommand.execute(aiCommand, featureSettingsStore.current().deliveryControlsEnabled),
                recognizedState,
            )
            return
        }

        // No structured command (older server): fall back to the local phrase parser.
        val commandText = if (route.destination == VoiceRouteDestination.ROBOT_COMMAND) {
            handleVoiceCommand.commandPhrase(normalized)
        } else normalized
        val interpretation = handleVoiceCommand.interpret(commandText)
        val isExplicitStop = interpretation is VoiceCommandInterpretation.Matched &&
            interpretation.command == VoiceRobotCommand.StopMovement
        val isMovementLike = interpretation !is VoiceCommandInterpretation.NotACommand
        if (isMovementLike && !isExplicitStop && rejectWhileBasketOpen(recognizedState, route)) return
        val commandResult = handleVoiceCommand(
            transcript = commandText,
            movementControlsEnabled = featureSettingsStore.current().deliveryControlsEnabled,
        )
        if (commandResult !is VoiceCommandResult.NotACommand) {
            renderVoiceCommandResult(commandResult, recognizedState)
            return
        }

        when (route.destination) {
            VoiceRouteDestination.DEVICE_COMMAND -> {
                val command = route.deviceCommand
                if (command == null) {
                    voiceInput.value = recognizedState.copy(error = "음량 명령이 비어 있어 실행하지 않았습니다.")
                    return
                }
                deviceVolumeController.execute(command)
                    .onSuccess { level ->
                        val message = "음량을 $level/10 단계로 변경 요청했습니다."
                        // A mute request remains visible on screen without generating inaudible TTS.
                        val speechError = if (level > 0) speakIfEnabled(message) else null
                        voiceInput.value = recognizedState.copy(
                            handledAsCommand = true, status = message,
                            warning = combineWarnings(route.warning, speechError?.message),
                        )
                    }
                    .onFailure { cause ->
                        voiceInput.value = recognizedState.copy(
                            handledAsCommand = true, error = cause.message ?: "음량 변경을 요청하지 못했습니다.",
                        )
                    }
            }

            VoiceRouteDestination.ROBOT_COMMAND -> {
                val message = "명령을 확인하지 못했어요. 할 일을 다시 말씀해 주세요."
                val speechError = speakIfEnabled(message)
                voiceInput.value = recognizedState.copy(
                    handledAsCommand = true,
                    status = message,
                    warning = combineWarnings(
                        route.warning,
                        speechError?.let { "거절 안내를 음성으로 출력하지 못했습니다." },
                    ),
                )
            }

            VoiceRouteDestination.SCHOOL_ASSISTANT -> {
                if (isAiAssistantAvailable()) {
                    voiceInput.value = recognizedState.copy(
                        status = "학교 안내 기능으로 전달했습니다.",
                        contactCard = contactCardFor(normalized),
                    )
                    askSchoolQuestion(normalized)
                } else {
                    voiceInput.value = recognizedState.copy(
                        status = "학교 안내로 분류했지만 AI 담당자·물품 안내가 꺼져 있습니다.",
                        warning = combineWarnings(route.warning, supplyGuideClient.statusMessage),
                    )
                }
            }

            VoiceRouteDestination.ASSISTANT -> {
                val answer = route.answer?.trim().orEmpty()
                if (answer.isEmpty()) {
                    voiceInput.value = recognizedState.copy(error = "Gemini 답변이 비어 있습니다.")
                } else {
                    // Shown before TTS so the numbers are on screen while temi speaks.
                    val contactCard = contactCardFor(normalized)
                    voiceInput.value = recognizedState.copy(status = answer, contactCard = contactCard)
                    val speechError = speakIfEnabled(answer)
                    voiceInput.value = recognizedState.copy(status = answer, contactCard = contactCard,
                        warning = combineWarnings(route.warning, speechError?.message))
                }
            }
            VoiceRouteDestination.TEMI_BUILTIN -> {
                voiceInput.value = recognizedState.copy(error = "이전 음성 서버 응답입니다. Gemini 서버로 업데이트해 주세요.")
            }
        }
    }

    /** The basket door is open at a stop: refuse any movement until pickup is confirmed. */
    private fun rejectWhileBasketOpen(recognizedState: VoiceInputUiState, route: VoiceRoute): Boolean {
        if (activeBasketMissionController == null ||
            coordinator.state.value.phase != DeliveryPhase.WAITING_FOR_PICKUP) return false
        val message = "바구니 수령 절차가 끝나지 않아 이동 명령을 실행하지 않았습니다. 문을 닫고 수령 확인 또는 안전 잠금을 눌러 주세요."
        val speechError = speakIfEnabled(message)
        voiceInput.value = recognizedState.copy(
            handledAsCommand = true,
            status = message,
            warning = combineWarnings(
                route.warning,
                speechError?.let { "거절 안내를 음성으로 출력하지 못했습니다." },
            ),
        )
        return true
    }

    private fun AiRobotCommand.toVoiceRobotCommand(): VoiceRobotCommand? = when (action) {
        RobotCommandAction.STOP -> VoiceRobotCommand.StopMovement
        RobotCommandAction.FOLLOW_ME -> VoiceRobotCommand.FollowMe
        RobotCommandAction.GO_HOME -> VoiceRobotCommand.GoToHomeBase
        RobotCommandAction.GO_TO -> location?.let(VoiceRobotCommand::GoToSavedLocation)
    }

    private fun renderVoiceCommandResult(
        result: VoiceCommandResult,
        recognizedState: VoiceInputUiState,
    ) {
        voiceInput.value = when (result) {
            VoiceCommandResult.NotACommand -> recognizedState
            is VoiceCommandResult.Executed -> recognizedState.copy(
                handledAsCommand = true,
                status = result.message,
                warning = combineWarnings(recognizedState.warning, result.warning),
            )
            is VoiceCommandResult.Rejected -> {
                val speechError = speakIfEnabled(result.message)
                recognizedState.copy(
                    handledAsCommand = true,
                    status = result.message,
                    warning = combineWarnings(
                        recognizedState.warning,
                        speechError?.let { "거절 안내를 음성으로 출력하지 못했습니다." },
                    ),
                )
            }
            is VoiceCommandResult.Failed -> recognizedState.copy(
                handledAsCommand = true,
                error = result.message,
            )
        }
    }

    private fun contactCardFor(text: String): String? =
        SchoolContactDirectory.format(supplyGuideClient.contactDirectory.find(text)).ifBlank { null }

    private fun combineWarnings(vararg warnings: String?): String? =
        warnings.filterNotNull().filter(String::isNotBlank).joinToString(" ").ifBlank { null }

    private fun speakIfEnabled(text: String): Throwable? {
        if (!featureSettingsStore.current().speechOutputEnabled) return null
        return runCatching { robotGateway.speak(text) }.exceptionOrNull()
    }

    data class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(DeliveryViewModel::class.java))
            return DeliveryViewModel(
                personReceiptLedger = container.personReceipts,
                coordinator = container.deliveryCoordinator,
                routeRepository = container.routeRepository,
                robotGateway = container.robotGateway,
                supplyGuideClient = container.supplyGuideClient,
                kioskGateway = container.kioskGateway,
                basketClient = container.basketClient,
                featureSettingsStore = container.featureSettingsStore,
                handleVoiceCommand = container.handleVoiceCommand,
                deviceVolumeController = container.deviceVolumeController,
                voiceLog = container.voiceLog,
            ) as T
        }
    }
}

private data class RouteLoadState(
    val isLoading: Boolean = false,
    val route: DeliveryRoute? = null,
    val error: String? = null,
)

data class SupplyGuideUiState(
    val stopId: String? = null,
    val isLoading: Boolean = false,
    val explanation: String? = null,
    val source: SupplyGuideSource? = null,
    val model: String? = null,
    val warning: String? = null,
    val error: String? = null,
)

data class SchoolAnswerUiState(
    val isLoading: Boolean = false,
    val answer: SchoolAnswer? = null,
    val error: String? = null,
)

private data class BasketRefreshState(
    val isLoading: Boolean = false,
    val error: String? = null,
)

private data class BasketActionState(
    val isLoading: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

private data class BasketMissionUiState(
    val activeStopId: String? = null,
    val unlockedStopId: String? = null,
)

data class VoiceInputUiState(
    val isRecording: Boolean = false,
    val isTranscribing: Boolean = false,
    val transcript: String? = null,
    val model: String? = null,
    val warning: String? = null,
    val handledAsCommand: Boolean = false,
    val status: String = "원음을 먼저 LLM이 듣고 앱 명령·학교 안내·temi 기본 기능 중 하나를 선택합니다.",
    val error: String? = null,
    /** Department phone numbers found for what was said; shown large under the voice status. */
    val contactCard: String? = null,
)

data class BasketUiState(
    val enabled: Boolean = false,
    val featureStatus: String = "바구니 설정을 확인해 주세요.",
    val connection: BasketConnectionState = BasketConnectionState.DISABLED,
    val snapshot: BasketSnapshot = BasketSnapshot.unknown(),
    val isRefreshing: Boolean = false,
    val isActing: Boolean = false,
    val actionMessage: String? = null,
    val error: String? = null,
    val missionStopId: String? = null,
    val unlockedStopId: String? = null,
)

data class DeliveryUiState(
    val isLoadingRoute: Boolean = true,
    val route: DeliveryRoute? = null,
    val routeError: String? = null,
    val mission: DeliverySnapshot = DeliverySnapshot(),
    val robotReady: Boolean = false,
    val savedLocations: List<String> = emptyList(),
    val currentPose: RobotPose? = null,
    val kiosk: KioskState = KioskState(),
    val guideFeatureEnabled: Boolean = false,
    val guideFeatureStatus: String = "AI 안내 설정을 확인해 주세요.",
    val voiceRoutingEnabled: Boolean = false,
    val voiceRoutingStatus: String = "원음 LLM 라우터 설정을 확인해 주세요.",
    val guide: SupplyGuideUiState = SupplyGuideUiState(),
    val schoolAnswer: SchoolAnswerUiState = SchoolAnswerUiState(),
    val basket: BasketUiState = BasketUiState(),
    val voiceInput: VoiceInputUiState = VoiceInputUiState(),
    val featureSettings: FeatureSettings = FeatureSettings(),
)

private fun DeliveryStop.toBasketMissionStop() = BasketMissionStop(
    stopId = id,
    expectedQuantity = quantity,
)

private fun FeatureSettings.hasSameBasketSettings(other: FeatureSettings): Boolean =
    basketIntegrationEnabled == other.basketIntegrationEnabled &&
        basketBaseUrl.trim().trimEnd('/') == other.basketBaseUrl.trim().trimEnd('/') &&
        basketDeviceId.trim() == other.basketDeviceId.trim() &&
        basketDeviceToken.trim() == other.basketDeviceToken.trim()

private fun DeliveryPhase.isBasketMissionControllable(): Boolean =
    this == DeliveryPhase.NAVIGATING ||
        this == DeliveryPhase.WAITING_FOR_PICKUP ||
        this == DeliveryPhase.RETURNING ||
        this == DeliveryPhase.FAILED ||
        this == DeliveryPhase.EMERGENCY_STOPPED

/** Head tilt to 0°, three temi range samples and a 1 s stable track all fit in this window. */
private const val MAX_AMBIENT_CHECKS = 2
private const val IGNORED_OPENING_CHARS = 6
private const val PERSON_CHECK_TIMEOUT_MILLIS = 6_000L
private const val VISIBLE_PERSON_CHECK_TIMEOUT_MILLIS = 15_000L
const val VISIBLE_PERSON_STOP_PREFIX = "visible-person-"

fun String.isVisiblePersonStop() = startsWith(VISIBLE_PERSON_STOP_PREFIX)
