package dev.loglens.data

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.provider.Settings

/**
 * 前台应用跟随。
 *
 * 解决的问题：日志页里最常见的困惑是「我明明在用它，怎么抓不到」——
 * 目标应用还停在上次选的那个，或者压根没选。跟随前台应用后，
 * 只要用户切到某个应用，就能一键把目标切过去（不自动切，避免正在看日志时被抢走）。
 *
 * 用 UsageStats，需要用户在系统设置里给「使用情况访问」，
 * 拿不到权限时这里全部返回 null，界面不显示跟随入口，绝不假装有数据。
 */
object Foreground {

    /** 自己的包名，跟随时要排除 */
    private const val SELF = "dev.loglens"

    fun hasAccess(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** 最近 [windowMs] 内最后一个切到前台的应用包名（排除自己） */
    fun current(context: Context, windowMs: Long = 30_000L): String? {
        if (!hasAccess(context)) return null
        return runCatching {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - windowMs, now)
            val e = UsageEvents.Event()
            var last: String? = null
            var lastTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                val foreground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    e.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                } else {
                    @Suppress("DEPRECATION")
                    e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
                }
                if (!foreground) continue
                val pkg = e.packageName ?: continue
                if (pkg == SELF) continue
                if (e.timeStamp >= lastTs) {
                    lastTs = e.timeStamp
                    last = pkg
                }
            }
            last
        }.getOrNull()
    }

    fun openSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
