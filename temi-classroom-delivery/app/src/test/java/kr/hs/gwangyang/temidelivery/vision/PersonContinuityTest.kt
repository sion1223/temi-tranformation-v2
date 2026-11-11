package kr.hs.gwangyang.temidelivery.vision

import kr.hs.gwangyang.temidelivery.domain.Destination
import kr.hs.gwangyang.temidelivery.domain.RobotPose
import org.junit.Assert.*
import org.junit.Test

class PersonContinuityTest {
    private val red = List(12) { if (it in listOf(3, 4, 8)) 1f / 3 else 0f }
    private val blue = List(12) { if (it in listOf(0, 4, 11)) 1f / 3 else 0f }
    private val box = PersonBox(.35f, .15f, .65f, .95f, .9f, red)
    private fun target(id: Long = 1, appearance: List<Float> = red, x: Float = 0f) = PersonDeliveryTarget(
        id, Destination.Coordinate(.5f, 0f, 999f, "대상", true), RobotPose(x, 0f, 0f, true), 1.6, 1000, appearance)

    @Test fun `appearance reconnects after occlusion but requires fresh stability`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        tracker.update(listOf(box), 300)
        tracker.update(listOf(box), 600)
        assertTrue(tracker.update(listOf(box), 1000).single().stable)
        assertTrue(tracker.update(emptyList(), 1500).isEmpty())
        val restored = tracker.update(listOf(box.copy(left = .37f, right = .67f)), 3000).single()
        assertEquals(first.id, restored.id)
        assertFalse(restored.stable)
        assertEquals(1, restored.observations)
    }
    @Test fun `different appearance and ambiguous people cannot inherit a lost identity`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        assertNotEquals(first.id, tracker.update(listOf(box.copy(appearance = blue)), 2000).single().id)
        val ambiguous = PersonTracker()
        val original = ambiguous.update(listOf(box), 0).single()
        val result = ambiguous.update(listOf(box, box.copy(left = .38f, right = .68f)), 300)
        assertTrue(result.none { it.id == original.id || it.stable })
    }
    @Test fun `motion prediction retains a moving track and expired tracks receive new ids`() {
        val tracker = PersonTracker()
        val first = tracker.update(listOf(box), 0).single()
        val shifted = box.copy(left = .43f, right = .73f)
        assertEquals(first.id, tracker.update(listOf(shifted), 300).single().id)
        assertEquals(first.id, tracker.update(listOf(box.copy(left = .51f, right = .81f)), 600).single().id)
        assertNotEquals(first.id, tracker.update(listOf(box), 7000).single().id)
    }
    @Test fun `receipt survives camera restart and restored ledger blocks reacquired duplicate`() {
        var saved = emptyList<PersonReceipt>()
        val ledger = PersonReceiptLedger(save = { saved = it })
        ledger.record(target())
        ledger.record(target())
        assertEquals(1, saved.size)
        assertTrue(ledger.blocks(target()))
        val restored = PersonReceiptLedger(saved)
        assertTrue(restored.blocks(target(id = 200)))
        assertFalse(restored.blocks(target(id = 201, appearance = blue)))
        assertFalse(restored.blocks(target(id = 202, x = 2f)))
        assertFalse(restored.blocks(target(id = 203, appearance = emptyList())))
    }
    @Test fun `only explicit new round clears receipts and failed persistence keeps old state`() {
        var saved = emptyList<PersonReceipt>()
        val ledger = PersonReceiptLedger(save = { saved = it })
        ledger.record(target())
        ledger.newRound()
        assertTrue(saved.isEmpty())
        assertFalse(ledger.blocks(target()))
        val failed = PersonReceiptLedger(listOf(PersonReceipt("previous", 1, 1.6f, 0f, red)), save = { error("disk unavailable") })
        assertThrows(IllegalStateException::class.java) { failed.newRound() }
        assertTrue(failed.blocks(target()))
    }
    @Test fun `unreadable receipts block delivery until an explicit new round`() {
        val ledger = PersonReceiptLedger(loadFailed = true)
        assertTrue(ledger.blocks(target()))
        ledger.newRound()
        assertFalse(ledger.blocks(target()))
    }
}
