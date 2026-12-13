package com.hualala.linyu.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MeterGattLinkTest {
    private val address = "C0:00:00:00:00:01"

    private fun subscribed(): MeterGattLink = MeterGattLink(address).apply {
        assertTrue(beginDiscovery())
        assertTrue(beginSubscription())
        finishSetup(BleConnectResult.Ready)
    }

    @Test fun readyRequiresServiceDiscoveryAndSubscription() {
        val link = MeterGattLink(address)
        link.finishSetup(BleConnectResult.Ready)
        assertFalse(link.setup.isCompleted)
        assertTrue(link.beginDiscovery())
        link.finishSetup(BleConnectResult.Ready)
        assertFalse(link.setup.isCompleted)
        assertTrue(link.beginSubscription())
        link.finishSetup(BleConnectResult.Ready)
        assertEquals(GattPhase.READY, link.phase)
    }

    @Test fun discoveryTimeoutStartsAfterTheConnectionCallback() = runBlocking {
        val link = MeterGattLink(address)
        val result = async(start = CoroutineStart.UNDISPATCHED) { link.awaitSetup(5_000, 0) }
        assertFalse(result.isCompleted)
        link.beginDiscovery()
        assertTrue((result.await() as BleConnectResult.Failed).reason.contains("订阅超时"))
        val missing = MeterGattLink(address)
        assertTrue((missing.awaitSetup(0, 5_000) as BleConnectResult.Failed).reason.contains("连接超时"))
        missing.confirmDisconnected()
        assertTrue((missing.awaitSetup(5_000, 5_000) as BleConnectResult.Failed).reason.contains("中断"))
    }

    @Test fun closingTheHandleWithoutEvidenceKeepsDisconnectionUnconfirmed() {
        val link = subscribed()
        assertTrue(link.beginDisconnect())
        assertEquals(GattPhase.DISCONNECTING, link.phase)
        link.releaseGatt()
        assertEquals(GattPhase.UNCONFIRMED, link.phase)
        assertFalse(link.disconnected.isCompleted)

        link.confirmDisconnected()
        link.finishSetup(BleConnectResult.Ready) // a late descriptor callback cannot revive this client
        assertEquals(GattPhase.DISCONNECTED, link.phase)
        assertTrue(link.disconnected.isCompleted)
    }

    @Test fun aLateDisconnectFromTheSameMeterDoesNotInterruptItsNewClient() {
        val old = subscribed()
        old.beginDisconnect()
        val next = subscribed()
        next.writeSignal = CompletableDeferred()

        old.confirmDisconnected()
        assertEquals(GattPhase.READY, next.phase)
        assertFalse(next.writeSignal!!.isCompleted)
        assertNull(old.beginExchange(BleController.CMD_QUERY))
        val query = next.beginExchange(BleController.CMD_QUERY)!!
        next.arm(query)
        val frame = BleFrame.cmdToWire(BleController.CMD_QUERY, byteArrayOf(1))
        old.receive(frame)
        assertFalse(query.reply.isCompleted)
        next.receive(frame)
        assertTrue(query.reply.isCompleted)
    }

    @Test fun unsolicitedEndIsAReadHintAndCannotAnswerAStatusQuery() {
        val link = subscribed()
        val query = link.beginExchange(BleController.CMD_QUERY)!!
        link.arm(query)
        val notice = BleFrame.cmdToWire(BleController.CMD_CLOSE, byteArrayOf(0x80.toByte()))
        val revision = link.readingRevision
        val oldIdle = DeviceQueryState("", "0000", 0, 0, 1)
        link.handshake.observe(oldIdle, 1)
        assertTrue(link.receive(notice))
        assertNull(link.observe(oldIdle, revision))
        assertFalse(link.consumeIdle(oldIdle, 2))
        assertFalse(link.receive(notice))
        assertFalse(query.reply.isCompleted)
        assertTrue(link.takeStatusHint())
        assertFalse(link.takeStatusHint())
    }

    @Test fun anUnsolicitedCodeCanBeReportedWithoutAnsweringAnOutstandingRequest() {
        val link = subscribed()
        val query = link.beginExchange(BleController.CMD_QUERY)!!
        link.arm(query)
        val codes = mutableListOf<Int>()
        assertFalse(link.receive(BleFrame.cmdToWire(127, byteArrayOf(1))) { codes.add(it) })
        assertEquals(listOf(127), codes)
        assertFalse(query.reply.isCompleted)
        assertFalse(link.takeStatusHint())
    }

    @Test fun anUnexpectedDropWakesPendingIoAndRejectsLateSetup() {
        val link = subscribed()
        val outstanding = link.beginExchange(BleController.CMD_QUERY)!!
        val write = CompletableDeferred<Boolean>()
        link.writeSignal = write
        link.confirmDisconnected()
        link.finishSetup(BleConnectResult.Ready)
        assertTrue(link.setup.isCompleted)
        assertTrue(write.isCompleted)
        assertTrue(outstanding.reply.isCompleted)
        assertNull(link.beginExchange(BleController.CMD_QUERY))
        assertEquals(GattPhase.DISCONNECTED, link.phase)
    }
}
