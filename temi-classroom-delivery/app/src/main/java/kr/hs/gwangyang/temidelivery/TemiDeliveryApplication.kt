package kr.hs.gwangyang.temidelivery

import android.app.Application
import com.robotemi.sdk.Robot
import com.robotemi.sdk.permission.Permission
import kr.hs.gwangyang.temidelivery.aiguide.SupplyGuideClientFactory
import kr.hs.gwangyang.temidelivery.data.AssetDeliveryRouteRepository
import kr.hs.gwangyang.temidelivery.data.TemiKioskGateway
import kr.hs.gwangyang.temidelivery.data.TemiHeadControl
import kr.hs.gwangyang.temidelivery.data.TemiRobotGateway
import kr.hs.gwangyang.temidelivery.data.TemiMapLoopLoader
import kr.hs.gwangyang.temidelivery.domain.DeliveryCoordinator
import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase
import kr.hs.gwangyang.temidelivery.domain.HandleVoiceCommandUseCase
import kr.hs.gwangyang.temidelivery.domain.RangeGuardedRobotGateway
import kr.hs.gwangyang.temidelivery.domain.RobotGateway
import android.os.SystemClock
import kr.hs.gwangyang.temidelivery.domain.VoiceCommandInterpreter
import kr.hs.gwangyang.temidelivery.vision.PersonNavigationGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.robotemi.sdk.BatteryData
import com.robotemi.sdk.listeners.OnBatteryStatusChangedListener
import com.robotemi.sdk.listeners.OnUserInteractionChangedListener
import kr.hs.gwangyang.temidelivery.roam.AutoRoamController
import kr.hs.gwangyang.temidelivery.roam.BatteryStatus
import kr.hs.gwangyang.temidelivery.roam.isMissionBusy

class TemiDeliveryApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(application: Application) {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val featureSettingsStore = FeatureSettingsStore(application)
    val supplyGuideClient = SupplyGuideClientFactory.fromAsset(application, bazeApiKey = BuildConfig.BAZE_API_KEY)
    val voiceLog = VoiceLog(VoiceLog.directoryFor(application))
    val speechOutput = SpeechOutputController(
        supplyGuideClient.speechSynthesisGateway, AndroidSpeechPlayer(), applicationScope,
        enabled = { featureSettingsStore.current().speechOutputEnabled },
        onError = { android.widget.Toast.makeText(application, it, android.widget.Toast.LENGTH_LONG).show() },
        onSpoken = { text, synthMs, playMs, error ->
            voiceLog.record("speech", mapOf("text" to text, "synthMs" to synthMs, "playMs" to playMs, "error" to error))
        },
    )
    private val personReceiptStore = kr.hs.gwangyang.temidelivery.vision.PersonReceiptStore(application)
    val personReceipts = kr.hs.gwangyang.temidelivery.vision.PersonReceiptLedger(
        personReceiptStore.load(), personReceiptStore::save, personReceiptStore.loadFailed)
    val personTracker = kr.hs.gwangyang.temidelivery.vision.PersonTracker(System.currentTimeMillis())
    val personNavigationGate = PersonNavigationGate()
    val headControl: TemiHeadControl = TemiHeadControl(
        Robot.getInstance(), featureSettingsStore, applicationScope,
        emergencyStopped = { deliveryCoordinator.state.value.phase == DeliveryPhase.EMERGENCY_STOPPED },
    )
    private val temiGateway: TemiRobotGateway = TemiRobotGateway(
        robot = Robot.getInstance(),
        beforeStopMovement = { speechOutput.stop(); headControl.controller.pauseAfterStop() },
        beforeFollow = headControl::beforeFollow,
        speakText = speechOutput::speak,
        speechEnabled = { featureSettingsStore.current().speechOutputEnabled },
        coordinateNavigationAllowed = personNavigationGate::permits,
    )

    /** Basket ultrasonic sensors on top of temi's lidar; every goTo in the app goes through it. */
    val rangeGuard = RangeGuardedRobotGateway(
        delegate = temiGateway,
        now = SystemClock::elapsedRealtime,
        // A guard stop is a pause, not a user stop: keep speech and head control as they are.
        haltWheels = { Robot.getInstance().stopMovement() },
        frontSensorAimed = { !featureSettingsStore.current().frontSonarOnScreen || headControl.screenLevel() },
    )
    val robotGateway: RobotGateway = rangeGuard
    private val rangeSensorPoller = RangeSensorPoller(rangeGuard, featureSettingsStore.settings)
    val kioskGateway = TemiKioskGateway(Robot.getInstance())
    val deviceVolumeController = Robot.getInstance().let { robot ->
        DeviceVolumeController(
            isReady = { robot.isReady },
            canChangeSettings = { robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED },
            readVolume = { robot.volume },
            writeVolume = { robot.setVolume(it, showDrawer = false) },
        )
    }
    val routeRepository = AssetDeliveryRouteRepository(application)

    /** Set by MainActivity while it exists; PcControlReceiver hands app-level commands to it (main thread). */
    var pcCommandHandler: ((String, android.content.Intent) -> org.json.JSONObject)? = null

    init {
        // Before anything collects robotGateway.navigationEvents, so no temi event is lost.
        rangeGuard.start(applicationScope)
        // A front sensor on the screen needs the screen level for as long as a goTo is guarded.
        applicationScope.launch { rangeGuard.state.collect { headControl.controller.setNavigating(it.guarding) } }
    }

    val deliveryCoordinator: DeliveryCoordinator = DeliveryCoordinator(robotGateway, applicationScope)
    val handleVoiceCommand = HandleVoiceCommandUseCase(
        interpreter = VoiceCommandInterpreter(),
        deliveryCoordinator = deliveryCoordinator,
        robotGateway = robotGateway,
    )
    val basketClient = RuntimeBasketClient(featureSettingsStore.current())
    private val basketAddressWatcher = BasketAddressWatcher(application, featureSettingsStore, basketClient)
    private val mapLoopLoader = TemiMapLoopLoader(Robot.getInstance())
    val autoRoam = AutoRoamController(robotGateway, loopLoader = mapLoopLoader::load)

    init {
        temiGateway.start()
        headControl.start()
        rangeSensorPoller.start(applicationScope)
        basketAddressWatcher.start(applicationScope)
        startAutoRoam()
    }

    private fun startAutoRoam() {
        val robot = Robot.getInstance()
        // batteryData is null until temi's SDK connects and the listener only fires on change,
        // so poll as well; the low-battery return must not depend on a change event arriving.
        applicationScope.launch {
            while (true) {
                val data = runCatching { robot.batteryData }.getOrNull()
                data?.let { autoRoam.onBattery(it.toStatus()) }
                delay(if (data == null) BATTERY_RETRY_MILLIS else BATTERY_POLL_MILLIS)
            }
        }
        robot.addOnBatteryStatusChangedListener(object : OnBatteryStatusChangedListener {
            override fun onBatteryStatusChanged(batteryData: BatteryData?) {
                applicationScope.launch { autoRoam.onBattery(batteryData?.toStatus()) }
            }
        })
        // temi reports a person stepping up to it; patrol yields to them like a screen touch.
        robot.addOnUserInteractionChangedListener(object : OnUserInteractionChangedListener {
            override fun onUserInteraction(isInteracting: Boolean) {
                if (isInteracting) applicationScope.launch { autoRoam.onUserActivity() }
            }
        })
        applicationScope.launch {
            featureSettingsStore.settings.collect { autoRoam.setEnabled(it.autoRoamEnabled) }
        }
        applicationScope.launch {
            deliveryCoordinator.state.collect { autoRoam.setMissionBusy(it.phase.isMissionBusy()) }
        }
        autoRoam.start(applicationScope)
    }

    private fun BatteryData.toStatus() = BatteryStatus(percent = level, charging = isCharging)

    private companion object {
        const val BATTERY_POLL_MILLIS = 15_000L
        const val BATTERY_RETRY_MILLIS = 2_000L
    }
}
