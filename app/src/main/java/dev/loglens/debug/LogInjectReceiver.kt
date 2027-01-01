package dev.loglens.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.loglens.BuildConfig
import dev.loglens.data.AppGraph
import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.diag.SelfLog
import dev.loglens.logcat.EpochClock
import dev.loglens.logcat.LogcatParser

/**
 * 只给 debug 包用的「合成日志注入」入口。
 *
 * 为什么需要它：模拟器 CI 上 logd 给 App 的流极稀（20 秒 30 来行）。
 * 从 shell 用 `log` 写进去的崩溃行，宿主 logcat 看得见、App 窗口里却进不来，
 * 于是 `list_crashes` / `get_context` 这两条内容层用例在 CI 里永远判不了——
 * 不是工具坏，是数据源不给数据，等于这两条长期没人守。
 *
 * 这里改成「直接喂解析入库链路」：构造 LogEntry → 走和真日志完全相同的
 * LogRepository.add()，崩溃判定用真正在用的 LogcatParser.isCrash()。
 * 注入的是**输入**，不是结论：崩溃分组、保留区、内存窗口、get_context 取上下文
 * 全都还要过产品自己的代码，所以工具回包真不真照样能被验出来。
 *
 * 安全边界：只有 debug 构建注册它（见 src/debug/AndroidManifest.xml），
 * release 包里既没有这个 receiver 也没有这条代码路径；onReceive 里再判一次
 * BuildConfig.DEBUG，双保险。
 *
 * 用法（CI 里就是这么打的）：
 *   adb shell am broadcast -a dev.loglens.DEBUG_INJECT \
 *     -n dev.loglens/dev.loglens.debug.LogInjectReceiver \
 *     --es level F --es tag AndroidRuntime --es text "FATAL EXCEPTION: main" [--ez cont true]
 */
class LogInjectReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val text = intent.getStringExtra("text").orEmpty()
        if (text.isEmpty()) return
        val level = when (intent.getStringExtra("level")?.uppercase()) {
            "F" -> LogLevel.FATAL
            "E" -> LogLevel.ERROR
            "W" -> LogLevel.WARN
            "I" -> LogLevel.INFO
            "D" -> LogLevel.DEBUG
            else -> LogLevel.VERBOSE
        }
        val tag = intent.getStringExtra("tag") ?: "Injected"
        val entry = LogEntry(
            id = AppGraph.logs.nextId(),
            time = EpochClock.format(System.currentTimeMillis() * 1_000_000L),
            pid = intent.getIntExtra("pid", 4321),
            tid = 0,
            level = level,
            tag = tag,
            message = text,
            // 崩溃判定走产品自己那套：注入方不声明「这是崩溃」，让引擎自己认
            isCrash = LogcatParser.isCrash(level, text),
            isContinuation = intent.getBooleanExtra("cont", false),
            isHistorical = false
        )
        AppGraph.logs.add(entry, uiVisible = true)
        // 自查一行：注入到底被认成什么、留没留下来。CI 会把 LogLens 自诊断日志打出来，
        // 免得「广播回执成功」被当成「内容进了保留区」——这两件事根本不是一回事。
        SelfLog.i(
            "inject",
            "lvl=$level isCrash=${entry.isCrash} cont=${entry.isContinuation} " +
                "pid=${entry.pid} tag=$tag kept=${AppGraph.logs.crashKept().size} " +
                "total=${AppGraph.logs.statsSnapshot().total} msg=${text.take(48)}"
        )
    }
}
