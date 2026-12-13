package cn.stbu.helper.backend.life

import cn.stbu.helper.backend.security.CredentialVault

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import com.google.gson.Gson
import com.hualala.linyu.ble.BleConnectResult
import com.hualala.linyu.ble.BleController
import com.hualala.linyu.ble.GattPhase
import com.hualala.linyu.ble.MeterGattLink
import com.hualala.linyu.ble.MeterObservation
import com.hualala.linyu.ble.MeterUse
import com.hualala.linyu.ble.WaterBleDiagnostics
import com.hualala.linyu.data.BleShowerController
import com.hualala.linyu.data.MacFormat
import com.hualala.linyu.model.DeviceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Direct official HTTPS API + LinYu BLE protocol. No third-party relay and no cached passwords. */
object QuzhiManager {
    private lateinit var context: Context
    private lateinit var vault: CredentialVault
    private lateinit var ble: BleController
    private val mutex = Mutex()
    private val waterChecks = Mutex()
    private val waterCheckScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var openingLink: MeterGattLink? = null
    private var checkedSession: BleShowerController.Session? = null
    private var nextMeterCheck = 0L
    private var meterMonitor = WaterMeterMonitor()
    private var nextSettlementCheck = 0L
    private var nextBillCheck = 0L
    private var billCheck: Job? = null
    private val devices = ConcurrentHashMap<String, DeviceInfo>()
    private val deviceDeposits = ConcurrentHashMap<String, String>()
    private const val BASE = "https://v3-api.china-qzxy.cn"
    @Volatile private var session: JSONObject? = null
    private var boundDevices = JSONArray()
    @Volatile var activeSession: BleShowerController.Session? = null
        private set
    val hasUnsentOrder: Boolean get() = activeSession != null && session?.optBoolean("activeUnsent") == true
    val hasPendingRate: Boolean get() = session?.optBoolean("ratePending") == true

    @Synchronized fun initialize(applicationContext: Context) {
        if (::context.isInitialized) return
        context = applicationContext.applicationContext
        vault = CredentialVault(context)
        ble = BleController(context) { waterCheckScope.launch { pollStatus() } }
        session = try { vault.readJson("quzhi") } catch (_: Exception) { null }
        loadBoundDevices()
        activeSession = session?.optJSONObject("active")?.let { Gson().fromJson(it.toString(), BleShowerController.Session::class.java) }
    }

    @Synchronized fun status(): JSONObject {
        val link = if (::ble.isInitialized && session != null) ble.observedLink()?.snapshot(SystemClock.elapsedRealtime()) else null
        val reading = link?.reading
        val meter = MeterUse.from(reading)
        return JSONObject().put("connected", session != null)
            .put("authExpired", session?.optBoolean("authExpired") == true)
            .put("active", activeSession?.displayStatus(link, meter) ?: JSONObject.NULL)
            .put("ratePending", hasPendingRate)
            .put("devices", JSONArray(boundDevices.toString()))
            .put("receipt", session?.optJSONObject("pendingReceipt")?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
            .put("bluetooth", link?.let {
                JSONObject().put("mac", it.mac).put("state", it.phase.name.lowercase())
                    .put("meter", meter.name.lowercase()).put("statusBytes", reading?.payloadSize)
                    .put("stateCode", reading?.state).put("faultCode", reading?.fault)
                    .put("readIssue", it.issue?.name?.lowercase())
                    .put("canStart", meter == MeterUse.IDLE && activeSession == null && !hasPendingRate && session?.optBoolean("authExpired") != true)
            } ?: JSONObject.NULL)
    }

    private fun readyFor(mac: String): Boolean = ble.readyLink(mac) != null

    fun pollStatus(): JSONObject {
        val state = session
        if (state != null && (activeSession != null || state.has("awaitingBills") || ble.observedLink()?.phase == GattPhase.READY)
            && waterChecks.tryLock()) {
            waterCheckScope.launch {
                try {
                    reconcileWater()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The next poll can retry a read or resume an interrupted settlement.
                } finally {
                    waterChecks.unlock()
                }
            }
        }
        return status()
    }

    private suspend fun reconcileWater() {
        val active = activeSession
        val now = SystemClock.elapsedRealtime()
        if (checkedSession !== active) {
            checkedSession = active
            nextMeterCheck = 0
            nextSettlementCheck = 0
            nextBillCheck = 0
            meterMonitor = WaterMeterMonitor()
        }
        checkBillWhenDue(now)
        if (!mutex.tryLock()) return
        try {
            if (activeSession !== active || hasUnsentOrder) return
            val hinted = ble.observedLink()?.takeStatusHint() == true
            if (now < nextMeterCheck && !hinted) return
            nextMeterCheck = now + 5_000
            if (active == null) {
                if (ble.observedLink()?.phase == GattPhase.READY &&
                    MeterUse.from(ble.query()) == MeterUse.PENDING_BILL) ble.disconnect()
                return
            }
            if (session?.optInt("activeMeterState", -1) == 0) {
                finishIdleWater(active)
                return
            }
            if (session?.has("activeReview") == true) return
            meterMonitor.poll(now, connected = readyFor(active.mac),
                reconnect = { ble.connect(active.mac) == BleConnectResult.Ready },
                readState = { ble.query()?.state },
                onStopped = { state ->
                    rememberStoppedMeter(active, state)
                    if (state == 0) {
                        finishIdleWater(active)
                    } else {
                        val review = reviewForPendingMeter(active)
                        if (review != null) releaseForReview(active, review)
                        else if (now >= nextSettlementCheck) {
                            nextSettlementCheck = now + 60_000
                            settleStoppedOrder(active)
                        }
                    }
                })
        } finally {
            mutex.unlock()
        }
    }

    @Synchronized private fun checkBillWhenDue(now: Long) {
        val current = session ?: return
        if (current.optBoolean("authExpired")) return
        if (now < nextBillCheck || billCheck?.isActive == true) return
        val months = WaterReceipt.pendingMonths(current).toMutableSet()
        val active = activeSession
        if (active != null && !hasUnsentOrder && !current.has("activeBill")
            && (!active.orderNo.isNullOrBlank() || !active.liquidOrderNo.isNullOrBlank())) {
            WaterReceipt.monthOf(active.consumeDate)?.let(months::add)
            months.add(WaterReceipt.currentMonth())
        }
        if (months.isEmpty()) return
        val account = authFields()
        nextBillCheck = now + if (active != null) 20_000 else 60_000
        billCheck = waterCheckScope.launch {
            for (month in months) {
                try {
                    requireCurrentAccount(account)
                    acceptBillRows(account, billRows(month, account))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep unmatched orders for the next monthly read.
                }
            }
        }
    }

    @Synchronized private fun acceptBillRows(account: Map<String, String>, rows: JSONArray) {
        requireCurrentAccount(account)
        val active = activeSession
        if (active != null && !hasUnsentOrder && session?.has("activeBill") == false) {
            WaterReceipt.findBill(active, rows)?.let { recordReceipt(active, cleared = false, bill = it) }
        }
        val current = checkNotNull(session)
        if (current.has("awaitingBills")) {
            val next = JSONObject(current.toString())
            if (WaterReceipt.reconcileFinished(next, rows)) {
                vault.saveJson("quzhi", next)
                session = next
                WaterBleDiagnostics.event("bill", "matched")
            }
        }
    }

    @Synchronized private fun rememberStoppedMeter(active: BleShowerController.Session, state: Int?) {
        val current = session ?: return
        if (activeSession !== active || (current.optBoolean("activeValveClosed") &&
                (state == null || current.optInt("activeMeterState", -1) == state))) return
        val next = JSONObject(current.toString()).put("activeValveClosed", true)
        if (state != null) next.put("activeMeterState", state)
        vault.saveJson("quzhi", next)
        session = next
    }

    private fun bindingsKey() = "quzhi.devices." + (session?.optString("userId") ?: throw IllegalArgumentException("请先连接趣智校园"))
    private fun loadBoundDevices() {
        boundDevices = if (session == null) JSONArray() else vault.readJson(bindingsKey())?.optJSONArray("devices") ?: JSONArray()
    }

    fun bindDevice(mac: String, kind: String): JSONObject {
        require(kind in setOf("shower", "drinking")) { "请选择洗澡或饮水" }
        val detail = device(mac)
        require(detail.optString("kind") != "drinking" || kind == "drinking") { "这是一台饮水设备，请在饮水区域绑定" }
        val address = MacFormat.normalize(mac) ?: throw IllegalArgumentException("设备地址无效")
        val next = JSONArray()
        for (i in 0 until boundDevices.length()) if (MacFormat.normalize(boundDevices.getJSONObject(i).optString("mac")) != address) next.put(boundDevices.getJSONObject(i))
        next.put(JSONObject().put("name", detail.getString("name")).put("mac", mac).put("kind", kind))
        vault.saveJson(bindingsKey(), JSONObject().put("devices", next))
        boundDevices = next
        return status()
    }

    suspend fun unbindDevice(mac: String): JSONObject = mutex.withLock {
        val address = MacFormat.normalize(mac) ?: throw IllegalArgumentException("设备地址无效")
        require(activeSession?.let { MacFormat.normalize(it.mac) == address } != true) { "请先结束这台设备并完成结算" }
        val next = JSONArray()
        for (i in 0 until boundDevices.length()) if (MacFormat.normalize(boundDevices.getJSONObject(i).optString("mac")) != address) next.put(boundDevices.getJSONObject(i))
        vault.saveJson(bindingsKey(), JSONObject().put("devices", next))
        if (ble.observedLink()?.let { MacFormat.normalize(it.mac) } == address) ble.forgetDevice()
        boundDevices = next
        status()
    }

    private fun boundDevice(address: String?): JSONObject? = (0 until boundDevices.length()).asSequence()
        .mapNotNull(boundDevices::optJSONObject).firstOrNull { MacFormat.normalize(it.optString("mac")) == address }

    private fun displayFor(mac: String): JSONObject {
        val address = MacFormat.normalize(mac)
        val info = devices.values.firstOrNull { MacFormat.normalize(it.realMac ?: it.macAddress) == address }
        val bound = boundDevice(address)
        val kind = bound?.optString("kind").orEmpty().ifBlank { if (info?.bigTypeId == 5) "drinking" else "unknown" }
        return JSONObject().put("name", info?.deviceName ?: bound?.optString("name").orEmpty())
            .put("deviceType", when (kind) { "shower" -> "洗澡"; "drinking" -> "饮水"; else -> "设备类型未提供" })
            .put("preDeductMoney", deviceDeposits[address.orEmpty()] ?: JSONObject.NULL)
    }

    private fun orderState(active: BleShowerController.Session, meter: MeterUse): WaterOrderState {
        val closed = session?.optBoolean("activeValveClosed") == true || session?.has("activeMeterState") == true
        return WaterOrderState.resolve(meter, hasUnsentOrder, closed, hasRecordedSettlement(active))
    }

    private fun BleShowerController.Session.displayStatus(link: MeterObservation?, meter: MeterUse): JSONObject {
        val display = session?.optJSONObject("activeDisplay") ?: displayFor(mac)
        val sameMeter = link != null && MacFormat.normalize(link.mac) == MacFormat.normalize(mac)
        val state = orderState(this, if (sameMeter) meter else MeterUse.UNVERIFIED)
        val current = checkNotNull(session)
        val recorded = hasRecordedSettlement(this)
        val manualRead = current.has("activeReview")
        val recovery = if (manualRead || state == WaterOrderState.PENDING_RECORD) pendingReview(current, recorded) else null
        return JSONObject().put("mac", mac).put("snCode", snCode).put("receiptId", receiptId(this)).put("phase", state.name.lowercase())
            .put("confirmed", state == WaterOrderState.RUNNING)
            .put("stopped", session?.has("activeMeterState") == true || session?.optBoolean("activeValveClosed") == true)
            .put("recorded", recorded).put("billMatched", current.has("activeBill")).put("recovery", recovery?.name?.lowercase())
            .put("manualRead", manualRead)
            .put("unsent", hasUnsentOrder)
            .put("deviceName", display.optString("name")).put("deviceType", display.optString("deviceType"))
            .put("preDeductMoney", display.opt("preDeductMoney") ?: JSONObject.NULL)
    }

    private fun receiptId(active: BleShowerController.Session): String =
        session?.optString("activeReceiptId")?.takeIf { it.isNotBlank() } ?: WaterReceipt.id(active)

    private fun recordReceipt(active: BleShowerController.Session, cleared: Boolean, settlementConfirmed: Boolean = true,
                              bill: WaterReceipt.Bill? = null, cleanup: BleShowerController.SavedCleanup? = null) = synchronized(this) {
        check(activeSession === active)
        val next = JSONObject(checkNotNull(session).toString())
        val id = receiptId(active)
        val receipt = next.optJSONObject("activeBill") ?: WaterReceipt.queued(next, id)
            ?: WaterReceipt.create(active, next.optJSONObject("activeDisplay") ?: displayFor(active.mac), cleared)
        receipt.put("id", id).put("deviceCleared", cleared).put("settlementConfirmed", settlementConfirmed)
        if (cleanup != null || next.has("activeCleanup")) receipt.put("uploadAccepted", true)
        if (bill != null) next.put("activeBill", WaterReceipt.applyBill(receipt, bill))
        if (next.optString("lastReceiptId") != id && !next.optBoolean("activeReceiptRead")) WaterReceipt.enqueue(next, receipt)
        if (cleared) {
            WaterReceipt.trackFinished(next, active, receipt)
            removeActiveFields(next)
        } else {
            next.put("activeRecorded", settlementConfirmed)
            if (settlementConfirmed) next.remove("activeUploadPending")
            if (cleanup != null) {
                next.put("activeCleanup", JSONObject().put("data", cleanup.data).put("recordHash", cleanup.recordHash))
                if (cleanup.data.isNotBlank()) next.remove("activeReview")
            }
        }
        vault.saveJson("quzhi", next)
        session = next
        if (bill != null) WaterBleDiagnostics.event("bill", "matched")
        if (cleanup != null) WaterBleDiagnostics.event("bill", "upload_accepted")
        if (cleared) WaterBleDiagnostics.event("order", "finished")
    }

    private fun hasRecordedSettlement(active: BleShowerController.Session): Boolean {
        val current = session ?: return false
        if (current.optBoolean("activeRecorded")) return true
        val id = receiptId(active)
        return WaterReceipt.queued(current, id)?.optBoolean("settlementConfirmed", true) == true || current.optString("lastReceiptId") == id
    }

    private suspend fun finishIdleWater(active: BleShowerController.Session, keepConnection: Boolean = false): JSONObject {
        val settled = finishWaterSession(active, keepConnection)
        val message = if (settled) "用水已结束并完成结算。" else "用水已结束，实际扣费可在消费账单查看。"
        return JSONObject().put("message", message).put("active", false).put("settled", settled).put("life", status())
    }

    private suspend fun finishWaterSession(active: BleShowerController.Session, keepConnection: Boolean = false): Boolean {
        val settled = synchronized(this) {
            val recorded = hasRecordedSettlement(active)
            recordReceipt(active, cleared = true, settlementConfirmed = recorded)
            activeSession = null
            openingLink = null
            recorded
        }
        try {
            if (!keepConnection) ble.disconnect()
        } finally {
            context.stopService(Intent(context, WaterService::class.java))
        }
        return settled
    }

    @Synchronized fun confirmReceipt(id: String): JSONObject {
        val current = session ?: throw IllegalArgumentException("请先连接趣智校园")
        val next = JSONObject(current.toString())
        WaterReceipt.acknowledge(next, id)
        if (activeSession?.let(::receiptId) == id) next.put("activeReceiptRead", true)
        vault.saveJson("quzhi", next); session = next
        return status()
    }

    private val historyFields = listOf("pendingReceipt", "receiptQueue", "lastReceiptId", "awaitingBills")

    private fun historyKey(account: JSONObject) =
        "quzhi.water.history." + listOf("userId", "accountId", "projectId").joinToString(".") { account.getString(it) }

    private fun archiveHistory(current: JSONObject) {
        val history = JSONObject()
        for (key in historyFields) if (current.has(key)) history.put(key, current.get(key))
        vault.saveJson(historyKey(current), history)
    }

    private fun JSONObject.text(vararg keys: String): String = keys.asSequence().filterNot { isNull(it) }.map { optString(it).trim() }.firstOrNull { it.isNotBlank() && !it.equals("null", true) }.orEmpty()

    fun authFields(): Map<String, String> {
        val current = session ?: throw IllegalArgumentException("请先连接趣智校园")
        return mapOf("loginCode" to current.getString("loginCode"), "userId" to current.getString("userId"),
            "accountId" to current.getString("accountId"), "projectId" to current.getString("projectId"),
            "telephone" to current.getString("telephone"), "telPhone" to current.getString("telephone"),
            "phoneSystem" to "android", "version" to "6.5.28")
    }

    fun request(method: String, path: String, fields: Map<String, String>, beforeWrite: (() -> Unit)? = null): JSONObject {
        require(path.startsWith("/") && !path.contains("?") && !path.contains("://"))
        val encoded = fields.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
        val connection = URL(BASE + path + if (method == "GET") "?$encoded" else "").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                val body = encoded.toByteArray(Charsets.UTF_8)
                connection.writeFormBody(body, beforeWrite)
            }
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_UNAUTHORIZED && fields.containsKey("loginCode")) {
                markAuthExpired(fields)
                throw IllegalArgumentException("趣智校园登录已失效，请重新登录")
            }
            require(status in 200..299) { "趣智校园连接未完成，请检查网络" }
            val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (officialSessionExpired(response)) markAuthExpired(fields)
            return response
        } finally { connection.disconnect() }
    }

    private fun checked(response: JSONObject): Any {
        require(response.optBoolean("success") && response.optInt("errorCode", 0) == 0) {
            response.optString("errorMessage", "趣智校园未完成此操作，请核对账号或稍后重试").take(200)
        }
        return response.opt("data") ?: JSONObject.NULL
    }

    @Synchronized private fun markAuthExpired(fields: Map<String, String>) {
        val current = session ?: return
        if (fields["loginCode"] != current.getString("loginCode") || current.optBoolean("authExpired")) return
        val next = JSONObject(current.toString()).put("authExpired", true)
        vault.saveJson("quzhi", next)
        session = next
        WaterBleDiagnostics.event("auth", "expired")
    }

    suspend fun login(telephone: String, password: String, renew: Boolean = false): JSONObject = mutex.withLock {
        val previous = session
        val mustMatch = renew || activeSession != null || hasPendingRate
        if (mustMatch) require(previous?.optString("telephone") == telephone) { "请使用当前趣智校园账号重新登录" }
        require(telephone.matches(Regex("1[0-9]{10}")) && password.isNotEmpty() && password.length <= 1024) { "请检查手机号和密码" }
        val hash = MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.takeLast(10).uppercase()
        val body = checked(request("POST", "/user/login", mapOf("telephone" to telephone, "password" to hash, "phoneSystem" to "android", "type" to "0", "version" to "6.5.28"))) as? JSONObject
            ?: throw IllegalArgumentException("登录响应中缺少账号信息")
        val account = body.getJSONObject("userAccount")
        require(body.optString("loginCode").isNotBlank()) { "未取得登录会话，请重试" }
        val next = JSONObject().put("telephone", telephone).put("loginCode", body.getString("loginCode"))
            .put("userId", body.get("userId").toString()).put("accountId", account.get("accountId").toString()).put("projectId", account.get("projectId").toString())
        val sameAccount = previous != null && historyKey(previous) == historyKey(next)
        require(!mustMatch || sameAccount) { "登录返回的校园账号与本机用水订单不同" }
        if (!sameAccount) ble.forgetDevice()
        synchronized(this) {
            val updated = if (sameAccount) {
                JSONObject(checkNotNull(session).toString()).apply {
                    put("loginCode", next.getString("loginCode"))
                    put("telephone", telephone)
                    remove("authExpired")
                }
            } else {
                session?.let(::archiveHistory)
                val history = vault.readJson(historyKey(next))
                for (key in historyFields) if (history?.has(key) == true) next.put(key, history.get(key))
                next
            }
            vault.saveJson("quzhi", updated)
            session = updated
            nextBillCheck = 0L
            loadBoundDevices()
            devices.clear()
            deviceDeposits.clear()
        }
        if (sameAccount) WaterBleDiagnostics.event("auth", "renewed")
        status()
    }

    fun refresh(): JSONObject {
        val account = authFields()
        val wallet = checked(request("GET", "/account/wallet", account)) as? JSONObject ?: throw IllegalArgumentException("余额暂未返回")
        requireCurrentAccount(account)
        val money = wallet.text("money").toBigDecimalOrNull()
        return JSONObject().put("wallet", JSONObject().put("money", money?.toPlainString() ?: JSONObject.NULL)).put("updatedAt", java.time.Instant.now().toString())
    }

    fun bills(month: String): JSONObject {
        require(month.matches(Regex("[0-9]{4}-(0[1-9]|1[0-2])"))) { "请选择有效月份" }
        val account = authFields()
        val rows = billRows(month, account)
        val sanitized = JSONArray()
        val seen = mutableSetOf<String>()
        var incomplete = 0
        for (i in 0 until rows.length()) {
            val wrapper = rows.optJSONObject(i) ?: continue
            val row = wrapper.optJSONObject("consumeBillDTO") ?: wrapper
            val money = row.text("consumeMoney").toBigDecimalOrNull()
            val date = row.text("consumeDate", "createTime")
            if (money == null || date.isBlank()) { incomplete++; continue }
            if (money.signum() >= 0 && (money.signum() == 0 || row.has("uploadDate")) && !WaterReceipt.hasUploadDate(row)) { incomplete++; continue }
            val description = row.text("description", "deviceName", "bigTypeName").ifBlank { "用水消费" }
            val orderNo = row.text("orderNo", "liquidOrderNo").ifBlank { wrapper.text("orderNo", "liquidOrderNo") }
            val id = row.text("orderId").ifBlank { orderNo }.ifBlank { "$description:$date:$money" }
            if (!seen.add(id)) continue
            sanitized.put(JSONObject().put("name", description).put("date", date).put("money", money.toPlainString()).put("orderNo", orderNo).put("deviceName", row.text("deviceName")).put("deviceType", row.text("bigTypeName", "deviceTypeName")))
        }
        acceptBillRows(account, rows)
        return JSONObject().put("bills", sanitized).put("incomplete", incomplete)
    }

    private fun billRows(month: String, account: Map<String, String>): JSONArray {
        val result = checked(request("GET", "/order/query/account/bill/list", account + mapOf("month" to month, "billRequestType" to "2")))
        return when (result) {
            is JSONArray -> result
            is JSONObject -> result.optJSONArray("list") ?: result.optJSONArray("records") ?: throw IllegalArgumentException("账单格式暂未识别")
            else -> throw IllegalArgumentException("账单数据暂未返回")
        }
    }

    private fun requireCurrentAccount(account: Map<String, String>) {
        val current = session
        require(current != null && current.optString("loginCode") == account["loginCode"] &&
            current.optString("accountId") == account["accountId"]) { "趣智校园账号已变化，请重新查询" }
    }

    @SuppressLint("MissingPermission")
    suspend fun scan(): JSONObject {
        require(session != null) { "请先连接趣智校园" }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        require(adapter?.isEnabled == true) { "请先开启手机蓝牙" }
        if (Build.VERSION.SDK_INT < 31) {
            val location = context.getSystemService(LocationManager::class.java)
            val enabled = if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled else location.isProviderEnabled(LocationManager.GPS_PROVIDER) || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            require(enabled) { "此 Android 版本扫描蓝牙还需要开启系统定位开关" }
        }
        val scanner = adapter.bluetoothLeScanner ?: throw IllegalArgumentException("这台手机暂时无法扫描蓝牙设备")
        val found = ConcurrentHashMap<String, JSONObject>()
        var failed = false
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
                val service = result.scanRecord?.serviceUuids?.any { it.uuid == BleController.SERVICE_UUID } == true
                if (!service && !Regex("KLCXKJ|water|热水|饮水|洗手", RegexOption.IGNORE_CASE).containsMatchIn(name)) return
                found[result.device.address] = JSONObject().put("name", name.ifBlank { "趣智校园用水设备" }).put("mac", result.device.address).put("rssi", result.rssi)
            }
            override fun onScanFailed(errorCode: Int) { failed = true }
        }
        try { scanner.startScan(callback); delay(8000) } finally { scanner.stopScan(callback) }
        require(!failed) { "蓝牙扫描未成功，请稍后重试" }
        return JSONObject().put("devices", JSONArray(found.values.sortedByDescending { it.optInt("rssi") }))
    }

    fun device(mac: String): JSONObject {
        require(MacFormat.normalize(mac) != null) { "设备地址无效" }
        val cached = devices[mac] ?: run {
            var raw: JSONObject? = null
            for (candidate in MacFormat.lookupVariants(mac)) {
                val response = checked(request("GET", "/device/info/mac", authFields() + mapOf("macAddress" to candidate)))
                if (response is JSONObject && response.optString("snCode").isNotBlank()) { raw = response; break }
            }
            val row = raw ?: throw IllegalArgumentException("趣智校园没有返回这台设备的信息，请核对水表地址")
            require(row.optInt("deviceId") > 0 && row.optString("macAddress").isNotBlank()) { "设备信息不完整，暂不能控制" }
            val deposit = row.text("withholdMoney").toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }
            val address = MacFormat.normalize(mac).orEmpty()
            if (deposit == null) deviceDeposits.remove(address) else deviceDeposits[address] = deposit.stripTrailingZeros().toPlainString()
            DeviceInfo(row.getInt("deviceId"), row.optString("deviceName", "用水设备"), row.getString("snCode"), row.getString("macAddress"), row.optDouble("withholdMoney", 0.0), row.optInt("onlineStatusId"), row.optInt("bigTypeId"), row.optInt("smallTypeId"), mac).also { devices[mac] = it }
        }
        val drinking = cached.bigTypeId == 5 || Regex("饮水|直饮|开水机|开水器|冷水").containsMatchIn(cached.deviceName)
        return JSONObject().put("name", cached.deviceName).put("mac", mac).put("withholdMoney", deviceDeposits[MacFormat.normalize(mac).orEmpty()] ?: JSONObject.NULL).put("kind", if (drinking) "drinking" else "unknown")
    }

    @Synchronized fun beginRateRequest() {
        check(activeSession == null)
        require(!hasPendingRate) { "上一笔计费请求尚未确认，请先核对趣智校园官方订单" }
        val next = JSONObject(checkNotNull(session).toString()).put("ratePending", true)
        vault.saveJson("quzhi", next)
        session = next
    }

    @Synchronized private fun clearRateRequest() {
        if (!hasPendingRate) return
        val next = JSONObject(checkNotNull(session).toString())
        next.remove("ratePending")
        vault.saveJson("quzhi", next)
        session = next
    }

    suspend fun confirmRateReview(): JSONObject = mutex.withLock {
        require(activeSession == null) { "这笔订单已关联水表，请先处理当前用水记录" }
        clearRateRequest()
        status()
    }

    @Synchronized fun prepareSession(value: BleShowerController.Session) {
        check(activeSession == null)
        val next = JSONObject((session ?: throw IllegalStateException()).toString())
            .put("active", JSONObject(Gson().toJson(value))).put("activeReceiptId", UUID.randomUUID().toString())
            .put("activeDisplay", displayFor(value.mac)).put("activeUnsent", true)
        next.remove("ratePending")
        vault.saveJson("quzhi", next)
        session = next
        activeSession = value
    }

    @Synchronized fun markValveWriteStarted(value: BleShowerController.Session) {
        check(activeSession == value)
        try {
            checkNotNull(context.startForegroundService(Intent(context, WaterService::class.java)))
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("系统未能启动用水服务，开启指令尚未发送。请保持应用在前台")
        }
        val next = JSONObject(checkNotNull(session).toString())
        next.remove("activeUnsent")
        vault.saveJson("quzhi", next)
        session = next
        openingLink = ble.readyLink(value.mac)
    }

    suspend fun resolveUnsentOrder(value: BleShowerController.Session): Boolean {
        if (activeSession != null && activeSession != value) return false
        if (activeSession == value && !hasUnsentOrder) {
            synchronized(this) {
                val next = JSONObject(checkNotNull(session).toString()).put("activeUnsent", true)
                runCatching { vault.saveJson("quzhi", next) }.onSuccess { session = next }
            }
        }
        val auth = authFields()
        if (!BleShowerController.reportFail(auth.getValue("loginCode"), auth.getValue("telephone"), value)) return false
        val removed = synchronized(this) {
            if (activeSession == value) {
                val next = JSONObject(checkNotNull(session).toString())
                removeActiveFields(next)
                next.put("ratePending", true)
                vault.saveJson("quzhi", next)
                session = next
                activeSession = null
                openingLink = null
                true
            } else false
        }
        if (removed) {
            ble.disconnect()
            runCatching { context.stopService(Intent(context, WaterService::class.java)) }
        }
        return true
    }

    private fun removeActiveFields(value: JSONObject) {
        value.remove("active")
        value.remove("activeConfirmed")
        value.remove("activeDisplay")
        value.remove("activeUnsent")
        value.remove("activeMeterState")
        value.remove("activeValveClosed")
        value.remove("activeRecorded")
        value.remove("activeRecordHash")
        value.remove("activeReview")
        value.remove("activeUploadPending")
        value.remove("activeCleanup")
        value.remove("activeBill")
        value.remove("activeReceiptRead")
        value.remove("activeReceiptId")
    }

    suspend fun start(mac: String): JSONObject = mutex.withLock {
        require(session?.optBoolean("authExpired") != true) { "趣智校园登录已失效，请重新登录" }
        val existing = activeSession
        if (existing != null) return@withLock JSONObject().put("message",
            if (hasUnsentOrder) "上一次开启指令未发送，请先处理上一次订单"
            else "本机有未完成的用水记录，请先结束并结算，勿重复开启")
        require(!hasPendingRate) { "上一笔计费请求尚未确认，请先核对趣智校园官方订单" }
        device(mac)
        val device = devices.getValue(mac)
        val auth = authFields()
        val outcome = BleShowerController.openValve(ble, device, auth.getValue("loginCode"), auth.getValue("telephone"))
        val confirmed = outcome is BleShowerController.OpenOutcome.Opened
        val message = when (outcome) {
            is BleShowerController.OpenOutcome.Opened -> "水表已应答开启，正在读取用水状态。"
            is BleShowerController.OpenOutcome.Unconfirmed -> outcome.message
            is BleShowerController.OpenOutcome.NotBleDevice -> outcome.message
            is BleShowerController.OpenOutcome.Failed -> outcome.message
        }
        JSONObject().put("message", message).put("active", activeSession != null).put("started", confirmed).put("life", status())
    }

    suspend fun connect(mac: String): JSONObject = mutex.withLock { readDeviceLocked(mac) }

    private suspend fun readDeviceLocked(mac: String): JSONObject {
        require(session != null) { "请先连接趣智校园" }
        val address = requireNotNull(MacFormat.normalize(mac)) { "设备地址无效" }
        val active = activeSession
        require(active == null || MacFormat.normalize(active.mac) == address) { "请先结束正在使用的设备并完成结算" }
        // A restored order already identifies its meter. Its BLE status is available even
        // while the network or the device directory is unavailable.
        if (active == null && boundDevice(address) == null) device(mac)
        if (!readyFor(mac)) {
            when (val result = ble.connect(mac)) {
                is BleConnectResult.Ready -> Unit
                is BleConnectResult.NoService -> throw IllegalArgumentException("这台机器没有趣智校园蓝牙水控服务")
                is BleConnectResult.Failed -> throw IllegalArgumentException(result.reason)
            }
        }
        val reading = ble.query()
        val meter = MeterUse.from(reading)
        if (active == null && meter == MeterUse.PENDING_BILL) {
            ble.disconnect()
            return waterResult("水表有上次消费记录，请在趣智校园处理后重新读取。")
        }
        if (active != null && !hasUnsentOrder) {
            if (reading?.state == 0) return finishIdleWater(active, keepConnection = true)
            val current = checkNotNull(session)
            if (meter == MeterUse.PENDING_BILL) {
                rememberStoppedMeter(active, reading?.state)
                reviewForPendingMeter(active)?.let { return releaseForReview(active, it) }
            }
            if (current.has("activeReview")) {
                if (meter != MeterUse.PENDING_BILL) {
                    ble.disconnect()
                    return waterResult(if (meter == MeterUse.IN_USE) "水表当前报告使用中，本机仍暂停自动连接。"
                        else "尚未读到可用状态，本机仍暂停自动连接。")
                }
                setManualReview(active, null)
            }
        }
        return waterResult(if (reading == null) "未读到有效水表状态，请重新读取" else "已读取水表状态")
    }

    suspend fun disconnectAndEnd(mac: String? = null): JSONObject = mutex.withLock {
        if (activeSession != null) stopLocked(mac) else {
            val link = ble.observedLink()
            require(mac == null || link == null || MacFormat.normalize(mac) == MacFormat.normalize(link.mac)) { "当前连接的是另一台设备" }
            val message = when {
                link == null -> "当前没有水表蓝牙连接"
                ble.disconnect() -> "水表蓝牙已断开"
                else -> "水表蓝牙断开尚未确认，请稍后核对"
            }
            JSONObject().put("message", message).put("settled", false).put("life", status())
        }
    }

    suspend fun stop(mac: String? = null): JSONObject = mutex.withLock { stopLocked(mac) }
    suspend fun actFromNotification(id: String, readOnly: Boolean): JSONObject? = mutex.withLock {
        val active = activeSession ?: return@withLock null
        if (receiptId(active) != id) return@withLock null
        if (readOnly) readDeviceLocked(active.mac) else stopLocked(active.mac)
    }

    private suspend fun stopLocked(mac: String?): JSONObject {
        val active = activeSession ?: throw IllegalArgumentException("本机没有需要结束的订单。若官方 App 正在用水，请在官方 App 中结束。")
        require(mac == null || MacFormat.normalize(mac) == MacFormat.normalize(active.mac)) { "当前用水设备与所选设备不同，请先结束当前设备" }
        if (hasUnsentOrder) return finishUnsentOrder(active)
        if (session?.optInt("activeMeterState", -1) == 0) return finishIdleWater(active)
        if (session?.has("activeReview") == true) return readDeviceLocked(active.mac)
        if (!readyFor(active.mac)) {
            require(ble.connect(active.mac) is BleConnectResult.Ready) { "未能连接水表，请靠近后重试" }
        }
        val reading = ble.query()
        when (orderState(active, MeterUse.from(reading))) {
            WaterOrderState.CLEARED -> return finishIdleWater(active)
            WaterOrderState.PENDING_RECORD -> {
                rememberStoppedMeter(active, reading?.state)
                reviewForPendingMeter(active)?.let { return releaseForReview(active, it) }
            }
            WaterOrderState.CONFLICT -> return waterResult("水表当前在用，上一笔已有结束或记账记录，请核对设备。")
            WaterOrderState.STOPPED -> return waterResult("已有停水回执，请靠近设备读取结算记录。")
            WaterOrderState.RUNNING -> {
                if (!ble.closeValve()) {
                    val after = ble.query()
                    if (after?.state == 0) return finishIdleWater(active)
                    if (MeterUse.from(after) != MeterUse.PENDING_BILL) return waterResult("尚未确认关阀，请靠近水表核对出水状态。")
                    rememberStoppedMeter(active, after?.state)
                } else rememberStoppedMeter(active, null)
            }
            else -> return waterResult("水表状态尚未确认，请靠近后重新读取。")
        }
        return settleStoppedOrder(active)
    }

    private fun waterResult(message: String, settled: Boolean = false): JSONObject = JSONObject()
        .put("message", message).put("active", activeSession != null).put("settled", settled).put("life", status())

    private fun savedCleanup(current: JSONObject): BleShowerController.SavedCleanup? {
        val saved = current.optJSONObject("activeCleanup") ?: return null
        val data = saved.text("data")
        val hash = saved.text("recordHash")
        if (data.isEmpty() || hash.isEmpty()) return null
        return BleShowerController.SavedCleanup(data, hash)
    }

    private enum class PendingReview(val message: String) {
        AWAITING_BILL("停水已确认，上次上传结果待核对。可在趣智校园查看这笔订单。"),
        OFFICIAL_CLEANUP("本笔已记账，水表仍有消费记录，请在趣智校园核对设备清理。"),
        RECORD_CHANGED("水表当前的消费记录与本笔不同，请在趣智校园核对。"),
        UNVERIFIED_RECORD("水表有上次消费记录，本机无法确认属于这笔订单，请在趣智校园核对。")
    }

    private fun pendingReview(current: JSONObject, recorded: Boolean): PendingReview? = when {
        current.optString("activeReview") == PendingReview.RECORD_CHANGED.name -> PendingReview.RECORD_CHANGED
        recorded && (savedCleanup(current) == null || current.optString("activeReview") == PendingReview.OFFICIAL_CLEANUP.name) ->
            PendingReview.OFFICIAL_CLEANUP
        !recorded && current.optBoolean("activeUploadPending") -> PendingReview.AWAITING_BILL
        !recorded && current.optString("activeReview") == PendingReview.UNVERIFIED_RECORD.name -> PendingReview.UNVERIFIED_RECORD
        else -> null
    }

    private fun reviewForPendingMeter(active: BleShowerController.Session): PendingReview? {
        val current = checkNotNull(session)
        val recorded = hasRecordedSettlement(active)
        pendingReview(current, recorded)?.let { return it }
        // A shared meter may have another person's record after our original link was lost.
        val link = openingLink
        return if (recorded || current.has("activeRecordHash") || (link != null && link === ble.readyLink(active.mac))) null
            else PendingReview.UNVERIFIED_RECORD
    }

    @Synchronized private fun setManualReview(active: BleShowerController.Session, review: PendingReview?) {
        check(activeSession === active)
        val current = checkNotNull(session)
        if (current.text("activeReview") == review?.name.orEmpty()) return
        val next = JSONObject(current.toString())
        if (review == null) next.remove("activeReview") else next.put("activeReview", review.name)
        vault.saveJson("quzhi", next)
        session = next
    }

    private suspend fun releaseForReview(active: BleShowerController.Session, reason: PendingReview): JSONObject {
        setManualReview(active, reason)
        WaterBleDiagnostics.event("review", reason.name.lowercase())
        val confirmed = ble.disconnect()
        val detail = if (confirmed) "蓝牙已断开，处理后可重新读取水表。" else "已暂停自动重连，蓝牙断开待确认。"
        return waterResult(reason.message + detail)
    }

    private suspend fun settleStoppedOrder(active: BleShowerController.Session): JSONObject {
        val current = checkNotNull(session)
        val cleanup = savedCleanup(current)
        val recorded = hasRecordedSettlement(active)
        pendingReview(current, recorded)?.let { review ->
            return if (MeterUse.fromCode(current.optInt("activeMeterState", -1)) == MeterUse.PENDING_BILL)
                releaseForReview(active, review) else waterResult(review.message)
        }
        if (!recorded && current.optBoolean("authExpired")) return waterResult("水表已停水，请重新登录趣智校园后核对本笔结算。")
        val auth = authFields()
        val result = try {
            BleShowerController.settleClosed(ble, active, auth.getValue("loginCode"), auth.getValue("telephone"),
                recorded, cleanup, current.text("activeRecordHash").ifEmpty { null },
                onObserved = { rememberStoppedMeter(active, it) },
                prepareUpload = { hash -> prepareUpload(active, hash) },
                onRejected = { clearUploadPending(active) },
                onRecorded = { recordReceipt(active, cleared = false, cleanup = it) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val latest = checkNotNull(session)
            pendingReview(latest, hasRecordedSettlement(active))?.let { return releaseForReview(active, it) }
            return waterResult("水表已停水，结算未完成，可重新核对。")
        }
        return when (result) {
            is BleShowerController.SettleOutcome.Uploaded -> {
                if (result.recordCleared) {
                    finishWaterSession(active)
                    waterResult("水表已确认空闲，消费记录已上传，金额可在官方账单查看。", settled = true)
                } else waterResult("官方已记账，等待水表确认记录清理。")
            }
            is BleShowerController.SettleOutcome.PartialSettlement -> {
                if (result.meterState == 0) finishIdleWater(active) else waterResult(result.message)
            }
            BleShowerController.SettleOutcome.MissingCleanup -> releaseForReview(active, PendingReview.OFFICIAL_CLEANUP)
            BleShowerController.SettleOutcome.RecordChanged -> releaseForReview(active, PendingReview.RECORD_CHANGED)
        }
    }

    @Synchronized private fun prepareUpload(active: BleShowerController.Session, recordHash: String): (() -> Unit)? {
        if (activeSession !== active || hasRecordedSettlement(active) || session?.optBoolean("activeUploadPending") == true) return null
        val current = checkNotNull(session)
        if (current.has("activeRecordHash")) {
            if (current.getString("activeRecordHash") != recordHash) return null
        } else {
            val next = JSONObject(current.toString()).put("activeRecordHash", recordHash)
            vault.saveJson("quzhi", next)
            session = next
        }
        return { markUploadSending(active, recordHash) }
    }

    @Synchronized private fun markUploadSending(active: BleShowerController.Session, recordHash: String) {
        val current = checkNotNull(session)
        check(activeSession === active && current.optString("activeRecordHash") == recordHash &&
            !current.optBoolean("activeUploadPending") && !hasRecordedSettlement(active)) { "这笔用水记录已变化，请重新核对" }
        val next = JSONObject(current.toString()).put("activeUploadPending", true)
        vault.saveJson("quzhi", next)
        session = next
    }

    @Synchronized private fun clearUploadPending(active: BleShowerController.Session) {
        if (activeSession !== active) return
        val next = JSONObject(checkNotNull(session).toString())
        next.remove("activeUploadPending")
        vault.saveJson("quzhi", next)
        session = next
    }

    private suspend fun finishUnsentOrder(active: BleShowerController.Session): JSONObject {
        val message = if (resolveUnsentOrder(active)) "开启指令尚未发送，已提交失败记录，请在趣智校园核对订单。"
            else "开启指令尚未发送，趣智校园尚未确认订单状态，请稍后处理或在官方 App 核对。"
        return JSONObject().put("message", message).put("active", activeSession != null).put("settled", false).put("life", status())
    }

    suspend fun logout(): JSONObject = mutex.withLock {
        require(activeSession == null) { "当前仍有未完成的用水记录，请先结束并结算" }
        require(!hasPendingRate) { "请先核对尚未确认的趣智校园订单" }
        synchronized(this) {
            session?.let(::archiveHistory)
            vault.remove("quzhi")
            session = null
            boundDevices = JSONArray()
            devices.clear()
            deviceDeposits.clear()
        }
        ble.forgetDevice()
        status()
    }
}

internal fun officialSessionExpired(response: JSONObject): Boolean {
    if (response.optBoolean("success")) return false
    val message = response.optString("errorMessage").trim().trimEnd('。')
    return message in setOf("登录失效，请重新登录", "登录已失效，请重新登录")
}

internal fun HttpURLConnection.writeFormBody(body: ByteArray, beforeWrite: (() -> Unit)?) {
    // Stream order requests once. Acquiring the stream may fail before any form data is sent.
    if (beforeWrite != null) setFixedLengthStreamingMode(body.size)
    outputStream.use { stream ->
        beforeWrite?.invoke()
        stream.write(body)
    }
}
