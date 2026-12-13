package cn.stbu.helper.backend.life

import com.hualala.linyu.data.BleShowerController
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.YearMonth
import java.time.ZoneId

/** Local record for acknowledging a settlement and deduplicating it after a retry. */
object WaterReceipt {
    /** Only fields from the official consumption bill; the BLE upload amount has a different, unverified unit. */
    data class Bill(val orderNo: String, val money: String?, val date: String?)

    private fun orderIds(vararg values: String?): Set<String> = values.filterNotNull()
        .map { it.trim() }.filterNot { it.isBlank() || it == "0" || it.equals("null", true) }.toSet()

    fun findBill(active: BleShowerController.Session, rows: JSONArray): Bill? =
        findBill(orderIds(active.orderNo, active.liquidOrderNo), rows)

    private fun findBill(ids: Set<String>, rows: JSONArray): Bill? {
        if (ids.isEmpty()) return null
        for (i in 0 until rows.length()) {
            val wrapper = rows.optJSONObject(i) ?: continue
            val row = wrapper.optJSONObject("consumeBillDTO") ?: wrapper
            val rowIds = listOfNotNull(row.text("orderNo"), row.text("liquidOrderNo"))
            val matched = rowIds.ifEmpty { listOfNotNull(wrapper.text("orderNo"), wrapper.text("liquidOrderNo")) }
                .firstOrNull { it in ids } ?: continue
            val money = row.text("consumeMoney")?.toBigDecimalOrNull()
            if (money != null && money.signum() < 0) continue
            if (row.has("uploadDate")) {
                if (!hasUploadDate(row)) continue
            } else if (money == null || money.signum() <= 0) continue
            return Bill(matched, money?.toPlainString(), row.text("consumeDate") ?: row.text("createTime"))
        }
        return null
    }

    fun hasUploadDate(row: JSONObject): Boolean {
        val stamp = row.text("uploadDate") ?: return false
        if ((stamp.length == 10 || stamp.length == 13) && stamp.all(Char::isDigit)) return epochMonth(stamp) != null
        val day = stamp.substringBefore(' ').substringBefore('T').replace('/', '-')
        val date = runCatching {
            if (day.matches(Regex("""20\d{6}(?:\d{6})?"""))) LocalDate.parse(day.take(8), DateTimeFormatter.BASIC_ISO_DATE)
            else LocalDate.parse(day)
        }.getOrNull() ?: return false
        return date.year in 2000..2099
    }

    private val zone = ZoneId.of("Asia/Shanghai")
    private val monthPrefix = Regex("""^(20\d{2})-?(0[1-9]|1[0-2])""")
    fun currentMonth(): String = YearMonth.now(zone).toString()

    fun monthOf(stamp: String?): String? {
        if (stamp == null) return null
        monthPrefix.find(stamp)?.destructured?.let { (year, month) -> return "$year-$month" }
        return epochMonth(stamp)
    }

    private fun epochMonth(stamp: String): String? {
        if (stamp.length != 10 && stamp.length != 13) return null
        val epoch = stamp.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val date = (if (stamp.length == 13) Instant.ofEpochMilli(epoch) else Instant.ofEpochSecond(epoch)).atZone(zone)
        return YearMonth.from(date).takeIf { it.year in 2000..2099 }?.toString()
    }

    fun applyBill(receipt: JSONObject, bill: Bill): JSONObject = receipt.put("settlementConfirmed", true)
        .put("billOrderNo", bill.orderNo).put("money", bill.money).put("date", bill.date)

    fun queued(state: JSONObject, id: String): JSONObject? {
        state.optJSONObject("pendingReceipt")?.takeIf { it.optString("id") == id }?.let { return it }
        val queue = state.optJSONArray("receiptQueue") ?: return null
        return (0 until queue.length()).mapNotNull(queue::optJSONObject).firstOrNull { it.optString("id") == id }
    }

    fun enqueue(state: JSONObject, receipt: JSONObject) {
        val id = receipt.getString("id")
        val first = state.optJSONObject("pendingReceipt")
        if (first == null || first.optString("id") == id) {
            state.put("pendingReceipt", receipt)
            return
        }
        val queue = state.optJSONArray("receiptQueue") ?: JSONArray().also { state.put("receiptQueue", it) }
        val index = (0 until queue.length()).firstOrNull { queue.optJSONObject(it)?.optString("id") == id }
        if (index == null) queue.put(receipt) else queue.put(index, receipt)
    }

    fun acknowledge(state: JSONObject, id: String) {
        val receipt = state.optJSONObject("pendingReceipt")
        require(receipt != null && receipt.optString("id") == id) { "用水记录已变化，请重新打开" }
        if (receipt.optBoolean("settlementConfirmed", true)) state.put("lastReceiptId", id)
        val queue = state.optJSONArray("receiptQueue")
        state.remove("pendingReceipt")
        if (queue != null && queue.length() > 0) state.put("pendingReceipt", queue.remove(0))
        if (queue == null || queue.length() == 0) state.remove("receiptQueue")
    }

    fun trackFinished(state: JSONObject, active: BleShowerController.Session, receipt: JSONObject) {
        if (receipt.has("billOrderNo") || orderIds(active.orderNo, active.liquidOrderNo).isEmpty()) return
        val pending = state.optJSONObject("awaitingBills") ?: JSONObject().also { state.put("awaitingBills", it) }
        pending.put(receipt.getString("id"), JSONObject().put("orderNo", active.orderNo).put("liquidOrderNo", active.liquidOrderNo)
            .put("startMonth", monthOf(active.consumeDate)).put("endMonth", currentMonth()).put("receipt", receipt))
    }

    private fun pending(state: JSONObject): List<JSONObject> {
        val records = state.optJSONObject("awaitingBills") ?: return emptyList()
        return records.keys().asSequence().mapNotNull(records::optJSONObject).toList()
    }

    fun pendingMonths(state: JSONObject, now: String = currentMonth()): List<String> {
        val months = mutableSetOf<String>()
        for (entry in pending(state)) {
            entry.text("startMonth")?.let(months::add)
            entry.text("endMonth")?.let { end ->
                months.add(end)
                val following = YearMonth.parse(end).plusMonths(1).toString()
                if (following <= now) months.add(following)
            }
            months.add(now)
        }
        return months.toList()
    }

    fun reconcileFinished(state: JSONObject, rows: JSONArray): Boolean {
        var changed = false
        for (entry in pending(state)) {
            val bill = findBill(orderIds(entry.text("orderNo"), entry.text("liquidOrderNo")), rows) ?: continue
            val receipt = entry.getJSONObject("receipt")
            val id = receipt.getString("id")
            if (!receipt.optBoolean("settlementConfirmed") || queued(state, id) != null) {
                enqueue(state, applyBill(receipt, bill))
            }
            state.getJSONObject("awaitingBills").remove(id)
            changed = true
        }
        if (state.optJSONObject("awaitingBills")?.length() == 0) state.remove("awaitingBills")
        return changed
    }

    private fun JSONObject.text(key: String) = optString(key).trim()
        .takeUnless { it.isEmpty() || it.equals("null", true) }

    fun id(active: BleShowerController.Session): String = MessageDigest.getInstance("SHA-256")
        .digest(listOf(active.mac, active.consumeDate, active.randomNumber, active.orderNo).joinToString("|").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    fun create(active: BleShowerController.Session, display: JSONObject, cleared: Boolean): JSONObject = JSONObject()
        .put("id", id(active))
        .put("deviceName", display.optString("name")).put("deviceType", display.optString("deviceType"))
        .put("deviceCleared", cleared)
}
