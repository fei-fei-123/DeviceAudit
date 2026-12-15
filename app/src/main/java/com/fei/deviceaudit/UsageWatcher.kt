package com.fei.deviceaudit

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler

/**
 * APP 启动审计：轮询 UsageStats 事件流，命中白名单包名的前台启动就记一笔。
 * 需要用户在"使用情况访问权限"里手动授权（APP 内按钮跳转）。
 */
class UsageWatcher(private val context: Context, private val handler: Handler) {

    companion object {
        /** 想监控别的 APP（地图、微信、支付）往这里加包名；清空则只记录无 */
        val TARGETS = setOf(
            "com.netease.cloudmusic",   // 网易云音乐
            "com.tencent.qqmusic",      // QQ 音乐
            "com.kugou.android",        // 酷狗音乐
            "com.kugou.android.lite",   // 酷狗概念版（本机实际使用）
            "cn.kuwo.player",           // 酷我音乐
            "com.spotify.music",        // Spotify
            "remix.myplayer"            // Retro Music
        )
        private const val POLL_MS = 60_000L          // 轮询周期 1 分钟
        private const val LOOKBACK_MS = 10 * 60_000L // 每次回看 10 分钟窗口
    }

    private val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private var lastTs = System.currentTimeMillis()
    private var task: Runnable? = null

    fun start() {
        val r = object : Runnable {
            override fun run() {
                poll()
                handler.postDelayed(this, POLL_MS)
            }
        }
        task = r
        handler.post(r)
    }

    fun stop() {
        task?.let { handler.removeCallbacks(it) }
        task = null
    }

    private fun poll() {
        try {
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - LOOKBACK_MS, now)
            val e = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                    e.packageName in TARGETS && e.timeStamp > lastTs
                ) {
                    EventLogger.log("USAGE_RESUMED", e.packageName)
                }
            }
            lastTs = now
        } catch (ex: Exception) {
            // 未授予"使用情况访问"会在这里抛 SecurityException
            EventLogger.log("SERVICE_WARNING", "usage", ex.message ?: "")
        }
    }
}
