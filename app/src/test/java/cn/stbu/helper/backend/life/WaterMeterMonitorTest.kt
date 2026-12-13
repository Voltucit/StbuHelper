package cn.stbu.helper.backend.life

import com.hualala.linyu.ble.MeterUse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WaterMeterMonitorTest {
    @Test fun aBillOrADisconnectAloneCannotCloseTheValve() {
        assertEquals(WaterOrderState.UNVERIFIED, WaterOrderState.resolve(MeterUse.UNVERIFIED, false, false, true))
        assertEquals(WaterOrderState.CONFLICT, WaterOrderState.resolve(MeterUse.IN_USE, false, true, false))
        assertEquals(WaterOrderState.PENDING_RECORD, WaterOrderState.resolve(MeterUse.PENDING_BILL, false, false, false))
        assertEquals(WaterOrderState.CLEARED, WaterOrderState.resolve(MeterUse.IDLE, false, false, false))
        assertEquals(WaterOrderState.UNSENT, WaterOrderState.resolve(MeterUse.IDLE, true, false, false))
    }

    @Test fun meterButtonOrAutomaticTimeoutIsVisibleWithoutAnAppStopCommand() = runBlocking {
        for (stopped in listOf(0, 3, 6)) {
            val monitor = WaterMeterMonitor()
            val readings = ArrayDeque(listOf(1, stopped))
            val stops = mutableListOf<Int>()
            suspend fun poll(now: Long) = monitor.poll(now, true, { error("already connected") },
                { readings.removeFirst() }, { stops.add(it) })
            assertEquals(1, poll(0))
            assertTrue(stops.isEmpty())
            assertEquals(stopped, poll(5_000))
            assertEquals(listOf(stopped), stops)
        }
    }

    @Test fun lostLinkNeedsANewMeterReadingBeforeReportingATimeoutStop() = runBlocking {
        val monitor = WaterMeterMonitor()
        var attempts = 0
        var reads = 0
        val stops = mutableListOf<Int>()
        suspend fun poll(now: Long) = monitor.poll(now, false, { ++attempts == 2 },
            { reads++; 0 }, { stops.add(it) })
        assertNull(poll(5_000))
        assertNull(poll(10_000))
        assertEquals(1, attempts)
        assertEquals(0, reads)
        assertTrue(stops.isEmpty())
        assertEquals(0, poll(65_000))
        assertEquals(listOf(0), stops)
    }

    @Test fun missingOrUnrecognizedReadingLeavesTheOrderUnconfirmed() = runBlocking {
        val monitor = WaterMeterMonitor()
        for (reading in listOf(null, 5, 1)) {
            monitor.poll(0, true, { error("already connected") }, { reading }, { fail("unconfirmed state") })
        }
    }
}
