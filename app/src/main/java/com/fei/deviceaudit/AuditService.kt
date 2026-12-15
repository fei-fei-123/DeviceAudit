package com.fei.deviceaudit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/**
 * 前台服务：统一注册蓝牙 / WiFi / 电源 / 解锁 / 关机 监听，
 * 并挂载定位审计（LocationRecorder）与 APP 启动审计（UsageWatcher）。
 */
class AuditService : Service() {

    companion object {
        const val CHANNEL_ID = "audit"
        const val NOTIF_ID = 1

        /** 解锁事件默认记录；介意隐私改 false */
        const val LOG_SCREEN_UNLOCK = true

        @Volatile
        var running = false
    }

    private val adapter: BluetoothAdapter? get() =
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val registered = mutableListOf<Pair<BroadcastReceiver, IntentFilter>>()
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var lastSsid: String? = null

    private var locationRecorder: LocationRecorder? = null
    private var usageWatcher: UsageWatcher? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // ---------------- receivers ----------------

    /** 耳机开关盖/进出范围：物理链路层连接与断开 */
    private val aclReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val d = device(intent) ?: return
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED ->
                    EventLogger.log("BT_ACL_CONNECTED", d.address, safeName(d))
                BluetoothDevice.ACTION_ACL_DISCONNECTED ->
                    EventLogger.log("BT_ACL_DISCONNECTED", d.address, safeName(d))
            }
        }
    }

    /** 音频级：真正开始/停止出声（A2DP=媒体音，HFP=通话） */
    private val profileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val profile = if (intent.action?.contains("a2dp") == true) "A2DP" else "HFP"
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            val d = device(intent) ?: return
            when (state) {
                BluetoothAdapter.STATE_CONNECTED ->
                    EventLogger.log("BT_${profile}_CONNECTED", d.address, safeName(d))
                BluetoothAdapter.STATE_DISCONNECTED ->
                    EventLogger.log("BT_${profile}_DISCONNECTED", d.address, safeName(d))
            }
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> EventLogger.log("BT_ADAPTER_ON")
                BluetoothAdapter.STATE_OFF -> EventLogger.log("BT_ADAPTER_OFF")
            }
        }
    }

    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)) {
                WifiManager.WIFI_STATE_ENABLED -> EventLogger.log("WIFI_ENABLED")
                WifiManager.WIFI_STATE_DISABLED -> EventLogger.log("WIFI_DISABLED")
            }
        }
    }

    /** 第三路径：网络状态广播携带 WifiInfo（部分 ROM 上未被脱敏则作兑底）*/
    private val wifiInfoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val info = try {
                IntentCompat.getParcelableExtra(intent, WifiManager.EXTRA_WIFI_INFO, WifiInfo::class.java)
            } catch (_: Exception) {
                null
            }
            val ssid = info?.ssid?.removeSurrounding("\"")
            if (isKnownSsid(ssid)) logSsid(ssid!!, info?.bssid)
        }
    }

    /** 插拔充电器 + 当时电量：作息锚点（早上拔充电器 ≈ 出门准备） */
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0) level * 100 / scale else -1
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> EventLogger.log("POWER_CONNECTED", "battery=$pct%")
                Intent.ACTION_POWER_DISCONNECTED -> EventLogger.log("POWER_DISCONNECTED", "battery=$pct%")
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT && LOG_SCREEN_UNLOCK)
                EventLogger.log("SCREEN_UNLOCK")
        }
    }

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            EventLogger.log("SHUTDOWN")
        }
    }

    /** 服务启动时的快照：把当前已连接的蓝牙音频设备记一笔 */
    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            val label = if (profile == BluetoothProfile.A2DP) "A2DP" else "HFP"
            for (d in proxy.connectedDevices)
                EventLogger.log("BT_PROFILE_SNAPSHOT", label, deviceLabel(d))
            try { adapter?.closeProfileProxy(profile, proxy) } catch (_: Exception) {}
        }

        override fun onServiceDisconnected(profile: Int) {}
    }

    // ---------------- lifecycle ----------------

    override fun onCreate() {
        super.onCreate()
        EventLogger.init(this)
        startForegroundSafe()
        registerAll()
        locationRecorder = LocationRecorder(this).also { it.start() }
        usageWatcher = UsageWatcher(this, mainHandler).also { it.start() }
        running = true
        EventLogger.log("SERVICE", "started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        EventLogger.log("SERVICE", "stopped")
        netCallback?.let { cb ->
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(cb)
            } catch (_: Exception) {}
        }
        netCallback = null
        registered.forEach { (r, _) -> try { unregisterReceiver(r) } catch (_: Exception) {} }
        registered.clear()
        locationRecorder?.stop()
        usageWatcher?.stop()
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------- registration ----------------

    private fun registerAll() {
        fun reg(r: BroadcastReceiver, f: IntentFilter) {
            ContextCompat.registerReceiver(this, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered.add(r to f)
        }

        reg(aclReceiver, IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED).apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        })
        // profile 状态广播常量是 hidden API，用字面量字符串注册是通行做法
        reg(profileReceiver, IntentFilter("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED").apply {
            addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
        })
        reg(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        reg(wifiStateReceiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION))
        reg(wifiInfoReceiver, IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION))
        reg(powerReceiver, IntentFilter(Intent.ACTION_POWER_CONNECTED).apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
        reg(screenReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
        reg(shutdownReceiver, IntentFilter(Intent.ACTION_SHUTDOWN))

        // 启动时快照已连接的音频设备
        adapter?.let {
            try { it.getProfileProxy(this, profileListener, BluetoothProfile.A2DP) } catch (_: Exception) {}
            try { it.getProfileProxy(this, profileListener, BluetoothProfile.HEADSET) } catch (_: Exception) {}
        }

        // WiFi 连接/断开/SSID 变化
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                EventLogger.log("WIFI_AVAILABLE", network.toString())
            }

            override fun onLost(network: Network) {
                EventLogger.log("WIFI_LOST", network.toString())
                lastSsid = null
            }

            override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) {
                val ti = if (Build.VERSION.SDK_INT >= 31) nc.transportInfo else null
                if (ti is WifiInfo) {
                    val ssid = ti.ssid?.removeSurrounding("\"")
                    if (isKnownSsid(ssid)) {
                        logSsid(ssid!!, ti.bssid)
                    } else {
                        legacySsid()   // transportInfo 被系统脱敏时回退旧接口再试一次
                    }
                } else {
                    legacySsid()
                }
            }
        }
        netCallback = cb
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            cb
        )
    }

    /** 旧接口兑底：被脱敏时同样返回 <unknown ssid>，读不到就不记 */
    private fun legacySsid() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val ssid = info?.ssid?.removeSurrounding("\"")
            if (isKnownSsid(ssid)) logSsid(ssid!!, info?.bssid)
        } catch (e: Exception) {
            EventLogger.log("SERVICE_WARNING", "ssid-legacy", e.javaClass.simpleName + ": " + e.message)
        }
    }

    /** 占位符/空值判定：系统脱敏时 WifiInfo 返回 <unknown ssid>（带空格，旧代码漏了空格）*/
    private fun isKnownSsid(ssid: String?): Boolean =
        !ssid.isNullOrEmpty() && ssid != "<unknown ssid>"

    /** SSID 去重落盘；bssid 占位符 02:00:00:00:00:00 记作 ? */
    private fun logSsid(ssid: String, bssid: String?) {
        if (ssid == lastSsid) return
        lastSsid = ssid
        val b = bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" } ?: "?"
        EventLogger.log("WIFI_SSID", ssid, "bssid=$b")
    }

    // ---------------- helpers ----------------

    private fun startForegroundSafe() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "设备审计", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("设备审计运行中")
            .setContentText("记录蓝牙 / WiFi / 定位 / 充电等事件")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startForeground(
                    NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
                return
            } catch (e: Exception) {
                // 例如从开机自启拉起且尚未授予后台定位时：降级为无类型前台服务
                EventLogger.log("SERVICE_WARNING", "fgs-type", e.message ?: "")
            }
        }
        startForeground(NOTIF_ID, notif)
    }

    private fun device(intent: Intent): BluetoothDevice? =
        try {
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } catch (_: Exception) {
            null
        }

    private fun safeName(d: BluetoothDevice): String =
        try { d.name ?: "?" } catch (_: SecurityException) { "?" }

    private fun deviceLabel(d: BluetoothDevice): String = "${safeName(d)} (${d.address})"
}
