package com.hualala.linyu.data

import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.api.bluetoothFailOrderSafe
import com.hualala.linyu.api.bluetoothRateOrderSafe
import com.hualala.linyu.api.bluetoothUploadDataSafe
import com.hualala.linyu.ble.BleConnectResult
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.ble.BleFrame
import com.hualala.linyu.ble.DeviceQueryState
import com.hualala.linyu.ble.MeterUse
import com.hualala.linyu.ble.MeterReadIssue
import android.os.SystemClock
import java.security.MessageDigest
import com.hualala.linyu.ble.RateWriteResult
import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.KlcxkjCrypto
import com.hualala.linyu.utils.KlcxkjSigner
import kotlinx.coroutines.CancellationException
import com.google.gson.JsonParseException
import org.json.JSONException
import java.io.IOException

/**
 * 蓝牙水表的**开阀 / 结算编排**。
 *
 * 对应 4G 表那条链路的 [ShowerController]——但两者差别很大：
 *
 * | | 4G 表（ShowerController） | 蓝牙表（本类） |
 * |---|---|---|
 * | 控制通道 | 云端下发 | **手机当网关**，BLE 直连 |
 * | 服务端角色 | 直接控制设备 | 只下发费率包、记账 |
 * | 断连后果 | 云端能兜 | **设备可能停在「开了但没记账」** |
 * | 设备清理 | 云端处理 | 服务端记账后写回，再读水表确认空闲 |
 *
 * ## 完整流程
 *
 * ```
 * 开阀：连接 → 查询状态 → 下费率(HTTP) → 写费率包(BLE 0x21) → 成功
 * 结算：关阀(0x22) → 采集(0x85) → 上传(HTTP) → 解密 → 写回(0x86)
 * ```
 *
 * ## ⚠️ 三个必须守住的点
 *
 * 1. **费率包必须来自服务端**——自己造一个写进设备，可能多扣钱或损坏设备
 * 2. **`randomNumber` 必须用设备给的**——它在状态帧里，本地生成的对不上
 * 3. 只有确认开阀指令未发送时才走 [reportFail]。关阀和上传结果不明时保留原订单核对。
 */
object BleShowerController {

    /** 一次蓝牙用水会话——开阀成功后拿到，结算时要用 */
    data class Session(
        val snCode: String,
        val mac: String,
        /** 设备状态帧里取到的协议版本 */
        val protocolType: String,
        /** 设备给的随机数 */
        val randomNumber: String,
        /** 服务端给的消费时间戳，**失败上报要用** */
        val consumeDate: String,
        val orderNo: String,
        val liquidOrderNo: String? = null
    )

    sealed interface OpenOutcome {
        /** 开阀成功（设备已确认） */
        data class Opened(val session: Session) : OpenOutcome

        /** 本次开启已停止，计费状态由本机记录单独跟踪。 */
        data class Failed(val message: String) : OpenOutcome

        /**
         * 没确认成功。
         * ⚠️ 费率包**可能已经写进去了**，不能当成失败让用户重试，
         * 也不能当成成功让用户以为能洗澡——要引导他核对设备状态。
         */
        data class Unconfirmed(val message: String) : OpenOutcome

        /**
         * 蓝牙连上了，但设备上**没有水控服务**——这台**不是**蓝牙表。
         *
         * 上层收到这个应当**撤销**「该 snCode 需要蓝牙」的标记：
         * 说明用户当初猜错了，以后再走云端流程就好。
         */
        data class NotBleDevice(val message: String) : OpenOutcome
    }

    sealed interface SettleOutcome {
        /** 服务端已记账；设备清理是否确认单独记录，绝不能因此上报订单失败。 */
        data class Uploaded(val rawUpMoney: Int?, val recordCleared: Boolean) : SettleOutcome

        /** 关阀成功，但尚未确认消费上传成功 */
        data class PartialSettlement(val message: String, val meterState: Int? = null) : SettleOutcome

        data object MissingCleanup : SettleOutcome
        data object RecordChanged : SettleOutcome
    }

    /** 上传接口把这些错误码也算成功（服务端历史遗留，不同学校口径不一） */
    private val UPLOAD_OK_CODES = setOf(0, 206, 209)

    data class SavedCleanup(val data: String, val recordHash: String)

    /**
     * 「签名错误，请更新版本」——服务端认为上传的数据与签名对不上。
     * 定案根因是 xfData 大小写不一致（签名小写、上传字段大写），已在两处统一
     * lowercase；保留此码做兜底识别，避免用户盲目重试。
     */
    private const val ERROR_SIGNATURE_REJECTED = 170

    /** 消费体重载的最小长度：官方 SDK 的基础记录是 42 字节（扩展记录 63 字节） */
    private const val CONSUMPTION_MIN_BYTES = 42

    /** 设备应答里的成功标记字节 */
    private const val ACK_OK = 0x80

    // ════════════════════════════════════════════
    //  开阀
    // ════════════════════════════════════════════

    /**
     * 开阀。
     *
     * @param device    设备信息（要 `macAddress` / `realMac`、`deviceId`、类型 id）
     * @param loginCode 会话密钥，签名用
     * @param telephone 手机号，签名用
     */
    suspend fun openValve(
        ble: BleController,
        device: DeviceInfo,
        loginCode: String,
        telephone: String
    ): OpenOutcome {
        // 签名已改为纯 Kotlin 实现（算法见 KlcxkjSigner），不再依赖 native 库，
        // 所以这里没有「加密库不可用」这条分支了。
        if (loginCode.isEmpty() || telephone.isEmpty()) {
            return OpenOutcome.Failed("登录信息不完整，请重新登录")
        }

        // realMac 优先：部分设备 macAddress 是虚拟的，连不上。
        //
        // ⚠️ 这里**故意去掉冒号**——服务端接口（`rateOrder` 的 `macAddress` 参数）
        // 要的是无冒号格式 `AABBCCDDEEFF`。
        // 而 BLE 侧 `getRemoteDevice()` 要的是**带冒号**的，那个转换在
        // [BleController.connect] 内部做（只有那一层知道系统的要求）。
        // 两边要求相反，别在这里"统一"成一种。
        val mac = device.macAddress
            .replace(":", "")
            .replace("-", "")
            .uppercase()
        if (mac.length != 12) {
            AppLogger.w("蓝牙开阀中止：MAC 长度不对（$mac）")
            return OpenOutcome.Failed("设备缺少有效的 MAC 地址，无法蓝牙连接")
        }

        // ⚠️ 连接用的地址**不等于**上面那个（服务端接口要的）地址，别把它俩"统一"成一个。
        //
        // | 用途 | 用哪个 | 实测值（projectId=71 某台） |
        // |---|---|---|
        // | 服务端接口的 `macAddress` | `mac` | `00:15:83:04:D3:00`（台账里的） |
        // | 蓝牙 `getRemoteDevice()` | `connectAddress` | `C0:15:83:04:D3:00`（空口广播地址） |
        //
        // 两者只差首字节最高两位，换算见 [MacFormat]。手机的蓝牙控制器只认扫描时看到的
        // 那个地址，拿台账 MAC 去连是**连不上**的——老代码只有一个 `mac` 变量同时喂两边，
        // 所以这类设备在"查得到设备"之后依然开不了阀。
        //
        // [Session.mac] 也必须存连接地址：断开后重连（`ble.connect(session.mac)`）用它。
        val connectAddress = device.realMac?.takeIf { it.isNotBlank() }
            ?: MacFormat.connectAddressFor(device.macAddress)

        // ① 连接
        AppLogger.i("蓝牙开阀：连接 $connectAddress")
        when (val cr = if (ble.readyLink(connectAddress) != null) BleConnectResult.Ready else ble.connect(connectAddress)) {
            is BleConnectResult.Ready -> Unit
            is BleConnectResult.NoService ->
                return OpenOutcome.NotBleDevice("这台设备不支持蓝牙控制")
            is BleConnectResult.Failed ->
                return OpenOutcome.Failed(cr.reason)
        }

        try {
            // ② 查询设备状态——protocolType 和 randomNumber 都必须用设备给的
            var link = ble.readyLink(connectAddress) ?: return OpenOutcome.Failed("蓝牙连接已中断")
            val st = ble.query() ?: run {
                if (link.readIssue !in setOf(MeterReadIssue.NO_REPLY, MeterReadIssue.LINK_LOST) ||
                    ble.connect(connectAddress) != BleConnectResult.Ready) return OpenOutcome.Failed("未读到有效水表状态，请靠近后重新读取")
                link = ble.readyLink(connectAddress) ?: return OpenOutcome.Failed("蓝牙连接已中断")
                ble.query() ?: return OpenOutcome.Failed("重连后仍未收到水表应答")
            }
            when (MeterUse.from(st)) {
                MeterUse.IDLE -> Unit
                MeterUse.IN_USE -> return OpenOutcome.Failed("设备正在使用中")
                MeterUse.PENDING_BILL -> return OpenOutcome.Failed("设备有上一笔消费记录，清理后才能开启")
                MeterUse.FAULT -> return OpenOutcome.Failed("水表报告设备故障")
                else -> return OpenOutcome.Failed("水表状态待核对，请重新读取")
            }

            // ③ 向服务端要费率包
            val signature = BleSignBuilder.signRateOrder(
                loginCode = loginCode,
                telephone = telephone,
                deviceId = device.deviceId.toString(),
                xfModel = XF_MODEL,
                randomNumber = st.randomNumber
            ) ?: return OpenOutcome.Failed("设备验证失败，请重新登录")

            val auth = NetworkModule.authFields()
            if (ble.readyLink(connectAddress) !== link || link.handshake.reading(SystemClock.elapsedRealtime()) != st) {
                return OpenOutcome.Failed("水表状态已变化，请重新读取后开启")
            }
            var rateMayHaveBeenSent = false
            val resp = try {
                NetworkModule.apiService.bluetoothRateOrderSafe(
                    deviceId = device.deviceId.toString(),
                    macAddress = mac,
                    macType = BleSignBuilder.macType(st.devType, st.a1),
                    bigTypeId = (device.bigTypeId ?: 0).toString(),
                    smallTypeId = (device.smallTypeId ?: 0).toString(),
                    protocolType = st.protocolType,
                    randomNumber = st.randomNumber.lowercase(),
                    xfModel = XF_MODEL,
                    signature = signature,
                    auth = auth,
                    beforeWrite = {
                        NetworkModule.beginRateRequest()
                        rateMayHaveBeenSent = true
                    }
                )
            } catch (_: IOException) {
                return OpenOutcome.Failed(if (rateMayHaveBeenSent) "计费请求结果待核对，开启指令尚未发送。请查看官方订单。"
                    else "未连上趣智校园计费服务，计费请求尚未发送。网络恢复后可重试。")
            } catch (_: JSONException) {
                return OpenOutcome.Failed("趣智校园计费响应无法读取，开启指令尚未发送。请核对官方订单。")
            } catch (_: JsonParseException) {
                return OpenOutcome.Failed("趣智校园计费数据格式异常，开启指令尚未发送。请核对官方订单。")
            }
            val rate = resp.data
            if (!resp.success) {
                val message = resp.displayMessage ?: "趣智校园未完成计费请求"
                return OpenOutcome.Failed("$message。开启指令尚未发送，请先核对官方订单。")
            }
            if (rate == null) return OpenOutcome.Failed("趣智校园未返回计费详情，开启指令尚未发送。请先核对官方订单。")
            val downBytes = BleFrame.fromHex(rate.downData.orEmpty())

            val session = Session(
                snCode = device.snCode,
                mac = connectAddress,
                protocolType = st.protocolType,
                randomNumber = st.randomNumber,
                consumeDate = rate.consumeDate.orEmpty(),
                // 服务端不同学校口径下 orderNo 可能放在 liquidOrderNo 里（实测有学校
                // 两个都空）。存下来是为了对账/故障恢复时有凭据，空就空着，不强求。
                orderNo = rate.orderNo.orEmpty().ifBlank { rate.liquidOrderNo.orEmpty() },
                liquidOrderNo = rate.liquidOrderNo
            )

            try {
                NetworkModule.prepareSession(session)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return abortUnsent(session, "用水恢复记录未能保存，开启指令尚未发送")
            }
            if (downBytes == null || downBytes.isEmpty()) {
                return abortUnsent(session, "趣智校园返回的计费数据无效，开启指令尚未发送")
            }
            // A rate response is tied to the meter challenge from this GATT client.
            // Re-read if the server took longer than the lifetime of that observation.
            val stillIdle = ble.readyLink(connectAddress) === link &&
                (link.handshake.reading(SystemClock.elapsedRealtime()) ?: ble.query()) == st
            if (!stillIdle) return abortUnsent(session, "水表或本次握手已变化，开启指令尚未发送")
            try {
                NetworkModule.markValveWriteStarted(session)
            } catch (error: IllegalArgumentException) {
                return abortUnsent(session, error.message ?: "开启准备失败，开启指令尚未发送")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return abortUnsent(session, "用水恢复记录未能保存，开启指令尚未发送")
            }

            return when (ble.writeRate(link, st, downBytes)) {
                RateWriteResult.CONFIRMED -> {
                    OpenOutcome.Opened(session)
                }
                RateWriteResult.NOT_SENT -> abortUnsent(session, "蓝牙连接中断，开启指令尚未发送")
                RateWriteResult.UNCONFIRMED -> OpenOutcome.Unconfirmed("水表尚未确认开启结果，请检查是否出水，勿重复开启")
            }
        } finally {
            // 连接留给结算流程复用（关阀还要用），这里不断开。
            // 会话结束、或判定失败时由调用方 disconnect()。
        }
    }

    private suspend fun abortUnsent(session: Session, message: String): OpenOutcome.Failed {
        val detail = if (NetworkModule.resolveUnsentOrder(session)) "$message。已提交失败记录，请在趣智校园核对订单。"
        else "$message。趣智校园尚未确认订单状态，请先核对或处理该订单。"
        return OpenOutcome.Failed(detail)
    }

    // ════════════════════════════════════════════
    //  关阀 + 结算
    // ════════════════════════════════════════════

    /**
     * 补结算：设备已关阀（state=3/6）但有遗留未结算记录，采集并上传，清掉设备记录。
     *
     * 采集水表记录并提交官方接口。收到服务端清理数据后写回，再读状态确认空闲。
     *
     * @return 上传结果和设备清理结果分别记录；已记账的订单不能再上报失败。
     */
    private suspend fun settlePending(
        ble: BleController,
        st: DeviceQueryState,
        loginCode: String,
        telephone: String,
        recorded: Boolean,
        savedCleanup: SavedCleanup?,
        expectedRecordHash: String?,
        prepareUpload: (String) -> (() -> Unit)?,
        onRejected: () -> Unit,
        onRecorded: (SavedCleanup) -> Unit
    ): SettleOutcome {
        if (recorded && savedCleanup == null) {
            return SettleOutcome.MissingCleanup
        }
        val collectPayload = ble.collect()
        if (collectPayload == null || collectPayload.isEmpty()) {
            AppLogger.w("结算：采集消费数据失败")
            return SettleOutcome.PartialSettlement("未能读取消费数据")
        }
        // ⚠️ 设备回的不是账单就不能上传。
        // 官方 SDK 的消费体是 42 字节起步（长格式 63 字节），首字节 `0x80` 是成功标记。
        // 采集拿到错误应答（首字节非 0x80）或半截载荷时，若直接上传，服务端会把它当
        // 一条消费记录处理——轻则报错，重则记错账。宁可在本地拦下、提示重试。
        // 这里只做长度与标记校验，**不裁剪也不改写**载荷本身（原样作为 xfData 上传）。
        if (collectPayload.size < CONSUMPTION_MIN_BYTES ||
            collectPayload[0].toInt() and 0xFF != ACK_OK
        ) {
            AppLogger.w("结算：消费数据无效（${collectPayload.size}B，首字节 0x${String.format("%02X", collectPayload[0])}），放弃上传")
            return SettleOutcome.PartialSettlement("设备返回的消费数据无效，请靠近后重试")
        }
        val recordHash = BleFrame.toHex(MessageDigest.getInstance("SHA-256").digest(collectPayload))
        if ((expectedRecordHash != null && recordHash != expectedRecordHash) ||
            (savedCleanup != null && recordHash != savedCleanup.recordHash)) return SettleOutcome.RecordChanged
        if (recorded && savedCleanup != null) {
            return clearRecordedOrder(ble, savedCleanup.data, null)
        }
        val markSending = prepareUpload(recordHash)
            ?: return SettleOutcome.PartialSettlement("水表记录或本笔上传状态已变化，请核对官方账单。")
        val xfData = BleFrame.toHex(collectPayload).lowercase()
        val signature = BleSignBuilder.signUpload(loginCode, telephone, xfData)
            ?: return SettleOutcome.PartialSettlement("签名失败")
        val auth = NetworkModule.authFields()
        val resp = NetworkModule.apiService.bluetoothUploadDataSafe(
            protocolType = st.protocolType,
            randomNumber = st.randomNumber.lowercase(),
            xfData = xfData,
            signature = signature,
            auth = auth,
            beforeWrite = markSending
        )
        val accepted = resp.errorCode in UPLOAD_OK_CODES && (resp.success || resp.errorCode != 0)
        if (!accepted || resp.data == null) {
            if (resp.errorCode !in UPLOAD_OK_CODES) onRejected()
            // 170「签名错误」= 签名原文与上传字段不一致（已统一小写，若复现带日志反馈）。
            if (resp.errorCode == ERROR_SIGNATURE_REJECTED) {
                AppLogger.e("结算上传被拒（170）：签名与上传字段不一致，请带日志反馈", null)
                return SettleOutcome.PartialSettlement("结算签名校验未通过，请稍后重试")
            }
            AppLogger.w("结算上传失败（errorCode=${resp.errorCode}）：${resp.displayMessage ?: ""}")
            return SettleOutcome.PartialSettlement(resp.displayMessage ?: "上传失败")
        }
        val cleanup = SavedCleanup(resp.data.clData.orEmpty(), recordHash)
        onRecorded(cleanup)
        return clearRecordedOrder(ble, cleanup.data, resp.data.upMoney)
    }

    private suspend fun clearRecordedOrder(ble: BleController, clData: String, rawUpMoney: Int?): SettleOutcome {
        val plain = KlcxkjCrypto.decryptByAes(clData)
        val dataHex = plain?.substringAfter("-", "")?.takeIf { it.isNotBlank() }
        val backBytes = dataHex?.let { BleFrame.fromHex(it) }
        val cleared = BleSettlementCleanup.confirm(
            writeBack = {
                if (backBytes == null || backBytes.isEmpty()) {
                    AppLogger.w("结算写回数据无效（服务端已记账）")
                } else if (!ble.writeBack(backBytes)) {
                    AppLogger.w("结算写回应答未确认（服务端已记账）")
                }
            },
            readState = { ble.query(timeoutMs = 4_000)?.state }
        )
        return if (!cleared && (backBytes == null || backBytes.isEmpty())) SettleOutcome.MissingCleanup
            else SettleOutcome.Uploaded(rawUpMoney, cleared)
    }

    /** Only reconciles a stopped local order. Closing the valve is a separate user action. */
    suspend fun settleClosed(
        ble: BleController,
        session: Session,
        loginCode: String,
        telephone: String,
        recorded: Boolean,
        savedCleanup: SavedCleanup?,
        expectedRecordHash: String?,
        onObserved: (Int) -> Unit,
        prepareUpload: (String) -> (() -> Unit)?,
        onRejected: () -> Unit,
        onRecorded: (SavedCleanup) -> Unit
    ): SettleOutcome {
        // Meters can return the previous connection's consumption data directly after a close.
        // Subscribe on a fresh client and require its own pending-record status before collection.
        if (ble.connect(session.mac) != BleConnectResult.Ready) {
            return SettleOutcome.PartialSettlement("设备已停水，请靠近水表后核对结算。")
        }
        val reading = ble.query() ?: return SettleOutcome.PartialSettlement("未读到水表状态，请稍后核对结算。")
        return when (MeterUse.from(reading)) {
            MeterUse.IDLE, MeterUse.FAULT -> {
                onObserved(0)
                SettleOutcome.PartialSettlement("水表已停止用水。", meterState = 0)
            }
            MeterUse.PENDING_BILL -> {
                onObserved(reading.state)
                settlePending(ble, reading, loginCode, telephone, recorded, savedCleanup, expectedRecordHash,
                    prepareUpload, onRejected, onRecorded)
            }
            else -> SettleOutcome.PartialSettlement("水表尚未确认本笔待结算记录，请稍后核对。")
        }
    }

    /**
     * 上报失败订单（`order/upload/bluetooth/fail`）。
     *
     * 幂等性由服务端保证；本方法**不抛出**——上报失败只记日志，
     * 不能因此把已经关好的阀又"报成失败"。
     */
    internal suspend fun reportFail(loginCode: String, telephone: String, session: Session): Boolean {
        if (session.consumeDate.isBlank()) {
            AppLogger.w("跳过失败上报：没有 consumeDate（开阀时就没拿到）")
            return false
        }
        return try {
            val signature = BleSignBuilder.signFail(loginCode, telephone, session.consumeDate)
            if (signature == null) {
                AppLogger.w("失败上报签名失败")
                return false
            }
            val resp = NetworkModule.apiService.bluetoothFailOrderSafe(
                consumeDate = session.consumeDate,
                signature = signature,
                auth = NetworkModule.authFields()
            )
            AppLogger.i("失败上报${if (resp.success) "成功" else "被拒：${resp.displayMessage}"}")
            resp.success
        } catch (error: CancellationException) {
            throw error
        } catch (t: Exception) {
            AppLogger.e("失败上报异常", t)
            false
        }
    }

    /** 计费模式。蓝牙表这条链路沿用 0，与 4G 表一致 */
    private const val XF_MODEL = "0"
}

