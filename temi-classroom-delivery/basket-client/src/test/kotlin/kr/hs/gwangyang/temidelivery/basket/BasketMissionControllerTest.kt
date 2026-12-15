package kr.hs.gwangyang.temidelivery.basket

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class BasketMissionControllerTest {
    private val first = BasketMissionStop("group-1", expectedQuantity = 2)
    private val second = BasketMissionStop("group-2", expectedQuantity = 1)

    @Test
    fun `delivery follows prepare unlock lock and next prepare order`() = runBlocking {
        val gateway = FakeBasketGateway()
        val controller = BasketMissionController(gateway) { "mission-001" }

        assertTrue(controller.prepare(first).isSuccess)
        assertTrue(controller.unlock(first, "open-sesame").isSuccess)
        assertTrue(controller.completePickup(first, second).isSuccess)
        assertTrue(controller.unlock(second, "open-sesame").isSuccess)
        assertTrue(controller.completePickup(second, null).isSuccess)

        assertEquals(3, gateway.refreshCalls)
        assertEquals(
            listOf(
                BasketCommandType.PREPARE_MISSION,
                BasketCommandType.UNLOCK,
                BasketCommandType.LOCK,
                BasketCommandType.PREPARE_MISSION,
                BasketCommandType.UNLOCK,
                BasketCommandType.LOCK,
            ),
            gateway.commands.map(FakeBasketCommand::command),
        )
        assertFalse(controller.hasActiveMission)
    }

    @Test
    fun `repeated unlock does not move the servo twice`() = runBlocking {
        val gateway = FakeBasketGateway()
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()

        assertTrue(controller.unlock(first, "open-sesame").isSuccess)
        assertTrue(controller.unlock(first, "open-sesame").isSuccess)

        assertEquals(2, gateway.refreshCalls)
        assertEquals(
            listOf(BasketCommandType.PREPARE_MISSION, BasketCommandType.UNLOCK),
            gateway.commands.map(FakeBasketCommand::command),
        )
    }

    @Test
    fun `pickup cannot complete until unlock was acknowledged`() = runBlocking {
        val gateway = FakeBasketGateway()
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()

        val result = controller.completePickup(first, second)

        assertFalse(result.isSuccess)
        assertEquals(
            listOf(BasketCommandType.PREPARE_MISSION),
            gateway.commands.map(FakeBasketCommand::command),
        )
    }

    @Test
    fun `open door blocks lock and retry advances only after door closes`() = runBlocking {
        val gateway = FakeBasketGateway()
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()
        controller.unlock(first, "open-sesame").getOrThrow()
        gateway.setDoor(BasketDoorState.OPEN)

        assertFalse(controller.completePickup(first, second).isSuccess)
        assertEquals(first.stopId, controller.activeStopId)

        gateway.setDoor(BasketDoorState.CLOSED)
        assertTrue(controller.completePickup(first, second).isSuccess)
        assertEquals(second.stopId, controller.activeStopId)
    }

    @Test
    fun `skip locks current stop before preparing next stop`() = runBlocking {
        val gateway = FakeBasketGateway()
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()

        assertTrue(controller.skipStop(first, second).isSuccess)

        assertEquals(
            listOf(
                BasketCommandType.PREPARE_MISSION,
                BasketCommandType.LOCK,
                BasketCommandType.PREPARE_MISSION,
            ),
            gateway.commands.map(FakeBasketCommand::command),
        )
        assertEquals(second.stopId, controller.activeStopId)
    }

    @Test
    fun `unsafe load state fails closed during preparation`() = runBlocking {
        val unsafe = BasketSnapshot.safeFake().copy(loadState = BasketLoadState.UNKNOWN)
        val gateway = FakeBasketGateway(unsafe)
        val controller = BasketMissionController(gateway) { "mission-001" }

        assertFalse(controller.prepare(first).isSuccess)
        assertFalse(controller.hasActiveMission)
    }

    @Test
    fun `lost unlock response is recovered by status without another unlock`() = runBlocking {
        val fake = FakeBasketGateway()
        val gateway = LostResponseGateway(fake, loseUnlockResponse = true)
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()

        assertFalse(controller.unlock(first, "open-sesame").isSuccess)
        assertTrue(controller.unlock(first, "open-sesame").isSuccess)

        assertTrue(controller.isCurrentStopUnlocked)
        assertEquals(
            1,
            fake.commands.count { it.command == BasketCommandType.UNLOCK },
        )
    }

    @Test
    fun `lost lock response is recovered before preparing next stop`() = runBlocking {
        val fake = FakeBasketGateway()
        val gateway = LostResponseGateway(fake, loseLockResponse = true)
        val controller = BasketMissionController(gateway) { "mission-001" }
        controller.prepare(first).getOrThrow()
        controller.unlock(first, "open-sesame").getOrThrow()

        assertFalse(controller.completePickup(first, second).isSuccess)
        assertTrue(controller.completePickup(first, second).isSuccess)

        assertEquals(second.stopId, controller.activeStopId)
        assertEquals(
            1,
            fake.commands.count { it.command == BasketCommandType.LOCK },
        )
    }

    private class LostResponseGateway(
        private val delegate: FakeBasketGateway,
        private val loseUnlockResponse: Boolean = false,
        private val loseLockResponse: Boolean = false,
    ) : BasketGateway by delegate {
        private var unlockResponseLost = false
        private var lockResponseLost = false

        override suspend fun unlock(request: BasketUnlockRequest): Result<Unit> {
            val result = delegate.unlock(request)
            if (result.isSuccess && loseUnlockResponse && !unlockResponseLost) {
                unlockResponseLost = true
                return Result.failure(IOException("unlock response lost"))
            }
            return result
        }

        override suspend fun lock(request: BasketLockRequest): Result<Unit> {
            val result = delegate.lock(request)
            if (result.isSuccess && loseLockResponse && !lockResponseLost) {
                lockResponseLost = true
                return Result.failure(IOException("lock response lost"))
            }
            return result
        }
    }
}
