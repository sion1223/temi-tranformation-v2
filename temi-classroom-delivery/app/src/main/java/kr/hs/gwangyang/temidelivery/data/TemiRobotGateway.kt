package kr.hs.gwangyang.temidelivery.data

import android.util.Log
import com.robotemi.sdk.Robot
import com.robotemi.sdk.listeners.OnGoToLocationStatusChangedListener
import com.robotemi.sdk.listeners.OnLocationsUpdatedListener
import com.robotemi.sdk.listeners.OnRobotReadyListener
import com.robotemi.sdk.navigation.model.Position
import com.robotemi.sdk.navigation.model.SpeedLevel
import com.robotemi.sdk.permission.Permission
import kr.hs.gwangyang.temidelivery.domain.DeliverySpeed
import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.NavigationEvent
import kr.hs.gwangyang.temidelivery.domain.NavigationStatus
import kr.hs.gwangyang.temidelivery.domain.RobotGateway
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Production adapter for the robotemi Android SDK. Register it once from Application.onCreate(). */
class TemiRobotGateway(
    private val robot: Robot,
    private val beforeStopMovement: () -> Unit = {},
    private val beforeFollow: () -> Unit = {},
    private val speakText: (String) -> Unit,
    private val speechEnabled: () -> Boolean = { true },
    private val coordinateNavigationAllowed: (Destination.Coordinate) -> Boolean = { !it.requiresVisualConfirmation },
) : RobotGateway,
    OnRobotReadyListener,
    OnGoToLocationStatusChangedListener,
    OnLocationsUpdatedListener {

    private val _isReady = MutableStateFlow(robot.isReady)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _savedLocations = MutableStateFlow<List<String>>(emptyList())
    override val savedLocations: StateFlow<List<String>> = _savedLocations.asStateFlow()

    private val _navigationEvents = MutableSharedFlow<NavigationEvent>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val navigationEvents: Flow<NavigationEvent> = _navigationEvents.asSharedFlow()

    private var registered = false
    private val startupSafetyStop = StartupSafetyStop()

    fun start() {
        if (registered) return
        registered = true
        robot.addOnRobotReadyListener(this)
        robot.addOnGoToLocationStatusChangedListener(this)
        robot.addOnLocationsUpdatedListener(this)
        applyStartupSafetyStop()
        refreshRobotState()
    }

    fun stop() {
        if (!registered) return
        robot.removeOnRobotReadyListener(this)
        robot.removeOnGoToLocationStatusChangedListener(this)
        robot.removeOnLocationsUpdateListener(this)
        registered = false
    }

    override fun onRobotReady(isReady: Boolean) {
        _isReady.value = isReady
        applyStartupSafetyStop()
        refreshRobotState()
    }

    override fun onLocationsUpdated(locations: List<String>) {
        _savedLocations.value = locations.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    override fun onGoToLocationStatusChanged(
        location: String,
        status: String,
        descriptionId: Int,
        description: String,
    ) {
        Log.d(TAG, "goTo '$location' $status id=$descriptionId $description")
        _navigationEvents.tryEmit(
            NavigationEvent(
                location = location,
                status = status.toDomainStatus(),
                descriptionId = descriptionId,
                description = description,
            ),
        )
    }

    override fun refreshRobotState() {
        val ready = robot.isReady
        if (ready) {
            applyStartupSafetyStop()
            disableLauncherWakeWord()
            applyDefaultMovementSpeeds()
            hideNavigationBillboard()
        }
        _isReady.value = ready
        _savedLocations.value = if (ready) {
            robot.locations.sortedWith(String.CASE_INSENSITIVE_ORDER)
        } else {
            emptyList()
        }
    }

    // The app listens for “테미야” through its own recorder, independently of Launcher.
    private fun disableLauncherWakeWord() {
        runCatching {
            if (!robot.wakeupWordDisabled) {
                robot.toggleWakeup(true)
            }
            Log.d(TAG, "Launcher wakeup disabled=${robot.wakeupWordDisabled}")
        }.onFailure { Log.w(TAG, "Cannot disable Launcher wakeup", it) }
    }

    override fun currentPose(): RobotPose? {
        if (!robot.isReady) return null
        return robot.getPosition().let { position ->
            RobotPose(
                x = position.x,
                y = position.y,
                yaw = position.yaw,
                isInMapArea = position.isInMapArea,
            )
        }
    }

    override fun navigateTo(
        destination: Destination,
        speed: DeliverySpeed,
        highAccuracyArrival: Boolean,
    ) {
        if (destination is Destination.Coordinate) {
            check(coordinateNavigationAllowed(destination)) { "사람의 위치 확인이 만료되었습니다. 새 작업에서 다시 감지해 주세요." }
        }
        val sdkSpeed = speed.toSdkNavigationSpeed()
        when (destination) {
            is Destination.SavedLocation -> robot.goTo(
                location = destination.name,
                backwards = false,
                noBypass = false,
                speedLevel = sdkSpeed,
                highAccuracyArrival = highAccuracyArrival,
                noRotationAtEnd = false,
            )

            is Destination.Coordinate -> robot.goToPosition(
                position = Position(destination.x, destination.y, destination.yaw),
                backwards = false,
                noBypass = false,
                speedLevel = sdkSpeed,
                highAccuracyArrival = highAccuracyArrival,
            )
        }
    }

    override fun stopMovement() {
        beforeStopMovement()
        robot.stopMovement()
    }

    override fun followMe(speed: DeliverySpeed) {
        beforeFollow()
        robot.beWithMe(speed.toSdkFollowSpeed())
    }

    override fun speak(text: String) {
        if (speechEnabled()) speakText(text)
    }

    override fun startDefaultNlu(text: String) {
        error("음성 처리는 Gemini에서 수행합니다. 앱과 서버 버전을 확인해 주세요.")
    }

    /**
     * A process restart loses the in-memory mission state while temi may still be moving.
     * Stop once on the first ready SDK callback; a failed SDK call remains retryable.
     */
    private fun applyStartupSafetyStop() {
        runCatching {
            startupSafetyStop.attempt(robot.isReady) { robot.stopMovement() }
        }
    }

    /** Keep temi's launcher defaults low for movement started outside explicit app goTo calls. */
    private fun applyDefaultMovementSpeeds() {
        val canChangeSettings = runCatching {
            robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED
        }.getOrDefault(false)
        if (!canChangeSettings) return

        runCatching {
            if (robot.goToSpeed != SpeedLevel.VERY_SLOW) {
                robot.goToSpeed = SpeedLevel.VERY_SLOW
            }
        }
        runCatching {
            if (robot.getFollowSpeed() != SpeedLevel.SLOW) {
                robot.setFollowSpeed(SpeedLevel.SLOW)
            }
        }
    }

    /**
     * temi's full-screen "가는 중입니다 / 도착했습니다" billboard covers the app during every goTo and
     * swallows touches, so the Stop button cannot be pressed while patrolling. The app shows its
     * own status screen instead. Kiosk apps only; elsewhere the SDK just logs an error.
     */
    private fun hideNavigationBillboard() {
        runCatching {
            if (!robot.navigationBillboardDisabled) robot.toggleNavigationBillboard(true)
        }
    }

    /**
     * Use an explicit max speed for every request. In particular, the app's VERY_SLOW
     * policy is 0.2 m/s, below temi's 0.3 m/s VERY_SLOW preset.
     */
    private fun DeliverySpeed.toSdkNavigationSpeed() =
        SpeedLevel.customSpeed(maxMetersPerSecond)

    /** temi follow mode supports SLOW as its lowest speed and ignores custom speeds. */
    private fun DeliverySpeed.toSdkFollowSpeed() = when (this) {
        DeliverySpeed.VERY_SLOW,
        DeliverySpeed.SLOW,
        -> SpeedLevel.SLOW

        DeliverySpeed.MEDIUM -> SpeedLevel.MEDIUM
    }

    private fun String.toDomainStatus() = when (this) {
        OnGoToLocationStatusChangedListener.START -> NavigationStatus.START
        OnGoToLocationStatusChangedListener.CALCULATING -> NavigationStatus.CALCULATING
        OnGoToLocationStatusChangedListener.GOING -> NavigationStatus.GOING
        OnGoToLocationStatusChangedListener.COMPLETE -> NavigationStatus.COMPLETE
        OnGoToLocationStatusChangedListener.ABORT -> NavigationStatus.ABORT
        OnGoToLocationStatusChangedListener.REPOSING -> NavigationStatus.REPOSING
        else -> NavigationStatus.UNKNOWN
    }
}

private const val TAG = "TemiGoTo"

internal class StartupSafetyStop {
    private var completed = false

    fun attempt(isReady: Boolean, stopMovement: () -> Unit): Boolean {
        if (!isReady || completed) return false
        stopMovement()
        completed = true
        return true
    }
}
