package kr.hs.gwangyang.temidelivery.roam

import kr.hs.gwangyang.temidelivery.domain.DeliveryPhase

/** What the big status screen shows. One Apple system colour per mode. */
enum class RobotMode {
    IDLE,
    ROAMING,
    DELIVERING,
    LISTENING,
    CHARGING,
    STOPPED,
}

/** Most safety-relevant state wins: a stop beats everything, then a person talking, then work. */
fun robotModeOf(
    missionPhase: DeliveryPhase,
    listening: Boolean,
    roam: RoamPhase,
    charging: Boolean,
): RobotMode = when {
    missionPhase == DeliveryPhase.EMERGENCY_STOPPED || roam == RoamPhase.HALTED -> RobotMode.STOPPED
    listening -> RobotMode.LISTENING
    missionPhase.isMissionBusy() -> RobotMode.DELIVERING
    roam == RoamPhase.GOING_HOME || roam == RoamPhase.CHARGING -> RobotMode.CHARGING
    roam == RoamPhase.MOVING || roam == RoamPhase.DWELLING -> RobotMode.ROAMING
    charging -> RobotMode.CHARGING
    else -> RobotMode.IDLE
}

fun DeliveryPhase.isMissionBusy(): Boolean = this in BUSY_PHASES

private val BUSY_PHASES = setOf(
    DeliveryPhase.NAVIGATING,
    DeliveryPhase.WAITING_FOR_PICKUP,
    DeliveryPhase.RETURNING,
    DeliveryPhase.FAILED,
)
