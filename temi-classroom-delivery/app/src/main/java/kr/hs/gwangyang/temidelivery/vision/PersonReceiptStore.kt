package kr.hs.gwangyang.temidelivery.vision

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class PersonReceiptStore(context: Context) {
    private val preferences = context.getSharedPreferences("person_delivery_round", Context.MODE_PRIVATE)
    var loadFailed = false
        private set
    fun load(): List<PersonReceipt> = runCatching {
        val entries = JSONArray(preferences.getString("receipts", "[]"))
        (0 until entries.length()).map { index ->
            val entry = entries.getJSONObject(index)
            val appearance = entry.getJSONArray("appearance")
            PersonReceipt(entry.getString("stopId"), entry.getLong("trackId"), entry.getDouble("x").toFloat(),
                entry.getDouble("y").toFloat(), (0 until appearance.length()).map { appearance.getDouble(it).toFloat() })
        }
    }.getOrElse { loadFailed = true; emptyList() }
    fun save(receipts: List<PersonReceipt>) {
        val entries = JSONArray()
        receipts.forEach { receipt -> entries.put(JSONObject().put("stopId", receipt.stopId).put("trackId", receipt.trackId)
            .put("x", receipt.x).put("y", receipt.y).put("appearance", JSONArray(receipt.appearance))) }
        check(preferences.edit().putString("receipts", entries.toString()).commit()) { "수령 기록을 저장하지 못했습니다." }
    }
}
