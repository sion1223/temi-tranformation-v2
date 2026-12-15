package kr.hs.gwangyang.temidelivery.basket

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

const val BASKET_PROTOCOL_VERSION = 1
const val MAX_UNLOCK_PASSWORD_LENGTH = 64

enum class BasketConnectionState {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    READY,
    STALE,
    ERROR,
}

enum class BasketDoorState {
    OPEN,
    CLOSED,
    UNKNOWN,
}

enum class BasketLockState {
    LOCKED,
    UNLOCKED,
    UNKNOWN,
}

enum class BasketSensorState {
    OK,
    OVERLOAD,
    UNBALANCED,
    SENSOR_FAULT,
    UNKNOWN,
}

enum class BasketLoadState {
    OK,
    OVERLOAD,
    UNBALANCED,
    SENSOR_FAULT,
    UNKNOWN,
}

enum class BasketCommandType {
    PREPARE_MISSION,
    UNLOCK,
    LOCK,
    SAFE_STATE,

    /** Opens the basket from the temi screen with the password, outside any delivery. */
    MANUAL_UNLOCK,

    /** Re-locks a manually opened basket; always allowed because it only releases the coil. */
    MANUAL_LOCK,
}

data class BasketSnapshot(
    val protocolVersion: Int,
    val deviceId: String,
    val firmwareVersion: String,
    val sequence: Long,
    val uptimeMs: Long,
    val door: BasketDoorState,
    val lock: BasketLockState,
    val sensor: BasketSensorState,
    val weightGrams: Int?,
    val loadState: BasketLoadState,
) {
    companion object {
        fun unknown(deviceId: String = "unknown") = BasketSnapshot(
            protocolVersion = BASKET_PROTOCOL_VERSION,
            deviceId = deviceId,
            firmwareVersion = "unknown",
            sequence = 0,
            uptimeMs = 0,
            door = BasketDoorState.UNKNOWN,
            lock = BasketLockState.UNKNOWN,
            sensor = BasketSensorState.UNKNOWN,
            weightGrams = null,
            loadState = BasketLoadState.UNKNOWN,
        )

        fun safeFake(deviceId: String = "fake-basket") = BasketSnapshot(
            protocolVersion = BASKET_PROTOCOL_VERSION,
            deviceId = deviceId,
            firmwareVersion = "fake",
            sequence = 0,
            uptimeMs = 0,
            door = BasketDoorState.CLOSED,
            lock = BasketLockState.LOCKED,
            sensor = BasketSensorState.OK,
            weightGrams = 0,
            loadState = BasketLoadState.OK,
        )
    }
}

data class BasketMission(
    val missionId: String,
    val stopId: String,
    val expectedQuantity: Int,
    val expectedWeightGrams: Int? = null,
    val weightToleranceGrams: Int? = null,
) {
    init {
        require(missionId.isNotBlank()) { "missionId가 비어 있습니다." }
        require(stopId.isNotBlank()) { "stopId가 비어 있습니다." }
        require(expectedQuantity > 0) { "expectedQuantity는 1 이상이어야 합니다." }
        require(expectedWeightGrams == null || expectedWeightGrams >= 0) {
            "expectedWeightGrams는 0 이상이어야 합니다."
        }
        require(weightToleranceGrams == null || weightToleranceGrams >= 0) {
            "weightToleranceGrams는 0 이상이어야 합니다."
        }
    }
}

data class BasketUnlockRequest(
    val missionId: String,
    val stopId: String,
    val expectedQuantity: Int,
    /** Typed by the person at the basket; verified by the firmware, never stored by the app. */
    val password: String,
    val expectedWeightGrams: Int? = null,
    val weightToleranceGrams: Int? = null,
) {
    init {
        require(missionId.isNotBlank()) { "missionId가 비어 있습니다." }
        require(stopId.isNotBlank()) { "stopId가 비어 있습니다." }
        require(expectedQuantity > 0) { "expectedQuantity는 1 이상이어야 합니다." }
        require(password.isNotEmpty() && password.length <= MAX_UNLOCK_PASSWORD_LENGTH) {
            "바구니 비밀번호를 입력해 주세요."
        }
    }

    // Keep the password out of logs and crash reports.
    override fun toString() =
        "BasketUnlockRequest(missionId=$missionId, stopId=$stopId, expectedQuantity=$expectedQuantity)"
}

data class BasketLockRequest(
    val missionId: String,
    val stopId: String,
) {
    init {
        require(missionId.isNotBlank()) { "missionId가 비어 있습니다." }
        require(stopId.isNotBlank()) { "stopId가 비어 있습니다." }
    }
}

sealed interface BasketEvent {
    data class StatusChanged(val status: BasketSnapshot) : BasketEvent

    data class ConnectionChanged(
        val state: BasketConnectionState,
        val message: String? = null,
    ) : BasketEvent

    data class CommandAcknowledged(
        val requestId: String,
        val command: BasketCommandType,
        val status: BasketSnapshot,
    ) : BasketEvent

    data class Error(
        val command: BasketCommandType?,
        val cause: Throwable,
    ) : BasketEvent
}

interface BasketGateway {
    val connectionState: StateFlow<BasketConnectionState>
    val status: StateFlow<BasketSnapshot>
    val events: Flow<BasketEvent>

    suspend fun refresh(): Result<BasketSnapshot>

    suspend fun prepareMission(mission: BasketMission): Result<Unit>

    suspend fun unlock(request: BasketUnlockRequest): Result<Unit>

    suspend fun lock(request: BasketLockRequest): Result<Unit>

    suspend fun safeState(reason: String): Result<Unit>

    /**
     * Opens the basket until [manualLock] (or the firmware's hold limit) without a prepared
     * delivery. [password] is verified by the firmware and never stored.
     */
    suspend fun manualUnlock(password: String): Result<Unit> =
        Result.failure(BasketDisabledException("이 바구니 연결은 수동 열기를 지원하지 않습니다."))

    suspend fun manualLock(): Result<Unit> =
        Result.failure(BasketDisabledException("이 바구니 연결은 수동 잠금을 지원하지 않습니다."))
}

open class BasketException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BasketProtocolException(message: String, cause: Throwable? = null) : BasketException(message, cause)

class BasketSafetyException(message: String, cause: Throwable? = null) : BasketException(message, cause)

class BasketDisabledException(message: String) : BasketException(message)

class BasketHttpException(
    val statusCode: Int,
    val errorCode: String,
    message: String,
) : BasketException(message)
