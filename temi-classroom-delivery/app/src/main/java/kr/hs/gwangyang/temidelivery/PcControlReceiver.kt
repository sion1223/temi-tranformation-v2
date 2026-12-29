package kr.hs.gwangyang.temidelivery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.robotemi.sdk.Robot
import com.robotemi.sdk.TtsRequest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Laptop control over ADB (tools/temi-pc-control). The manifest guards this receiver with
 * android.permission.DUMP, which only the adb shell (and the system) holds, so other apps on
 * temi cannot drive the robot through it.
 *
 *   adb shell am broadcast -n kr.hs.gwangyang.temidelivery/.PcControlReceiver \
 *       -a kr.hs.gwangyang.temidelivery.PC_CONTROL --es cmd status
 *
 * Every call answers with one JSON object in the broadcast result data.
 * Driving is dead-man style: "drive" keeps temi moving for at most [MAX_DRIVE_MS] and the PC
 * has to resend it while the key is held; anything else stops it.
 */
class PcControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val reply = runCatching { handle(context, intent) }
            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName) }
        resultCode = if (reply.optBoolean("ok")) 1 else 0
        resultData = reply.toString()
    }

    private fun handle(context: Context, intent: Intent): JSONObject {
        val robot = Robot.getInstance()
        val container = (context.applicationContext as? TemiDeliveryApplication)?.container
        val cmd = intent.getStringExtra("cmd").orEmpty()
        val readOnly = cmd == "status" || cmd == "state"
        if (cmd != "drive" && !readOnly) Drive.cancel()
        when (cmd) {
            "status" -> return status(robot).also { json ->
                container?.pcCommandHandler?.let { app ->
                    runCatching { app("state", intent) }.onSuccess { json.put("app", it) }
                }
            }
            "stop" -> robot.stopMovement()
            "drive" -> {
                // Manual driving counts as someone using temi, so patrol does not start under it.
                container?.autoRoam?.onUserActivity()
                Drive.start(
                robot = robot,
                x = intent.getFloatExtra("x", 0f).coerceIn(-1f, 1f),
                y = intent.getFloatExtra("y", 0f).coerceIn(-1f, 1f),
                    durationMs = intent.getIntExtra("ms", 500).coerceIn(50, MAX_DRIVE_MS),
                )
            }
            "turn" -> robot.turnBy(
                degrees = intent.getIntExtra("deg", 30).coerceIn(-355, 355),
                speed = intent.getFloatExtra("speed", 0.5f).coerceIn(0.1f, 1f),
            )
            "tilt" -> robot.tiltAngle(
                degrees = intent.getIntExtra("deg", 0).coerceIn(MIN_TILT, MAX_TILT),
                speed = intent.getFloatExtra("speed", 0.5f).coerceIn(0.1f, 1f),
            )
            "goto" -> {
                val location = intent.getStringExtra("location")?.trim().orEmpty()
                require(location.isNotEmpty()) { "location 값이 없습니다." }
                val match = robot.locations.firstOrNull { it.equals(location, ignoreCase = true) }
                requireNotNull(match) { "저장된 위치가 아닙니다: $location" }
                robot.goTo(match)
            }
            "speak" -> {
                val text = intent.getStringExtra("text")?.trim().orEmpty()
                require(text.isNotEmpty() && text.length <= 300) { "말할 내용은 1~300자여야 합니다." }
                robot.speak(TtsRequest.create(text, false))
            }
            else -> {
                val app = container?.pcCommandHandler
                    ?: error("temi 앱 화면이 열려 있지 않습니다. '앱 실행'을 먼저 눌러 주세요.")
                return app(cmd, intent)
            }
        }
        return JSONObject().put("ok", true).put("cmd", cmd)
    }

    private fun status(robot: Robot): JSONObject {
        val json = JSONObject().put("ok", true).put("ready", robot.isReady)
        runCatching { robot.batteryData }.getOrNull()?.let {
            json.put("battery", it.level).put("charging", it.isCharging)
        }
        if (robot.isReady) {
            runCatching { robot.locations }.getOrNull()?.let { json.put("locations", JSONArray(it)) }
            runCatching { robot.getPosition() }.getOrNull()?.let {
                json.put("x", it.x.toDouble()).put("y", it.y.toDouble()).put("yaw", it.yaw.toDouble())
                    .put("tilt", it.tiltAngle)
            }
        }
        return json
    }

    /** Repeats skidJoy on the main thread until the deadline; cancel() stops it at once. */
    private object Drive {
        private val handler = Handler(Looper.getMainLooper())
        private var deadline = 0L
        private var x = 0f
        private var y = 0f
        private var robot: Robot? = null

        private val tick = object : Runnable {
            override fun run() {
                val r = robot ?: return
                if (SystemClock.uptimeMillis() >= deadline) {
                    r.stopMovement()
                    robot = null
                    return
                }
                r.skidJoy(x, y)
                handler.postDelayed(this, TICK_MS)
            }
        }

        fun start(robot: Robot, x: Float, y: Float, durationMs: Int) {
            this.x = x
            this.y = y
            deadline = SystemClock.uptimeMillis() + durationMs
            val wasRunning = this.robot != null
            this.robot = robot
            if (!wasRunning) handler.post(tick)
        }

        fun cancel() {
            handler.removeCallbacks(tick)
            robot = null
        }
    }

    companion object {
        const val ACTION = "kr.hs.gwangyang.temidelivery.PC_CONTROL"
        private const val MAX_DRIVE_MS = 1_500
        private const val TICK_MS = 60L
        private const val MIN_TILT = -25
        private const val MAX_TILT = 55
    }
}
