package com.hualala.linyu.ble

/** A reading belongs to one GATT client and expires even if Android still reports a connection. */
internal class MeterHandshake {
    private data class Sample(val reading: DeviceQueryState, val time: Long)
    @Volatile private var sample: Sample? = null

    fun observe(reading: DeviceQueryState?, now: Long) {
        sample = reading?.let { Sample(it, now) }
    }

    fun invalidate() { sample = null }

    fun reading(now: Long): DeviceQueryState? = sample?.takeIf { now - it.time in 0L..10_000L }?.reading
}

internal enum class MeterUse {
    UNVERIFIED, IDLE, IN_USE, PENDING_BILL, FAULT, UNKNOWN;

    companion object {
        fun from(reading: DeviceQueryState?): MeterUse = fromCode(reading?.state, reading?.fault)

        fun fromCode(state: Int?, fault: Int? = null): MeterUse = when (state) {
            null -> UNVERIFIED
            0 -> if ((fault ?: 0) == 0) IDLE else FAULT
            1 -> IN_USE
            3, 6 -> PENDING_BILL
            else -> UNKNOWN
        }
    }
}

internal enum class MeterReadIssue { NO_REPLY, INVALID_FRAME, DEVICE_REJECTED, UNSUPPORTED_LAYOUT, LINK_LOST }

/** One bounded line decoder per GATT client. A command boundary discards any earlier partial reply. */
internal class MeterNotifications {
    private val buffer = ByteArray(2 * (255 + 5) + 2)
    private var size = 0
    private var overflow = false

    fun reset() {
        size = 0
        overflow = false
    }

    fun receive(bytes: ByteArray, onFrame: (Int, ByteArray) -> Unit): Boolean {
        var invalidFrame = false
        for (byte in bytes) {
            if (byte == BleFrame.WIRE_START.toByte()) {
                size = 0
                overflow = false
            }
            if (size == buffer.size) overflow = true
            if (!overflow) buffer[size++] = byte
            if (byte != BleFrame.WIRE_END.toByte()) continue
            val frame = if (overflow) null else BleFrame.parseWire(buffer.copyOf(size))
            size = 0
            overflow = false
            if (frame == null) invalidFrame = true
            else BleFrame.payloadOf(frame)?.let { onFrame(BleFrame.cmdOf(frame), it) }
        }
        return invalidFrame
    }
}
