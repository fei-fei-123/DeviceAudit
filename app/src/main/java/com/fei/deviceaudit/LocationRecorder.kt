package com.fei.deviceaudit

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper

/**
 * 定位审计：
 * - PASSIVE provider：蹭其他 APP 的定位结果，零额外耗电，60 秒节流
 * - NETWORK provider 低频主动定位（10 分钟 / 100 米）
 * - 显著运动传感器（TYPE_SIGNIFICANT_MOTION）：出门走动的第一信号，比 WiFi lost 更早
 */
class LocationRecorder(private val context: Context) {

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var lastPassive = 0L
    private var sigOn = false

    private fun fmt(loc: Location, src: String) =
        EventLogger.log("LOC", src, "%.6f,%.6f acc=%.0fm".format(loc.latitude, loc.longitude, loc.accuracy))

    private val activeListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) { fmt(loc, "active") }
        override fun onProviderDisabled(p: String) {}
        override fun onProviderEnabled(p: String) {}
        override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) {}
    }

    private val passiveListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val now = System.currentTimeMillis()
            if (now - lastPassive >= 60_000 && loc.accuracy <= 200f) {
                lastPassive = now
                fmt(loc, "passive")
            }
        }
        override fun onProviderDisabled(p: String) {}
        override fun onProviderEnabled(p: String) {}
        override fun onStatusChanged(p: String?, status: Int, extras: Bundle?) {}
    }

    private val sigListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            EventLogger.log("SIG_MOTION", "movement")
            try {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, activeListener, Looper.getMainLooper())
            } catch (_: Exception) {}
            reRegisterSig()   // 触发器是一次性的，重新注册
        }
    }

    fun start() {
        try {
            lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 60_000L, 50f, passiveListener, Looper.getMainLooper())
        } catch (e: SecurityException) {
            EventLogger.log("SERVICE_WARNING", "loc-passive", e.message ?: "")
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 600_000L, 100f, activeListener, Looper.getMainLooper())
        } catch (e: SecurityException) {
            EventLogger.log("SERVICE_WARNING", "loc-active", e.message ?: "")
        }
        reRegisterSig()
    }

    private fun reRegisterSig() {
        val s = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
        sigOn = try { sm.requestTriggerSensor(sigListener, s); true } catch (_: Exception) { false }
    }

    fun stop() {
        try { lm.removeUpdates(activeListener); lm.removeUpdates(passiveListener) } catch (_: Exception) {}
        if (sigOn) try {
            sm.cancelTriggerSensor(sigListener, sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION))
        } catch (_: Exception) {}
    }
}
