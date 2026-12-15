package com.fei.deviceaudit

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一事件日志：CSV 按天滚动，写入 app 私有外部目录，便于直接拷出。
 *
 * 格式: ts_local,epoch_ms,type,subject,detail
 * 示例: 2026-12-15 08:12:33.412,1799999533412,BT_ACL_CONNECTED,A4:90:CE:1C:28:29,"MINI 60 HE PRO-1"
 */
object EventLogger {

    private const val KEEP_DAYS = 30
    private val lock = Any()
    private var appDir: File? = null

    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val dayParse = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    fun init(context: Context) {
        if (appDir == null) {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            val dir = File(base, "audit_logs")
            dir.mkdirs()
            appDir = dir
        }
        rotate()
    }

    fun dir(): File? = appDir

    fun log(type: String, subject: String = "", detail: String = "") {
        val dir = appDir ?: return
        synchronized(lock) {
            try {
                val now = Date()
                val f = File(dir, "audit_${dayFmt.format(now)}.csv")
                if (!f.exists()) f.appendText("ts_local,epoch_ms,type,subject,detail\n")
                f.appendText("${tsFmt.format(now)},${now.time},${esc(type)},${esc(subject)},${esc(detail)}\n")
            } catch (_: Exception) {
            }
        }
    }

    fun latestFile(): File? =
        appDir?.listFiles { it -> it.name.startsWith("audit_") }?.maxByOrNull { it.name }

    private fun esc(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n'))
            "\"" + s.replace("\"", "\"\"") + "\""
        else s

    private fun rotate() {
        val dir = appDir ?: return
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        dir.listFiles()?.forEach { f ->
            val day = f.name.removePrefix("audit_").removeSuffix(".csv")
            val t = try { dayParse.parse(day)?.time } catch (_: Exception) { null } ?: return@forEach
            if (t < cutoff) f.delete()
        }
    }
}
