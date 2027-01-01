package dev.loglens.logcat

/**
 * 「要不要启用 liblog 直读」这一个开关的落点。
 *
 * 为什么单拎一个 object：LogcatEngine 是普通 class（每个采集会话一个实例），
 * 而「强制走子进程」这件事是进程级策略（设置页 / CI 预置 prefs 决定），
 * 挂在实例上既灌不进去、也留不住。放在这里，谁都能读写，语义也清楚。
 *
 * 背景（真模拟器实测，android-33 google_apis）：
 * 直读通道会「静默空转」——channel=NATIVE、native=1、引擎在跑，但 Diag.scanned 恒为 -1、
 * 窗口十几秒只涨十几行、崩溃保留区永远空；同一台机器上 recheck_channel 用 logcat
 * 子进程却能实读通过。所以需要一个显式开关把通道锁死成子进程，
 * 既能验 MCP 的内容层，也能在真机上做 A/B 对照。
 */
object NativeReadPolicy {

    /** true = 不启用直读，一律走 logcat 子进程 */
    @Volatile
    var disabled: Boolean = false
}
