package kr.hs.gwangyang.temidelivery.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryPersonAdjustmentTest {
    private val personSpot = Destination.Coordinate(1.5f, 0.2f, 999f, "사람 #3 앞 배부 지점", requiresVisualConfirmation = true)

    @Test
    fun `arrival at a saved stop waits silently for the person check and blocks pickup`() {
        val machine = started()
        val arrival = machine.onNavigationEvent(complete("배부1"))

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, arrival.state.phase)
        assertTrue(arrival.state.personCheckPending)
        assertTrue(arrival.commands.isEmpty())
        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, machine.confirmPickup().state.phase)
        assertTrue(machine.state.personCheckPending)
    }

    @Test
    fun `no person found delivers at the saved stop`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))

        val finished = machine.finishPersonCheck()

        assertFalse(finished.state.personCheckPending)
        assertTrue(finished.commands.single() is RobotCommand.Speak)
        assertEquals(DeliveryPhase.NAVIGATING, machine.confirmPickup().state.phase)
    }

    @Test
    fun `person found moves once to the visual coordinate and then waits for pickup`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))

        val adjusting = machine.adjustToPerson(personSpot)
        assertEquals(DeliveryPhase.NAVIGATING, adjusting.state.phase)
        val move = adjusting.commands.filterIsInstance<RobotCommand.NavigateTo>().single()
        assertEquals(personSpot, move.destination)
        assertEquals(DeliverySpeed.VERY_SLOW, move.speed)

        val arrived = machine.onNavigationEvent(complete(""))
        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, arrived.state.phase)
        assertFalse(arrived.state.personCheckPending)
        assertNull(arrived.state.personAdjustment)
        assertTrue(arrived.commands.single() is RobotCommand.Speak)
        assertEquals(0, arrived.state.stopIndex)

        val next = machine.confirmPickup()
        assertEquals(1, next.state.stopIndex)
        assertEquals("배부2", (next.commands.filterIsInstance<RobotCommand.NavigateTo>().single().destination as Destination.SavedLocation).name)
    }

    @Test
    fun `losing the person stops and delivers where the robot is instead of failing the mission`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.adjustToPerson(personSpot)

        val cancelled = machine.cancelPersonAdjustment("사람을 놓쳤습니다.")

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, cancelled.state.phase)
        assertEquals(RobotCommand.StopMovement, cancelled.commands.first())
        assertNull(cancelled.state.personAdjustment)
        assertEquals(0, cancelled.state.stopIndex)
    }

    @Test
    fun `aborted adjustment navigation also falls back to pickup at the current position`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.adjustToPerson(personSpot)

        val aborted = machine.onNavigationEvent(NavigationEvent("", NavigationStatus.ABORT, 1, "장애물"))

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, aborted.state.phase)
        assertNull(aborted.state.failure)
    }

    @Test
    fun `adjustment is rejected without visual confirmation or outside the pending check`() {
        val machine = started()
        assertEquals(DeliveryPhase.NAVIGATING, machine.adjustToPerson(personSpot).state.phase)
        assertNull(machine.state.personAdjustment)

        machine.onNavigationEvent(complete("배부1"))
        val unconfirmed = personSpot.copy(requiresVisualConfirmation = false)
        assertTrue(machine.adjustToPerson(unconfirmed).commands.isEmpty())
        assertTrue(machine.state.personCheckPending)
    }

    @Test
    fun `routes without adjustToPerson keep the original arrival behavior`() {
        val machine = DeliveryStateMachine()
        machine.start(route(adjust = false), robotReady = true, savedLocations = listOf("배부1", "배부2", "교탁"))
        val arrival = machine.onNavigationEvent(complete("배부1"))

        assertFalse(arrival.state.personCheckPending)
        assertTrue(arrival.commands.single() is RobotCommand.Speak)
    }

    @Test
    fun `emergency stop during adjustment clears the person destination`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.adjustToPerson(personSpot)

        val stopped = machine.emergencyStop()

        assertEquals(DeliveryPhase.EMERGENCY_STOPPED, stopped.state.phase)
        assertNull(stopped.state.personAdjustment)
    }

    @Test
    fun `camera planned person stops also look for the person on arrival`() {
        val machine = DeliveryStateMachine()
        machine.start(personRoute(), robotReady = true, savedLocations = listOf("교탁"))

        val arrival = machine.onNavigationEvent(complete(""))

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, arrival.state.phase)
        assertTrue(arrival.state.personCheckPending)
        assertTrue(arrival.commands.isEmpty())
    }

    @Test
    fun `a far person gets bounded steps with a fresh check after each one`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))

        repeat(DeliveryStateMachine.MAX_PERSON_STEPS) { index ->
            val step = machine.stepTowardPerson(farStep)
            assertEquals(DeliveryPhase.NAVIGATING, step.state.phase)
            val move = step.commands.filterIsInstance<RobotCommand.NavigateTo>().single()
            assertEquals(farStep, move.destination)
            assertEquals(DeliverySpeed.VERY_SLOW, move.speed)

            val arrived = machine.onNavigationEvent(complete(""))
            assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, arrived.state.phase)
            assertTrue(arrived.state.personCheckPending)
            assertTrue(arrived.commands.isEmpty())
            assertNull(arrived.state.personStep)
            assertEquals(0, arrived.state.stopIndex)
            assertEquals(index + 1, arrived.state.personStepCount)
        }

        assertTrue(machine.stepTowardPerson(farStep).commands.isEmpty())
        assertTrue(machine.state.personCheckPending)
        assertEquals(DeliveryPhase.NAVIGATING, machine.adjustToPerson(personSpot).state.phase)
    }

    @Test
    fun `step count resets at the next stop`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.stepTowardPerson(farStep)
        machine.onNavigationEvent(complete(""))
        machine.finishPersonCheck()

        val next = machine.confirmPickup()

        assertEquals(1, next.state.stopIndex)
        assertEquals(0, next.state.personStepCount)
        assertNull(next.state.personStep)
    }

    @Test
    fun `step needs an estimated coordinate and the pending check`() {
        val machine = started()
        assertTrue(machine.stepTowardPerson(farStep).commands.isEmpty())

        machine.onNavigationEvent(complete("배부1"))
        assertTrue(machine.stepTowardPerson(personSpot).commands.isEmpty())
        assertTrue(machine.state.personCheckPending)
        assertNull(machine.state.personStep)
    }

    @Test
    fun `aborted step delivers where the robot stopped`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.stepTowardPerson(farStep)

        val aborted = machine.onNavigationEvent(NavigationEvent("", NavigationStatus.ABORT, 1, "장애물"))

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, aborted.state.phase)
        assertFalse(aborted.state.personCheckPending)
        assertNull(aborted.state.failure)
        assertNull(aborted.state.personStep)
        assertEquals(RobotCommand.StopMovement, aborted.commands.first())
        assertTrue(aborted.commands.last() is RobotCommand.Speak)
        assertEquals(1, machine.confirmPickup().state.stopIndex)
    }

    @Test
    fun `failed step command waits for pickup in place`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        val move = machine.stepTowardPerson(farStep).commands.single() as RobotCommand.NavigateTo

        val failed = machine.commandFailed(move, IllegalStateException("SDK 오류"))

        assertEquals(DeliveryPhase.WAITING_FOR_PICKUP, failed.state.phase)
        assertFalse(failed.state.personCheckPending)
        assertNull(failed.state.personStep)
    }

    @Test
    fun `emergency stop during a step clears it`() {
        val machine = started()
        machine.onNavigationEvent(complete("배부1"))
        machine.stepTowardPerson(farStep)

        val stopped = machine.emergencyStop()

        assertEquals(DeliveryPhase.EMERGENCY_STOPPED, stopped.state.phase)
        assertNull(stopped.state.personStep)
    }

    private val farStep = Destination.Coordinate(1.0f, 0f, 999f, "사람 #4 쪽으로 이동")

    private fun personRoute() = DeliveryRoute(
        name = "보이는 사람 순서 배부",
        stops = listOf(
            DeliveryStop("visible-person-1-1", Destination.Coordinate(2f, 1f, 0.3f, "사람 #1 쪽 배부 지점"), "사람 #1", "교재", 1),
        ),
        returnDestination = Destination.SavedLocation("교탁"),
        adjustToPerson = true,
    )

    private fun started() = DeliveryStateMachine().also {
        it.start(route(adjust = true), robotReady = true, savedLocations = listOf("배부1", "배부2", "교탁"))
    }

    private fun route(adjust: Boolean) = DeliveryRoute(
        name = "테스트 배부",
        stops = listOf(
            DeliveryStop("one", Destination.SavedLocation("배부1"), "1모둠", "교재", 1),
            DeliveryStop("two", Destination.SavedLocation("배부2"), "2모둠", "교재", 1),
        ),
        returnDestination = Destination.SavedLocation("교탁"),
        adjustToPerson = adjust,
    )

    private fun complete(location: String) = NavigationEvent(location, NavigationStatus.COMPLETE, 0, "")
}
