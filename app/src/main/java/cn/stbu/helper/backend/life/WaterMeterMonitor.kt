package cn.stbu.helper.backend.life

import com.hualala.linyu.ble.MeterUse

/** Physical state of the current local order. A posted bill alone cannot establish valve position. */
internal enum class WaterOrderState {
    UNSENT, UNVERIFIED, RUNNING, STOPPED, PENDING_RECORD, CLEARED, CONFLICT;

    companion object {
        fun resolve(meter: MeterUse, unsent: Boolean, closed: Boolean, recorded: Boolean): WaterOrderState = when {
            unsent -> UNSENT
            meter == MeterUse.IDLE || meter == MeterUse.FAULT -> CLEARED
            meter == MeterUse.PENDING_BILL -> PENDING_RECORD
            meter == MeterUse.IN_USE -> if (closed || recorded) CONFLICT else RUNNING
            closed -> STOPPED
            else -> UNVERIFIED
        }
    }
}

/** 只读观察当前订单的水表，包括机器按键和超时停水。每笔订单使用独立的重连间隔。 */
internal class WaterMeterMonitor {
    private var retryAt = 0L

    suspend fun poll(
        now: Long,
        connected: Boolean,
        reconnect: suspend () -> Boolean,
        readState: suspend () -> Int?,
        onStopped: suspend (Int) -> Unit
    ): Int? {
        if (!connected) {
            if (now < retryAt) return null
            retryAt = now + 60_000
            if (!reconnect()) return null
        }
        val state = readState() ?: return null
        if (state == 0 || MeterUse.fromCode(state) == MeterUse.PENDING_BILL) onStopped(state)
        return state
    }
}
