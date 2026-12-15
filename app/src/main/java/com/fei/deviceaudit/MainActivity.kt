package com.fei.deviceaudit

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PERMS = 1001
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvPreview: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvPreview = findViewById(R.id.tvPreview)

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            requestNeededPerms()
            ContextCompat.startForegroundService(this, Intent(this, AuditService::class.java))
            refresh()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, AuditService::class.java))
            AuditService.running = false
            refresh()
        }
        findViewById<Button>(R.id.btnUsage).setOnClickListener {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        findViewById<Button>(R.id.btnDetails).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { requestBatteryExemption() }
        findViewById<Button>(R.id.btnShare).setOnClickListener { shareLatest() }
    }

    override fun onResume() {
        super.onResume()
        EventLogger.init(this)
        refresh()
    }

    private fun requestNeededPerms() {
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.POST_NOTIFICATIONS
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        val missing = list.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) refresh()
    }

    @Suppress("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } else {
            Toast.makeText(this, "已在电池优化白名单", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareLatest() {
        val f = EventLogger.latestFile()
        if (f == null || !f.exists()) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        startActivity(Intent.createChooser(send, "分享 ${f.name}"))
    }

    private fun refresh() {
        tvStatus.text = if (AuditService.running) "服务：运行中" else "服务：未运行"
        tvPreview.text = tail(EventLogger.latestFile(), 25)
    }

    private fun tail(f: File?, n: Int): String {
        if (f == null || !f.exists()) return "暂无日志"
        return f.name + "\n" + f.readLines().takeLast(n).joinToString("\n")
    }
}
