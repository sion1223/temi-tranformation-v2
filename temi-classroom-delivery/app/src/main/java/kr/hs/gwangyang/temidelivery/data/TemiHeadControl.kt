package kr.hs.gwangyang.temidelivery.data

import android.os.SystemClock
import android.util.Log
import com.robotemi.sdk.Robot
import com.robotemi.sdk.constants.Mode
import com.robotemi.sdk.listeners.OnBeWithMeStatusChangedListener
import com.robotemi.sdk.listeners.OnGoToLocationStatusChangedListener
import com.robotemi.sdk.listeners.OnRobotDragStateChangedListener
import com.robotemi.sdk.listeners.OnRobotLiftedListener
import com.robotemi.sdk.permission.Permission
import kr.hs.gwangyang.temidelivery.FRONT_SONAR_AIM_TOLERANCE
import kr.hs.gwangyang.temidelivery.FeatureSettingsStore
import kr.hs.gwangyang.temidelivery.HEAD_PAUSE_HOME_BASE
import kr.hs.gwangyang.temidelivery.HeadControlController
import kr.hs.gwangyang.temidelivery.HeadControlRobot
import kr.hs.gwangyang.temidelivery.HeadRobotSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** SDK calls and listener registration remain outside the independently tested head policy. */
class TemiHeadControl(
    private val robot: Robot,
    settings: FeatureSettingsStore,
    private val scope: CoroutineScope,
    emergencyStopped: () -> Boolean,
) : OnBeWithMeStatusChangedListener,
    OnGoToLocationStatusChangedListener,
    OnRobotLiftedListener,
    OnRobotDragStateChangedListener {
    private var modeChangeRequestedAt: Long? = null
    private var restoreKioskAfterModeChange = false
    val controller = HeadControlController(
        robot = object : HeadControlRobot {
            override fun snapshot(): HeadRobotSnapshot {
                if (!robot.isReady) return HeadRobotSnapshot()
                val position = robot.getPosition()
                return HeadRobotSnapshot(
                    ready = robot.isReady,
                    settingsAllowed = robot.checkSelfPermission(Permission.SETTINGS) == Permission.GRANTED,
                    angle = position.tiltAngle,
                    tracking = robot.trackUserOn,
                    detection = robot.detectionModeOn,
                    charging = robot.batteryData?.isCharging == true,
                    greetMode = robot.getMode() == Mode.GREET,
                )
            }

            override fun setPersonTracking(enabled: Boolean): Boolean {
                // Greet mode owns detection/tracking and ignores both SDK setters.
                // Never change Privacy mode as a side effect of these controls.
                if (robot.getMode() == Mode.GREET) {
                    val lastRequest = modeChangeRequestedAt
                    if (lastRequest == null || SystemClock.elapsedRealtime() - lastRequest >= 5_000L) {
                        modeChangeRequestedAt = SystemClock.elapsedRealtime()
                        restoreKioskAfterModeChange = restoreKioskAfterModeChange ||
                            (robot.isKioskModeOn() && robot.isSelectedKioskApp())
                        Log.i("TemiHeadControl", "Leaving Greet mode for requested head control")
                        robot.setMode(Mode.DEFAULT)
                    }
                    if (robot.getMode() == Mode.GREET) return false
                }
                modeChangeRequestedAt = null
                if (restoreKioskAfterModeChange) {
                    restoreKioskAfterModeChange = false
                    // Launcher 138 clears the selected home app when leaving Greet mode.
                    // Restore only this app's previously enabled Kiosk, using the normal system dialog.
                    if (!robot.isSelectedKioskApp() || !robot.isKioskModeOn()) robot.setKioskModeOn(true)
                }
                // Detection cannot be disabled while Track User remains enabled.
                Log.i("TemiHeadControl", "Tracking request=$enabled, mode=${robot.getMode()}, before=${robot.trackUserOn}")
                robot.trackUserOn = enabled
                // Enabling Track User already enables detection. Only explicitly disable it.
                if (!enabled) robot.detectionModeOn = false
                Log.i("TemiHeadControl", "Tracking readback=${robot.trackUserOn}, detection=${robot.detectionModeOn}")
                return true
            }

            override fun tiltTo(degrees: Int) {
                robot.tiltAngle(degrees, 0.25f)
            }
        },
        readSettings = settings::current,
        saveSettings = settings::save,
        nowMillis = SystemClock::elapsedRealtime,
        emergencyStopped = emergencyStopped,
    )
    private var polling: Job? = null

    fun start() {
        if (polling != null) return
        robot.addOnBeWithMeStatusChangedListener(this)
        robot.addOnGoToLocationStatusChangedListener(this)
        robot.addOnRobotLiftedListener(this)
        robot.addOnRobotDragStateChangedListener(this)
        polling = scope.launch {
            while (isActive) {
                controller.tick()
                delay(1_000L)
            }
        }
    }

    /** The screen is level enough for a front sensor mounted on it; unknown counts as not level. */
    fun screenLevel(): Boolean = runCatching {
        robot.isReady && abs(robot.getPosition().tiltAngle) <= FRONT_SONAR_AIM_TOLERANCE
    }.getOrDefault(false)

    fun beforeFollow() = controller.setPaused("따라가기 중", true)

    override fun onBeWithMeStatusChanged(status: String) {
        controller.setPaused("따라가기 중", status != OnBeWithMeStatusChangedListener.ABORT)
    }

    override fun onRobotLifted(isLifted: Boolean, reason: String) {
        controller.setPaused("로봇 들림", isLifted)
    }

    override fun onRobotDragStateChanged(isDragged: Boolean) {
        controller.setPaused("로봇 수동 이동 중", isDragged)
    }

    override fun onGoToLocationStatusChanged(
        location: String,
        status: String,
        descriptionId: Int,
        description: String,
    ) {
        if (status !in setOf(
                OnGoToLocationStatusChangedListener.START,
                OnGoToLocationStatusChangedListener.CALCULATING,
                OnGoToLocationStatusChangedListener.GOING,
                OnGoToLocationStatusChangedListener.REPOSING,
                OnGoToLocationStatusChangedListener.COMPLETE,
                OnGoToLocationStatusChangedListener.ABORT,
            )) return
        val active = status in setOf(
            OnGoToLocationStatusChangedListener.START,
            OnGoToLocationStatusChangedListener.CALCULATING,
            OnGoToLocationStatusChangedListener.GOING,
            OnGoToLocationStatusChangedListener.REPOSING,
        )
        if (active) controller.setPaused("따라가기 중", false)
        controller.setPaused(HEAD_PAUSE_HOME_BASE, active && location.equals("home base", ignoreCase = true))
        // Navigation and tilt can coexist only with Launcher 138 (19627+) and SDK 1.138.0.
        val version = robot.launcherVersion.substringBefore('-').toIntOrNull() ?: 0
        controller.setPaused("이동 중 (머리 제어 미지원 버전)", active && version < 19627)
    }
}
