package com.fei.deviceaudit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            EventLogger.init(context)
            EventLogger.log("BOOT", "auto-start")
            try {
                context.startForegroundService(Intent(context, AuditService::class.java))
            } catch (e: Exception) {
                // Android 14 从开机拉起带 location 类型的前台服务有额外限制，失败就记录，
                // 打开一次 APP 会自动恢复
                EventLogger.log("SERVICE_WARNING", "boot-start", e.message ?: "")
            }
        }
    }
}
