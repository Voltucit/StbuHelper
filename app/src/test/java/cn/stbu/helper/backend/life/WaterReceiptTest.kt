package cn.stbu.helper.backend.life

import com.hualala.linyu.data.BleShowerController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WaterReceiptTest {
    private val order = BleShowerController.Session("meter", "C0:00:00:00:00:01", "", "0000", "2026-11-23", "order-a", "liquid-a")

    @Test fun findsTheCurrentOrdersReturnedBillEvenWhenItsTotalIsZero() {
        val wrong = JSONObject().put("orderNo", "order-b").put("consumeMoney", 9)
        val bill = JSONObject().put("liquidOrderNo", "liquid-a").put("consumeMoney", "0.00")
            .put("uploadDate", "2026-11-23 11:05:00").put("consumeDate", "2026-11-23 11:00:00")
        val rows = JSONArray().put(wrong).put(JSONObject().put("consumeBillDTO", bill))
        assertEquals(WaterReceipt.Bill("liquid-a", "0.00", "2026-11-23 11:00:00"), WaterReceipt.findBill(order, rows))
    }

    @Test fun ignoresPreauthorizationsOtherOrdersAndRefunds() {
        val pending = JSONObject().put("orderNo", "order-a").put("consumeMoney", 0).put("uploadDate", "0")
        val other = JSONObject().put("orderNo", "order-b").put("consumeMoney", 1)
        val refund = JSONObject().put("orderNo", "order-a").put("consumeMoney", -1)
        val rows = JSONArray().put(pending).put(refund).put(JSONObject().put("orderNo", "order-a").put("consumeBillDTO", other))
        assertNull(WaterReceipt.findBill(order, rows))
        assertNull(WaterReceipt.findBill(order.copy(orderNo = "", liquidOrderNo = null), rows))
    }

    @Test fun lateBillsSurviveReadingTheEndedReceiptAndStartingAnotherShower() {
        val state = JSONObject()
        val ended = WaterReceipt.create(order, JSONObject(), true).put("settlementConfirmed", false)
        val id = ended.getString("id")
        WaterReceipt.trackFinished(state, order, ended)
        WaterReceipt.enqueue(state, ended)
        WaterReceipt.acknowledge(state, id)
        WaterReceipt.enqueue(state, JSONObject().put("id", "second"))
        assertTrue(WaterReceipt.pendingMonths(state, "2026-12").containsAll(listOf("2026-11", "2026-12")))
        val rows = JSONArray().put(JSONObject().put("orderNo", "order-a").put("consumeMoney", "1.23"))
        assertTrue(WaterReceipt.reconcileFinished(state, rows))
        assertFalse(WaterReceipt.reconcileFinished(state, rows))
        assertEquals("second", state.getJSONObject("pendingReceipt").getString("id"))
        WaterReceipt.acknowledge(state, "second")
        assertEquals("1.23", state.getJSONObject("pendingReceipt").getString("money"))
        assertFalse(state.has("awaitingBills"))
    }

    @Test fun olderSavedOrdersCanMatchAnOfficialBillWithoutAnUploadTimeField() {
        val row = JSONObject().put("orderNo", "order-a").put("consumeMoney", "1.20")
        assertEquals("1.20", WaterReceipt.findBill(order.copy(liquidOrderNo = null), JSONArray().put(row))?.money)
    }
}
