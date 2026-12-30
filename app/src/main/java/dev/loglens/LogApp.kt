package dev.loglens

import android.app.Application
import dev.loglens.capture.CaptureController
import dev.loglens.data.AppGraph
import dev.loglens.data.Prefs
import dev.loglens.data.Symbolizer
import dev.loglens.data.UiPresence
import dev.loglens.diag.SelfLog
import dev.loglens.shizuku.ShellRunner
import dev.loglens.service.CaptureService
import dev.loglens.util.versionCodeCompat

class LogApp : Application() {

    lateinit var prefs: Prefs
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        // 全局实例只在这里装一次：service / UI / 引擎都从 AppGraph 取，测试可注入替身
        AppGraph.install()
        // 命令后端与符号化都要在采集/界面之前就位：
        // 前者决定「现在能不能不经 Shizuku 直接读日志」，后者决定崩溃堆栈显示成什么样
        ShellRunner.init(this)
        Symbolizer.init(this)
        // 熄屏/后台省电：决定日志要不要进内存喂列表，必须在采集之前装好
        UiPresence.enabled = prefs.powerSaveQuiet
        UiPresence.install(this)
        CaptureController.init(this)
        CaptureService.ensureChannel(this)
        SelfLog.init(this)
        runCatching {
            val pi = packageManager.getPackageInfo(packageName, 0)
            SelfLog.i(
                "app",
                "启动 v${pi.versionName} (${pi.versionCodeCompat()}) " +
                    "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / API ${android.os.Build.VERSION.SDK_INT}"
            )
        }

        // 自动自授权：借 Shizuku（或 root）把 READ_LOGS + DUMP 授给本包，之后 Shizuku 被杀也能继续抓。
        // 这件事必须是自动的——它存在的全部意义就是「以后不用靠 Shizuku 活着」，
        // 让用户自己去设置页点一下，等于这件事永远不会发生。
        // 放在后台线程，失败（Shizuku 没起/没授权/ROM 拒绝）不影响启动。
        Thread {
            runCatching {
                // 有 root 时不需要这层（root 通道本身更强）；授过一次就不再重复，避免每次启动都跑一遍提权
                if (!ShellRunner.rootAvailable() && !ShellRunner.selfGrantEver() &&
                    (ShellRunner.shizukuReady() || ShellRunner.hasSelfReadLogs())
                ) {
                    val report = ShellRunner.selfGrantReadLogs(packageName)
                    SelfLog.i(
                        "perm",
                        "READ_LOGS 自授权：" + if (report.ok) "成功（经 ${report.via}）" else "未成功：" + report.detail
                    )
                }
            }
        }.apply { isDaemon = true; name = "self-grant" }.start()

        // 本应用自身崩溃也留档：外部目录落文件（无需 adb 也能导），并写进 Prefs 供首页展示
        val default = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val stamp = System.currentTimeMillis()
                val head = "thread=${thread.name}\ntime=$stamp\n\n" + throwable.stackTraceToString()
                // 先写进自身运行日志：用户反馈时导出这一个文件就能带上崩溃现场
                SelfLog.e("crash", "未捕获异常 thread=${thread.name}", throwable)
                // 外部目录可能拿不到（存储已卸载/未挂载）：两份写入各自兜底，
                // 外部目录失败不能挡住内部目录和 Prefs 里的崩溃记录
                getExternalFilesDir(null)?.let { external ->
                    runCatching {
                        val dir = java.io.File(external, "self_crash").apply { mkdirs() }
                        java.io.File(dir, "crash_$stamp.txt").writeText(head)
                    }
                }
                runCatching {
                    java.io.File(filesDir, "self_crash").apply { mkdirs() }
                        .let { java.io.File(it, "crash_$stamp.txt").writeText(head) }
                }
                if (::prefs.isInitialized) {
                    runCatching { prefs.setLastCrashSync(head.take(8000)) }
                }
            }
            default?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        lateinit var instance: LogApp
            private set
    }
}

