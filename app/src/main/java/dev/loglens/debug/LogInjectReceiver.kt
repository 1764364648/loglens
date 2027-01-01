package dev.loglens.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.loglens.BuildConfig
import dev.loglens.data.AppGraph
import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.logcat.EpochClock
import dev.loglens.logcat.LogcatParser
import java.io.File

/**
 * 只给 debug 包用的「合成日志注入」入口。
 *
 * 为什么需要它：模拟器 CI 上 logd 给 App 的流极稀，从 shell 用 `log` 写进去的崩溃行
 * 有时进窗口、有时不进，`list_crashes` / `get_context` 这两条内容层用例于是长期红绿漂移——
 * 不是工具坏，是数据源不给稳定数据，等于这两条一直没人守。
 *
 * 这里改成「直接喂解析入库链路」：构造 LogEntry → 走和真日志完全相同的
 * LogRepository.add()，崩溃判定用真正在用的 LogcatParser.isCrash()。
 * 注入的是**输入**，不是结论：崩溃分组、保留区、内存窗口、get_context 取上下文
 * 全都还要过产品自己的代码。
 *
 * 两种用法：
 *  - 场景（CI 用这个）：`--es scenario cifake_crash`
 *    一次 onReceive 里连发 6 行。必须一次发完、不能一行一个广播——
 *    崩溃保留区只在「崩头之后、没被普通行打断」时并入续行，而两次广播之间
 *    logd 的稀日志会插进来，普通行一插就把这一段收尾，组里就只剩崩头一行。
 *    上一版正是栽在这里，同一份代码时红时绿。
 *  - 单行：`--es text "..." [--es level F] [--es tag T] [--ez cont true]`
 *
 * 安全边界：只有 debug 构建注册它（见 src/debug/AndroidManifest.xml），
 * release 的 merged manifest 里没有这个 receiver，外部广播到不了；onReceive 里
 * 再判一次 BuildConfig.DEBUG，双保险。
 */
class LogInjectReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return

        val scenario = intent.getStringExtra("scenario")
        if (scenario != null) {
            val lines = SCENARIOS[scenario]
            if (lines == null) {
                note(context, "scenario=$scenario 不存在，可用：${SCENARIOS.keys}")
                return
            }
            for (l in lines) add(l.level, l.tag, l.text, l.cont)
            note(context, "scenario=$scenario 写入 ${lines.size} 行 保留区=${AppGraph.logs.crashKept().size}")
            return
        }

        val text = intent.getStringExtra("text").orEmpty()
        if (text.isEmpty()) return
        val level = levelOf(intent.getStringExtra("level"))
        val tag = intent.getStringExtra("tag") ?: "Injected"
        val cont = intent.getBooleanExtra("cont", false)
        add(level, tag, text, cont)
        note(context, "单行 lvl=$level tag=$tag cont=$cont 保留区=${AppGraph.logs.crashKept().size} msg=${text.take(40)}")
    }

    /** 走产品自己的入库与崩溃判定，不对「这是不是崩溃」做任何预设 */
    private fun add(level: LogLevel, tag: String, text: String, cont: Boolean) {
        val entry = LogEntry(
            id = AppGraph.logs.nextId(),
            time = EpochClock.format(System.currentTimeMillis() * 1_000_000L),
            pid = FAKE_PID,
            tid = 0,
            level = level,
            tag = tag,
            message = text,
            isCrash = LogcatParser.isCrash(level, text),
            isContinuation = cont,
            isHistorical = false
        )
        AppGraph.logs.add(entry, uiVisible = true)
    }

    /**
     * 落一个自己的小账本。SelfLog 写的是 App 自己的日志文件、logcat 里看不到，
     * 上一版拿它当「保留区证据」打出来等于自欺。这个文件 CI 可以用
     * `run-as dev.loglens cat files/inject.log` 直接读，读到的就是 App 真算出来的值。
     */
    private fun note(context: Context, msg: String) {
        runCatching {
            File(context.filesDir, "inject.log").appendText("${System.currentTimeMillis()} $msg\n")
        }
    }

    private fun levelOf(s: String?): LogLevel = when (s?.uppercase()) {
        "F" -> LogLevel.FATAL
        "E" -> LogLevel.ERROR
        "W" -> LogLevel.WARN
        "I" -> LogLevel.INFO
        "D" -> LogLevel.DEBUG
        else -> LogLevel.VERBOSE
    }

    internal class Inject(val level: LogLevel, val tag: String, val text: String, val cont: Boolean)

    private companion object {
        const val FAKE_PID = 4321
        const val TAG = "AndroidRuntime"

        /** 场景 → 行序列，顺序即日志顺序 */
        private val SCENARIOS: Map<String, List<Inject>> = mapOf(
            "cifake_crash" to listOf(
                Inject(LogLevel.FATAL, TAG, "FATAL EXCEPTION: main", false),
                Inject(LogLevel.FATAL, TAG, "Process: com.example.cifake, PID: 4321", true),
                Inject(LogLevel.FATAL, TAG, "java.lang.IllegalStateException: ci fake crash marker", true),
                Inject(LogLevel.FATAL, TAG, "\tat com.example.cifake.MainActivity.onCreate(MainActivity.kt:17)", true),
                Inject(LogLevel.FATAL, TAG, "\tat android.app.Activity.performCreate(Activity.java:8051)", true),
                // 收尾的普通行：给 get_context 当「崩溃前一行」，也验非崩溃行照样能进窗口
                Inject(LogLevel.INFO, TAG, "ci fake context line before crash", false)
            )
        )
    }
}
