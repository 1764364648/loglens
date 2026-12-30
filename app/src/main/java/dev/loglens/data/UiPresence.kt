package dev.loglens.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock

/**
 * 界面在不在前台、屏幕亮没亮——决定这条日志要不要进内存喂给列表。
 *
 * 省电的账：logcat 读线程阻塞在 `read()` 上本来不耗 CPU，
 * 真正耗电的是「每来一批就建 LogEntry、写进 2500 行缓冲，再让 Compose 每 160ms 重组一次」。
 * 熄屏 / 退到后台时这两件事没人看，于是只做落盘：条目照样写进 .log 文件，
 * 内存不涨、界面不重组，等用户回来再看「历史文件」。
 *
 * 崩溃例外：崩了必须进内存、进崩溃保留区、发通知——那是用户真正要第一时间知道的东西。
 */
object UiPresence {

    @Volatile private var resumedCount = 0

    /** 设置页的「熄屏/后台只落盘」开关；关掉就是老行为（全部进内存） */
    @Volatile var enabled: Boolean = true

    private var lastCheckAt = 0L
    private var lastQuiet = false

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumedCount++
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumedCount > 0) resumedCount--
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    fun visible(): Boolean = resumedCount > 0

    private fun screenInteractive(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    }.getOrDefault(true)

    /**
     * true = 现在可以省电：只落盘，不喂 UI。
     * 每 2 秒才真查一次系统状态：这个函数在日志热路径上（百万条会被调百万次），
     * 查 PowerManager 比读一个布尔贵得多。
     */
    fun quiet(context: Context): Boolean {
        if (!enabled) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheckAt < 2000L) return lastQuiet
        lastCheckAt = now
        lastQuiet = !visible() || !screenInteractive(context)
        return lastQuiet
    }
}
