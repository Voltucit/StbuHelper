package cn.stbu.helper.backend.life

import cn.stbu.helper.ui.MainActivity

import android.app.*
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.*
import org.json.JSONObject

/** Keeps the ongoing-water action reachable when the WebView is backgrounded. */
class WaterService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitor: Job? = null
    override fun onCreate() {
        super.onCreate()
        QuzhiManager.initialize(applicationContext)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("water", "用水状态", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (QuzhiManager.activeSession == null) { stopSelf(); return START_NOT_STICKY }
        val initial = QuzhiManager.status()
        showState(initial)
        if (monitor?.isActive != true) monitor = scope.launch {
            var previous = noticeText(initial)
            while (isActive) {
                val status = QuzhiManager.pollStatus()
                if (status.optJSONObject("active") == null) break
                val message = noticeText(status)
                if (message != previous) {
                    previous = message
                    showState(status)
                }
                delay(5_000)
            }
        }
        val action = intent?.action
        if (action == "STOP_WATER" || action == "READ_WATER") scope.launch {
            try {
                val receiptId = intent?.data?.lastPathSegment ?: return@launch
                val result = QuzhiManager.actFromNotification(receiptId, readOnly = action == "READ_WATER") ?: return@launch
                val active = result.optJSONObject("life")?.optJSONObject("active")
                if (active != null && QuzhiManager.activeSession != null) show(result.optString("message"), active)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val active = QuzhiManager.status().optJSONObject("active")
                if (active != null) show("请打开应用核对用水订单", active)
            }
        }
        return START_STICKY
    }
    private fun noticeText(status: JSONObject): String {
        val active = status.optJSONObject("active")
        val stopped = active?.optBoolean("stopped") == true
        val link = status.optJSONObject("bluetooth")?.optString("state")
        return when {
            active?.optBoolean("manualRead") == true -> "已暂停自动连接，请在趣智校园核对后重新读取水表"
            active?.optString("phase") == "conflict" -> "本笔已有结束或记账记录，水表当前报告使用中"
            active?.optBoolean("recorded") == true && !active.optBoolean("billMatched") -> "消费记录已上传，正在核对官方账单"
            active?.optBoolean("recorded") == true -> if (stopped) "本笔已停水并记账，水表记录待核对" else "官方已记账，水表状态待核对"
            stopped && link == "disconnected" -> "设备已停止用水，蓝牙已断开，结算待核对"
            stopped -> "设备已停止用水，正在核对结算"
            link == "disconnected" -> "水表蓝牙已断开，请靠近水表核对用水状态"
            link == "unconfirmed" || link == "disconnecting" -> "正在核对水表蓝牙断开和用水状态"
            else -> "本机有用水记录，结束时请靠近水表并结算"
        }
    }

    private fun showState(status: JSONObject) {
        val active = status.optJSONObject("active") ?: return
        show(noticeText(status), active)
    }

    private fun show(message: String, active: JSONObject) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val readOnly = active.optBoolean("manualRead")
        val label = when {
            readOnly -> "重新读取水表"
            active.optBoolean("stopped") || active.optBoolean("recorded") -> "核对结算"
            else -> "结束并结算"
        }
        val action = Intent(this, WaterService::class.java).setAction(if (readOnly) "READ_WATER" else "STOP_WATER")
            .setData(android.net.Uri.Builder().scheme("stbuhelper").authority("water").appendPath(active.getString("receiptId")).build())
        val pending = PendingIntent.getService(this, 1, action, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, "water").setSmallIcon(cn.stbu.helper.R.drawable.ic_launcher).setContentTitle("趣智校园用水")
            .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message)).setContentIntent(open)
            .setOngoing(true).addAction(Notification.Action.Builder(null, label, pending).build()).build()
        startForeground(21, notification)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
