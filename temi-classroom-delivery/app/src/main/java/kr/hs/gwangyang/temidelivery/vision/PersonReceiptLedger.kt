package kr.hs.gwangyang.temidelivery.vision

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

data class PersonReceipt(val stopId: String, val trackId: Long, val x: Float, val y: Float, val appearance: List<Float>)

/** One explicit delivery round. Similar appearance + location is a duplicate candidate, not an identity. */
class PersonReceiptLedger(
    initial: List<PersonReceipt> = emptyList(),
    private val save: (List<PersonReceipt>) -> Unit = {},
    loadFailed: Boolean = false,
) {
    private val receipts = initial.toMutableList()
    var needsReset: Boolean = loadFailed
        private set
    val count get() = receipts.size
    fun blocks(target: PersonDeliveryTarget): Boolean {
        if (needsReset) return true
        val x = target.origin.x + target.distanceMeters * cos(target.origin.yaw.toDouble())
        val y = target.origin.y + target.distanceMeters * sin(target.origin.yaw.toDouble())
        return receipts.any { receipt -> receipt.trackId == target.trackId ||
            (hypot(x - receipt.x, y - receipt.y) <= .65 &&
                appearanceDistance(receipt.appearance, target.appearance) <= .12f) }
    }
    fun record(target: PersonDeliveryTarget) {
        if (receipts.any { it.stopId == target.stopId }) return
        val receipt = PersonReceipt(target.stopId, target.trackId,
            (target.origin.x + target.distanceMeters * cos(target.origin.yaw.toDouble())).toFloat(),
            (target.origin.y + target.distanceMeters * sin(target.origin.yaw.toDouble())).toFloat(), target.appearance)
        val updated = receipts + receipt
        save(updated)
        receipts.add(receipt)
    }
    fun newRound() { save(emptyList()); receipts.clear(); needsReset = false }
    fun snapshot(): List<PersonReceipt> = receipts.toList()
}

internal fun appearanceDistance(left: List<Float>, right: List<Float>): Float {
    if (left.size != 12 || right.size != 12 || (left + right).any { !it.isFinite() || it < 0f }) return 1f
    if (kotlin.math.abs(left.sum() - 1f) > .02f || kotlin.math.abs(right.sum() - 1f) > .02f) return 1f
    return left.zip(right).sumOf { kotlin.math.abs(it.first - it.second).toDouble() }.toFloat() / 2f
}
