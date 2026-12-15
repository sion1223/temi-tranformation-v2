package kr.hs.gwangyang.temidelivery.basket

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

/** The basket-relevant part of one delivery stop. */
data class BasketMissionStop(
    val stopId: String,
    val expectedQuantity: Int,
    val expectedWeightGrams: Int? = null,
    val weightToleranceGrams: Int? = null,
) {
    init {
        require(stopId.isNotBlank()) { "stopId가 비어 있습니다." }
        require(expectedQuantity > 0) { "expectedQuantity는 1 이상이어야 합니다." }
    }
}

/**
 * Owns the ordered STATUS -> PREPARE -> UNLOCK -> LOCK protocol for one delivery.
 *
 * Callers only advance a delivery stop after this controller confirms the matching
 * physical action. The mutex also prevents two screen taps from sending overlapping
 * servo commands.
 */
class BasketMissionController(
    private val gateway: BasketGateway,
    private val missionIdFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val mutex = Mutex()

    @Volatile
    private var session: Session? = null

    val hasActiveMission: Boolean
        get() = session != null

    val activeStopId: String?
        get() = session?.stop?.stopId

    val isCurrentStopUnlocked: Boolean
        get() = session?.unlocked == true

    /** Verifies authenticated STATUS first, then prepares the first stop. */
    suspend fun prepare(firstStop: BasketMissionStop): Result<Unit> = captureLocked {
        check(session == null) { "이미 진행 중인 바구니 배부 작업이 있습니다." }
        gateway.refresh().getOrThrow()

        val missionId = missionIdFactory().trim()
        require(missionId.isNotEmpty() && missionId.length <= MAX_ID_LENGTH) {
            "생성된 missionId가 올바르지 않습니다."
        }
        gateway.prepareMission(firstStop.toMission(missionId)).getOrThrow()
        session = Session(missionId = missionId, stop = firstStop)
    }

    /** Refreshes STATUS at the destination and unlocks only the prepared stop. */
    suspend fun unlock(stop: BasketMissionStop, password: String): Result<Unit> = captureLocked {
        val active = requireCurrent(stop)
        if (active.unlocked) return@captureLocked

        if (active.unlockOutcomeUnknown) {
            val recovered = gateway.refresh().getOrThrow()
            if (recovered.lock != BasketLockState.UNLOCKED) {
                throw BasketSafetyException(
                    "이전 잠금 해제 결과를 확인할 수 없어 명령을 재전송하지 않습니다. 안전 잠금 후 배부를 다시 시작해 주세요.",
                )
            }
            session = active.copy(unlocked = true, unlockOutcomeUnknown = false)
            return@captureLocked
        }

        gateway.refresh().getOrThrow()
        val result = gateway.unlock(stop.toUnlockRequest(active.missionId, password))
        result.exceptionOrNull()?.let { cause ->
            if (cause.commandOutcomeMayBeUnknown()) {
                session = active.copy(unlockOutcomeUnknown = true)
            }
            throw cause
        }
        session = active.copy(unlocked = true)
    }

    /** Locks a collected stop and prepares the next stop before temi starts moving. */
    suspend fun completePickup(
        currentStop: BasketMissionStop,
        nextStop: BasketMissionStop?,
    ): Result<Unit> = captureLocked {
        val active = requireCurrent(currentStop)
        check(active.unlocked) { "바구니 잠금 해제가 확인되지 않아 수령 완료를 진행할 수 없습니다." }
        advance(active, currentStop, nextStop)
    }

    /** Safely clears a skipped prepared stop, whether or not it was unlocked. */
    suspend fun skipStop(
        currentStop: BasketMissionStop,
        nextStop: BasketMissionStop?,
    ): Result<Unit> = captureLocked {
        advance(requireCurrent(currentStop), currentStop, nextStop)
    }

    /** Requests a fail-closed state and clears the local session only after acknowledgement. */
    suspend fun safeState(reason: String): Result<Unit> = captureLocked {
        gateway.safeState(reason).getOrThrow()
        session = null
    }

    private suspend fun advance(
        initial: Session,
        currentStop: BasketMissionStop,
        nextStop: BasketMissionStop?,
    ) {
        var active = initial
        if (active.lockOutcomeUnknown) {
            val recovered = gateway.refresh().getOrThrow()
            if (recovered.lock != BasketLockState.LOCKED || recovered.door != BasketDoorState.CLOSED) {
                throw BasketSafetyException(
                    "이전 잠금 결과를 확인할 수 없어 명령을 재전송하지 않습니다. 문을 닫고 안전 잠금을 눌러 주세요.",
                )
            }
            active = active.copy(
                unlocked = false,
                lockConfirmed = true,
                lockOutcomeUnknown = false,
            )
            session = active
        }
        if (!active.lockConfirmed) {
            val result = gateway.lock(
                BasketLockRequest(
                    missionId = active.missionId,
                    stopId = currentStop.stopId,
                ),
            )
            result.exceptionOrNull()?.let { cause ->
                if (cause.commandOutcomeMayBeUnknown()) {
                    session = active.copy(lockOutcomeUnknown = true)
                }
                throw cause
            }
            active = active.copy(unlocked = false, lockConfirmed = true)
            session = active
        }

        if (nextStop == null) {
            session = null
            return
        }

        gateway.prepareMission(nextStop.toMission(active.missionId)).getOrThrow()
        session = Session(missionId = active.missionId, stop = nextStop)
    }

    private fun requireCurrent(stop: BasketMissionStop): Session {
        val active = checkNotNull(session) { "준비된 바구니 배부 작업이 없습니다." }
        check(active.stop == stop) { "현재 바구니 배부 지점과 요청한 지점이 일치하지 않습니다." }
        return active
    }

    private fun BasketMissionStop.toMission(missionId: String) = BasketMission(
        missionId = missionId,
        stopId = stopId,
        expectedQuantity = expectedQuantity,
        expectedWeightGrams = expectedWeightGrams,
        weightToleranceGrams = weightToleranceGrams,
    )

    private fun BasketMissionStop.toUnlockRequest(missionId: String, password: String) = BasketUnlockRequest(
        missionId = missionId,
        stopId = stopId,
        expectedQuantity = expectedQuantity,
        password = password,
        expectedWeightGrams = expectedWeightGrams,
        weightToleranceGrams = weightToleranceGrams,
    )

    private fun Throwable.commandOutcomeMayBeUnknown(): Boolean =
        this is IOException || this is BasketProtocolException

    private suspend inline fun captureLocked(crossinline block: suspend () -> Unit): Result<Unit> =
        mutex.withLock {
            try {
                block()
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cause: Throwable) {
                Result.failure(cause)
            }
        }

    private data class Session(
        val missionId: String,
        val stop: BasketMissionStop,
        val unlocked: Boolean = false,
        val lockConfirmed: Boolean = false,
        val unlockOutcomeUnknown: Boolean = false,
        val lockOutcomeUnknown: Boolean = false,
    )

    private companion object {
        const val MAX_ID_LENGTH = 64
    }
}
