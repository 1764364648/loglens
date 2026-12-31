package dev.loglens.data

/**
 * 手写依赖入口：进程里唯一的几个可变状态从这里取。
 *
 * 不为引入框架，只为把「谁在用全局状态」变成一行显式代码：
 * UI / Service / 采集引擎都从 [logs]、[procs] 拿实例，测试里可以
 * `AppGraph.install(LogRepository(), ProcNames { _, _ -> fakeResult })` 注入替身，
 * 不必再清 object 的静态字段。
 */
object AppGraph {

    @Volatile
    lateinit var logs: LogRepository
        private set

    @Volatile
    lateinit var procs: ProcNames
        private set

    /**
     * 日志通路被系统限制时的那句结论（荣耀/华为 AP 日志关闭等）。
     *
     * 采集引擎自己知道这件事（`LogcatEngine.apBlocked` + 具体 hint），
     * 但 MCP 的 `loglens_status` 拿不到引擎实例，于是实测出现最坏的一种状态：
     * 系统正在丢弃所有日志、窗口里只有本应用自己写的 10 行诊断，
     * status 却照报 `capturing=true` +「采集还在补启动前的历史，这不是数据丢了」。
     * 把这个结论放到全局，让所有读状态的地方都能如实说。
     */
    @Volatile
    var logChannelBlockHint: String? = null

    /** 幂等安装；重复调用（例如测试之间）直接换成新的实例 */
    fun install(
        logs: LogRepository = LogRepository(),
        procs: ProcNames = ProcNames()
    ) {
        this.logs = logs
        this.procs = procs
    }
}
