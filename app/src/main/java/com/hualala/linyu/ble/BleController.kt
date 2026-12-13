package com.hualala.linyu.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.hualala.linyu.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import android.os.SystemClock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** 连接结果。**必须区分「连上了但不是水控设备」**——见 [NoService] */
sealed interface BleConnectResult {
    /** 已就绪，可以发命令 */
    data object Ready : BleConnectResult

    /**
     * 连上了，但设备上**没有 FF00/FF01/FF02 服务**。
     *
     * 这只有一个解释：**它根本不是水控设备**（不是蓝牙表）。
     * 上层据此可以**自动撤销**「这台需要蓝牙」的标记，避免以后每次白试。
     *
     * ⚠️ 和普通的连接失败（超时 / 连不上）**不是一回事**：
     * 那种情况设备可能确实是蓝牙表，只是走远了或正忙，标记要保留。
     */
    data object NoService : BleConnectResult

    /** 连接失败（找不到设备、超时、系统异常等） */
    data class Failed(val reason: String) : BleConnectResult
}

enum class RateWriteResult { NOT_SENT, CONFIRMED, UNCONFIRMED }

internal enum class GattPhase { CONNECTING, DISCOVERING, SUBSCRIBING, READY, DISCONNECTING, DISCONNECTED, UNCONFIRMED }

internal data class MeterObservation(val mac: String, val phase: GattPhase, val reading: DeviceQueryState?, val issue: MeterReadIssue?)

/** Each connectGatt call owns its callbacks, replies and disconnect confirmation. */
@SuppressLint("MissingPermission")
internal class MeterGattLink(val mac: String) {
    @Volatile var phase = GattPhase.CONNECTING
        private set
    val setup = CompletableDeferred<BleConnectResult>()
    private val connectionCallback = CompletableDeferred<Unit>()
    val disconnected = CompletableDeferred<Unit>()
    @Volatile var gatt: BluetoothGatt? = null
    @Volatile var writeChar: BluetoothGattCharacteristic? = null
    @Volatile var writeSignal: CompletableDeferred<Boolean>? = null
    val handshake = MeterHandshake()
    @Volatile var readIssue: MeterReadIssue? = null
    private var exchange: Exchange? = null
    private val notifications = MeterNotifications()
    private var needsStatusRead = false
    @Volatile var readingRevision = 0L
        private set

    class Exchange(val command: Int) {
        @Volatile var sawInvalidFrame = false
        val reply = CompletableDeferred<ByteArray?>()
        var armed = false
    }

    @Synchronized fun snapshot(now: Long): MeterObservation =
        MeterObservation(mac, phase, if (phase == GattPhase.READY) handshake.reading(now) else null, readIssue)

    @Synchronized fun beginDiscovery(): Boolean {
        if (phase != GattPhase.CONNECTING) return false
        phase = GattPhase.DISCOVERING
        connectionCallback.complete(Unit)
        return true
    }

    @Synchronized fun beginSubscription(): Boolean {
        if (phase != GattPhase.DISCOVERING) return false
        phase = GattPhase.SUBSCRIBING
        return true
    }

    @Synchronized fun finishSetup(result: BleConnectResult) {
        if (setup.isCompleted) return
        if (result == BleConnectResult.Ready) {
            if (phase != GattPhase.SUBSCRIBING) return
            phase = GattPhase.READY
        }
        setup.complete(result)
        connectionCallback.complete(Unit)
    }

    suspend fun awaitSetup(connectionMs: Long, subscriptionMs: Long): BleConnectResult {
        if (withTimeoutOrNull(connectionMs) { connectionCallback.await() } == null)
            return BleConnectResult.Failed("等待水表蓝牙连接超时，请靠近后重试")
        return withTimeoutOrNull(subscriptionMs) { setup.await() }
            ?: BleConnectResult.Failed("水控服务发现或通知订阅超时，请重新读取")
    }

    @Synchronized fun beginExchange(command: Int): Exchange? {
        if (phase != GattPhase.READY || exchange != null) return null
        return Exchange(command).also { exchange = it }
    }

    @Synchronized fun arm(request: Exchange) {
        if (exchange === request) {
            notifications.reset()
            request.armed = true
        }
    }

    @Synchronized fun receive(bytes: ByteArray, onUnsolicited: (Int) -> Unit = {}): Boolean {
        if (phase != GattPhase.READY) return false
        val pending = exchange
        var wakeReader = false
        val invalid = notifications.receive(bytes) frame@{ cmd, payload ->
            if (pending != null && pending.armed && pending.command == cmd) {
                pending.reply.complete(payload)
            } else {
                onUnsolicited(cmd)
                if (payload.firstOrNull() != 0x80.toByte() ||
                    (cmd != BleController.CMD_CLOSE && cmd != BleController.CMD_COLLECT)) return@frame
                // Unsolicited records have no local request identity. Only wake the status reader.
                if (!needsStatusRead) wakeReader = true
                needsStatusRead = true
                readingRevision++
                handshake.invalidate()
            }
        }
        if (invalid && pending?.armed == true) pending.sawInvalidFrame = true
        return wakeReader
    }

    @Synchronized fun takeStatusHint(): Boolean {
        val needed = needsStatusRead
        needsStatusRead = false
        return needed
    }

    @Synchronized fun endExchange(request: Exchange) {
        if (exchange === request) exchange = null
    }

    @Synchronized fun observe(reading: DeviceQueryState?, revision: Long): DeviceQueryState? {
        if (phase != GattPhase.READY || revision != readingRevision) return null
        handshake.observe(reading, SystemClock.elapsedRealtime())
        return reading
    }

    @Synchronized fun consumeIdle(expected: DeviceQueryState, now: Long): Boolean {
        val reading = handshake.reading(now)
        if (phase != GattPhase.READY || reading != expected || MeterUse.from(reading) != MeterUse.IDLE) return false
        handshake.invalidate()
        return true
    }

    @Synchronized fun beginDisconnect(): Boolean {
        if (phase == GattPhase.DISCONNECTED || phase == GattPhase.DISCONNECTING || phase == GattPhase.UNCONFIRMED) return false
        phase = GattPhase.DISCONNECTING
        endIo()
        return true
    }

    @Synchronized fun confirmDisconnected() {
        phase = GattPhase.DISCONNECTED
        endIo()
        releaseGatt()
        disconnected.complete(Unit)
    }

    @Synchronized fun releaseGatt() {
        if (phase == GattPhase.DISCONNECTING) phase = GattPhase.UNCONFIRMED
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
    }

    private fun endIo() {
        setup.complete(BleConnectResult.Failed("蓝牙连接已中断"))
        connectionCallback.complete(Unit)
        writeSignal?.complete(false)
        handshake.invalidate()
        exchange?.reply?.complete(null)
        exchange = null
    }
}

/**
 * 蓝牙水表的 GATT 连接管理。
 *
 * ## 与 `BluetoothScanner` 的分工
 *
 * `BluetoothScanner` 只负责**发现**设备（拿 MAC）；这个类负责**连接与控制**。
 * 两者互不依赖——已经有 MAC 时直接连即可，不需要再扫一遍。
 *
 * 每个 GATT 客户端独立处理订阅、分片和应答。业务读取同一客户端的有效状态后才可启动。
 *
 * ## 协议要点（详见 [BleFrame]）
 *
 * | 命令 | 用途 | 应答 |
 * |---|---|---|
 * | `0x23` | 查询状态 | payload ≥31B：`p[19]`=protocolType、`p[24..27]`=randomNumber、`p[28]`=state |
 * | `0x21` | 下发费率包 | `payload[0] == 0x80` 表示成功 |
 * | `0x22` | 关阀 | `payload[0] == 0x80` 表示成功 |
 * | `0x85` | 采集消费数据 | payload 即 xfData |
 * | `0x86` | 写回设备存储 | `payload[0] == 0x80` 表示成功 |
 *
 * ## ⚠️ 调用前必须已有蓝牙权限
 *
 * `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`（Android 12+）由上层负责申请，
 * 这里只做 `@SuppressLint` 不做检查——权限没给会在系统层抛 SecurityException。
 */
@SuppressLint("MissingPermission")
class BleController(private val context: Context, private val onStatusHint: () -> Unit = {}) {

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("0000FF00-0000-1000-8000-00805F9B34FB")
        val NOTIFY_UUID: UUID = UUID.fromString("0000FF01-0000-1000-8000-00805F9B34FB")
        val WRITE_UUID: UUID = UUID.fromString("0000FF02-0000-1000-8000-00805F9B34FB")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** 单次写入分片大小。BLE 默认 MTU 23，减去 3 字节头就是 20 */
        private const val CHUNK = 20

        /** 分片之间要留点时间，写太快设备会丢 */
        private const val CHUNK_GAP_MS = 20L

        const val CMD_QUERY = 0x23
        const val CMD_RATE = 0x21
        const val CMD_CLOSE = 0x22
        const val CMD_COLLECT = 0x85
        const val CMD_WRITE_BACK = 0x86

        /** 应答里表示「成功」的字节 */
        private const val ACK_OK = 0x80

        const val DEFAULT_TIMEOUT_MS = 8_000L
    }

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    @Volatile private var current: MeterGattLink? = null

    internal fun observedLink(): MeterGattLink? = current?.also { link ->
        if (link.phase == GattPhase.READY || link.phase == GattPhase.UNCONFIRMED) checkSystemDisconnect(link)
    }

    internal fun readyLink(mac: String): MeterGattLink? =
        observedLink()?.takeIf { it.mac == normalizeMac(mac) && it.phase == GattPhase.READY }

    private fun checkSystemDisconnect(link: MeterGattLink) {
        val state = try {
            val device = link.gatt?.device ?: adapter?.getRemoteDevice(link.mac) ?: return
            manager?.getConnectionState(device, BluetoothProfile.GATT)
        } catch (_: SecurityException) { null }
        if (state == BluetoothProfile.STATE_DISCONNECTED) link.confirmDisconnected()
    }

    // ════════════════════════════════════════════
    //  连接
    // ════════════════════════════════════════════

    /**
     * 把各种写法的 MAC 归一化成 `getRemoteDevice` 要求的格式。
     *
     * ## ⚠️ 这里踩过坑：两种格式要求是**相反**的
     *
     * - 服务端接口（`rateOrder` 的 `macAddress` 参数）要 **无冒号**：`AABBCCDDEEFF`
     * - `BluetoothAdapter.getRemoteDevice()` 要 **带冒号**：`C4:7F:0E:DD:D7:C0`
     *
     * 之前上层把冒号去掉后直接传进来，`getRemoteDevice` 抛异常，
     * 日志里就是「MAC 非法 AABBCCDDEEFF」——**12 位十六进制它不认**。
     *
     * 归一化放在这里做（而不是让每个调用方自己拼），是因为**只有这一层知道
     * `getRemoteDevice` 的要求**；上层只管传服务端给的那个值。
     *
     * @return 带冒号的大写 MAC；长度不对时返回 null
     */
    private fun normalizeMac(raw: String): String? {
        val plain = raw.replace(":", "").replace("-", "").uppercase()
        if (plain.length != 12 || !plain.all { it in "0123456789ABCDEF" }) return null
        return plain.chunked(2).joinToString(":")
    }

    /**
     * 连接到指定 MAC，并等到「服务发现 + 通知开启」全部就绪。
     *
     * @param mac 服务端给的 MAC（**可带冒号也可不带**，内部会归一化）
     *
     * ⚠️ 只有返回 [BleConnectResult.Ready] 才能发命令。刚 connected 就写，
     * 特征还没拿到，会静默失败（`writeCharacteristic` 返回 false，但很容易被忽略）。
     */
    suspend fun connect(mac: String, timeoutMs: Long = 20_000L): BleConnectResult {
        val a = adapter ?: return BleConnectResult.Failed("本机没有蓝牙适配器")
        if (!a.isEnabled) return BleConnectResult.Failed("蓝牙未开启")

        val normalized = normalizeMac(mac)
            ?: return BleConnectResult.Failed("设备地址无效").also {
                AppLogger.e("BLE 连接失败：MAC 格式不对（$mac）", null)
            }

        val device = try {
            a.getRemoteDevice(normalized)
        } catch (t: Throwable) {
            AppLogger.e("BLE 连接失败：$normalized", t)
            return BleConnectResult.Failed("设备地址无效")
        }

        // Android's device-wide GATT status may include another app. Release our old handle;
        // a fresh client must complete its own subscription and meter handshake.
        current?.let { disconnect(it) }
        val link = MeterGattLink(normalized)
        current = link
        WaterBleDiagnostics.event("connect", "requested")
        var ready = false
        return try {
            synchronized(link) {
                link.gatt = device.connectGatt(context, false, callback(link))
                if (link.gatt == null) link.confirmDisconnected()
            }
            val result = link.awaitSetup(timeoutMs, subscriptionMs = 12_000L)
            ready = result == BleConnectResult.Ready && link.phase == GattPhase.READY
            if (result == BleConnectResult.Ready && !ready) BleConnectResult.Failed("蓝牙连接已中断") else result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            AppLogger.e("BLE 连接异常", t)
            BleConnectResult.Failed("蓝牙连接异常")
        } finally {
            if (!ready) {
                WaterBleDiagnostics.event("connect", "failed")
                disconnect(link)
            }
        }
    }

    suspend fun disconnect(): Boolean = current?.let { disconnect(it) } ?: true

    suspend fun forgetDevice() {
        val link = current ?: return
        try { disconnect(link) } finally { if (current === link) current = null }
    }

    private suspend fun disconnect(link: MeterGattLink): Boolean {
        if (link.phase == GattPhase.DISCONNECTED) return true
        try {
            if (link.beginDisconnect()) {
                WaterBleDiagnostics.event("disconnect", "requested")
                runCatching { link.gatt?.disconnect() }
            }
            if (link.gatt != null) withTimeoutOrNull(2_500L) { link.disconnected.await() }
            if (!link.disconnected.isCompleted) checkSystemDisconnect(link)
            return link.disconnected.isCompleted.also {
                WaterBleDiagnostics.event("disconnect", if (it) "confirmed" else "unconfirmed")
            }
        } finally {
            link.releaseGatt()
        }
    }

    // ════════════════════════════════════════════
    //  收发
    // ════════════════════════════════════════════

    /**
     * 发一条命令并**等对应 cmd 的应答帧**。
     *
     * @return 应答 payload；超时或写入失败返回 null
     */
    private suspend fun sendAndAwait(
        cmd: Int,
        data: ByteArray = ByteArray(0),
        replyCmd: Int = cmd,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        onQueued: () -> Unit = {},
        link: MeterGattLink? = current
    ): ByteArray? {
        val request = link?.beginExchange(replyCmd) ?: run {
            WaterBleDiagnostics.command(cmd, "not_sent")
            return null
        }
        var queued = false
        var received = false
        try {
            if (!write(link, BleFrame.cmdToWire(cmd, data), {
                    queued = true
                    WaterBleDiagnostics.command(cmd, "queued")
                    onQueued()
                }, { link.arm(request) })) return null
            val payload = withTimeoutOrNull(timeoutMs) { request.reply.await() }
            received = payload != null
            if (payload != null) WaterBleDiagnostics.command(cmd,
                if (payload.firstOrNull() == ACK_OK.toByte()) "reply_ok" else "reply_rejected")
            return payload
        } finally {
            if (!received) WaterBleDiagnostics.command(cmd, when {
                !queued -> "not_sent"
                request.sawInvalidFrame -> "invalid_frame"
                link.phase != GattPhase.READY -> "link_lost"
                else -> "no_reply"
            })
            // The protocol has no transaction ID. A late notification or Android write callback
            // after a timeout must never satisfy a retry of the same command on this client.
            if (cmd == CMD_QUERY && !received) {
                link.readIssue = when {
                    request.sawInvalidFrame -> MeterReadIssue.INVALID_FRAME
                    link.phase != GattPhase.READY -> MeterReadIssue.LINK_LOST
                    else -> MeterReadIssue.NO_REPLY
                }
            }
            try {
                if (queued && !received && link.phase == GattPhase.READY) disconnect(link)
            } finally {
                link.endExchange(request)
            }
        }
    }

    /** 查询设备状态（`0x23`）。返回 null 表示无有效应答或不支持该载荷格式。 */
    suspend fun query(timeoutMs: Long = DEFAULT_TIMEOUT_MS): DeviceQueryState? {
        val link = current ?: return null
        val revision = link.readingRevision
        val reply = sendAndAwait(CMD_QUERY, DeviceQueryParser.requestData(), timeoutMs = timeoutMs, link = link)
        val reading = reply?.let(DeviceQueryParser::parse)
        if (reply != null) {
            link.readIssue = when {
                reply.firstOrNull() != ACK_OK.toByte() -> MeterReadIssue.DEVICE_REJECTED
                reading == null -> MeterReadIssue.UNSUPPORTED_LAYOUT
                else -> null
            }
        }
        val observed = if (current === link) link.observe(reading, revision) else null
        WaterBleDiagnostics.event("meter", MeterUse.from(observed).name.lowercase())
        return observed
    }

    /**
     * 下发费率包（`0x21`）。
     *
     * ⚠️ 这是**真正开阀**的一步。`downData` 必须来自服务端的 `rateOrder` 应答，
     * 不能自己造——写错可能多扣钱或损坏设备。
     *
     * @param downData 费率包原始字节（由服务端返回的 hex 串解码而来）
     */
    internal suspend fun writeRate(link: MeterGattLink, reading: DeviceQueryState, downData: ByteArray, timeoutMs: Long = DEFAULT_TIMEOUT_MS): RateWriteResult {
        if (current !== link || !link.consumeIdle(reading, SystemClock.elapsedRealtime())) return RateWriteResult.NOT_SENT
        var queued = false
        val reply = sendAndAwait(CMD_RATE, downData, timeoutMs = timeoutMs, onQueued = { queued = true }, link = link)
        return when {
            !queued -> RateWriteResult.NOT_SENT
            reply != null && reply.isNotEmpty() && (reply[0].toInt() and 0xFF) == ACK_OK -> {
                RateWriteResult.CONFIRMED
            }
            else -> RateWriteResult.UNCONFIRMED
        }
    }

    /** 关阀（`0x22`）。与官方 SDK 一致，传**一个零字节**而不是空载荷。 */
    suspend fun closeValve(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        current?.handshake?.invalidate()
        val p = sendAndAwait(CMD_CLOSE, data = byteArrayOf(0), timeoutMs = timeoutMs) ?: return false
        return p.isNotEmpty() && (p[0].toInt() and 0xFF) == ACK_OK
    }

    /**
     * 采集消费数据（`0x85`）。与官方 SDK 一致，传**一个零字节**而不是空载荷。
     *
     * @return payload 即上传用的 `xfData`（hex 前需要自己转）
     */
    suspend fun collect(timeoutMs: Long = DEFAULT_TIMEOUT_MS): ByteArray? =
        sendAndAwait(CMD_COLLECT, data = byteArrayOf(0), timeoutMs = timeoutMs)

    /** 把结算结果写回设备存储（`0x86`） */
    suspend fun writeBack(data: ByteArray, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val p = sendAndAwait(CMD_WRITE_BACK, data, timeoutMs = timeoutMs) ?: return false
        return p.isNotEmpty() && (p[0].toInt() and 0xFF) == ACK_OK
    }

    // ════════════════════════════════════════════
    //  写入（分片）
    // ════════════════════════════════════════════

    /**
     * 把线上帧分片写入。
     *
     * ⚠️ 必须**分片**且**逐片等回执**：BLE 单次写入上限是 MTU-3（默认 20 字节），
     * 一帧 HEX 文本动辄上百字节，一次性写只会失败；而连续写不等回执，
     * 设备侧会丢片。
     */
    private suspend fun write(link: MeterGattLink, wire: ByteArray, onQueued: () -> Unit, beforeLastChunk: () -> Unit): Boolean {
        val c = link.writeChar ?: return false
        val g = link.gatt ?: return false

        var offset = 0
        while (offset < wire.size) {
            val len = minOf(CHUNK, wire.size - offset)
            val chunk = wire.copyOfRange(offset, offset + len)
            val signal = CompletableDeferred<Boolean>()
            link.writeSignal = signal
            if (link.phase != GattPhase.READY) return false

            val accepted = try {
                if (offset + len == wire.size) beforeLastChunk()
                writeChunk(g, c, chunk)
            } catch (t: Throwable) {
                AppLogger.e("BLE 写入异常", t)
                // An exception alone does not establish that Android rejected the chunk before sending.
                if (offset == 0) onQueued()
                link.writeSignal = null
                return false
            }
            if (!accepted) {
                AppLogger.w("BLE 分片未被接受（offset=$offset）")
                link.writeSignal = null
                return false
            }
            if (offset == 0) onQueued()
            val ok = try {
                withTimeout(3_000L) { signal.await() }
            } catch (_: TimeoutCancellationException) {
                AppLogger.w("BLE 分片写入超时（offset=$offset）")
                link.writeSignal = null
                return false
            }
            link.writeSignal = null
            if (!ok) return false

            offset += len
            if (offset < wire.size) kotlinx.coroutines.delay(CHUNK_GAP_MS)
        }
        return true
    }

    /** 兼容各 API 版本的写入调用 */
    private fun writeChunk(
        g: BluetoothGatt,
        c: BluetoothGattCharacteristic,
        chunk: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        // ⚠️ Android 13+ 这个重载返回的是 BluetoothStatusCodes，**不是** BluetoothGatt.GATT_SUCCESS
        // （后者是旧 API 的返回值）。混用会被 Lint 判 WrongConstant；虽然两者数值恰好都是 0、
        // 实际比较能过，但语义不对，统一用 BluetoothStatusCodes。
        g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
            android.bluetooth.BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        c.value = chunk
        @Suppress("DEPRECATION")
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        g.writeCharacteristic(c)
    }

    // ════════════════════════════════════════════
    //  GATT 回调
    // ════════════════════════════════════════════

    private fun callback(link: MeterGattLink) = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (!link.beginDiscovery()) return
                    WaterBleDiagnostics.event("connect", if (status == BluetoothGatt.GATT_SUCCESS) "connected" else "failed")
                    val started = status == BluetoothGatt.GATT_SUCCESS && runCatching { g.discoverServices() }.getOrDefault(false)
                    if (!started) link.finishSetup(BleConnectResult.Failed("蓝牙服务发现失败"))
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    AppLogger.w("BLE 已断开（status=$status）")
                    WaterBleDiagnostics.event("disconnect", "callback")
                    link.confirmDisconnected()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (link.phase != GattPhase.DISCOVERING) return
            WaterBleDiagnostics.event("discovery", if (status == BluetoothGatt.GATT_SUCCESS) "discovered" else "failed")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLogger.w("BLE 服务发现失败 status=$status")
                link.finishSetup(BleConnectResult.Failed("蓝牙服务发现失败"))
                return
            }
            val svc = g.getService(SERVICE_UUID)
            val notify = svc?.getCharacteristic(NOTIFY_UUID)
            val write = svc?.getCharacteristic(WRITE_UUID)
            if (svc == null || notify == null || write == null) {
                // ⚠️ 这个分支很重要：设备连上了但没有水控服务 → **它根本不是水控表**。
                // 上层会据此撤销「这台需要蓝牙」的标记，免得以后每次都白试。
                AppLogger.w("BLE 未找到 FF00/FF01/FF02 特征——这台设备没有水控协议，不是蓝牙表")
                link.finishSetup(BleConnectResult.NoService)
                return
            }
            if (write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0) {
                link.finishSetup(BleConnectResult.Failed("水表特征不支持带应答写入"))
                return
            }
            val subscription = when {
                notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                notify.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> {
                    link.finishSetup(BleConnectResult.Failed("水表特征不支持状态通知"))
                    return
                }
            }
            if (!link.beginSubscription()) return
            WaterBleDiagnostics.event("subscribe", "requested")
            link.writeChar = write
            if (!runCatching { g.setCharacteristicNotification(notify, true) }.getOrDefault(false)) {
                link.finishSetup(BleConnectResult.Failed("手机未能订阅水表通知"))
                return
            }

            val cccd = notify.getDescriptor(CCCD_UUID)
            if (cccd == null) {
                AppLogger.w("BLE 未找到 CCCD 描述符")
                link.finishSetup(BleConnectResult.Failed("水表缺少蓝牙通知描述符"))
                return
            }
            val submitted = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, subscription) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = subscription
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }.getOrDefault(false)
            if (!submitted) {
                link.finishSetup(BleConnectResult.Failed("水表蓝牙通知开启失败"))
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid != CCCD_UUID || descriptor.characteristic.uuid != NOTIFY_UUID || descriptor.characteristic.service?.uuid != SERVICE_UUID) return
            val result = if (status == BluetoothGatt.GATT_SUCCESS) BleConnectResult.Ready
                else BleConnectResult.Failed("水表蓝牙通知开启失败")
            WaterBleDiagnostics.event("subscribe", if (result == BleConnectResult.Ready) "ready" else "failed")
            link.finishSetup(result)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic === link.writeChar && link.phase == GattPhase.READY) {
                link.writeSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            characteristic.value?.let { onCharacteristicChanged(g, characteristic, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (current !== link || characteristic.uuid != NOTIFY_UUID || characteristic.service?.uuid != SERVICE_UUID) return
            if (link.receive(value) { code -> WaterBleDiagnostics.command(code, "notification") }) onStatusHint()
        }
    }
}

