package dev.loglens.data

/**
 * 日志级别。RAW 用于无法解析的原始行（如 events buffer 的 brief 格式）。
 */
enum class LogLevel(val letter: String, val priority: Int) {
    VERBOSE("V", 0),
    DEBUG("D", 1),
    INFO("I", 2),
    WARN("W", 3),
    ERROR("E", 4),
    FATAL("F", 5),
    ASSERT("A", 5),
    RAW("·", -1);

    companion object {
        fun fromChar(c: Char): LogLevel = when (c) {
            'V' -> VERBOSE
            'D' -> DEBUG
            'I' -> INFO
            'W' -> WARN
            'E' -> ERROR
            'F' -> FATAL
            'A' -> ASSERT
            else -> RAW
        }
    }
}

data class LogEntry(
    val id: Long,
    val time: String,
    val pid: Int,
    val tid: Int,
    val level: LogLevel,
    val tag: String,
    val message: String,
    val isCrash: Boolean = false,
    /** 多行日志的续行 */
    val isContinuation: Boolean = false,
    /** 未解析的原始行 */
    val isRaw: Boolean = false,
    /**
     * 来自「开始捕获之前」的历史日志。
     *
     * 历史整段落盘之后，尾部一段会被解进内存窗口给界面显示。这些行如果本身是崩溃
     * （上次运行留下的 FATAL EXCEPTION），照样要染色、照样能被 is:crash 筛出来，
     * 但绝不能算进「本次会话崩溃」、不能触发崩溃通知与归档——那是过去发生的事。
     */
    val isHistorical: Boolean = false,
    /**
     * 这一行是从 logd 帧头里读到的 logged uid（liblog 直读才有，子进程通道一律 -1）。
     *
     * 自授权通道下 `ps` 只能看见本应用，pid→包名表几乎是空的，于是 `package:` 过滤
     * 对别人的应用永远 0 命中——真机实测窗口 498 行全是 SystemUI 的，`package:com.android.systemui`
     * 却一条都不匹配。日志行自己带着 uid，配合 PackageManager 反查包名就能绕开 ps。
     */
    val uid: Int = -1
) {
    /** 本次会话里真的发生的崩溃：历史回放的不算 */
    val isLiveCrash: Boolean get() = isCrash && !isHistorical
    /**
     * 命中的内置问题规则位掩码（第 i 位对应 IssueRules.builtin[i]），0 表示没命中。
     *
     * 每条日志只算一次、算完就缓存：UI 每 160ms 刷一遍列表时只读这个 int，
     * 不再对整缓冲重跑 11 条正则（那是主线程 60% + GC 40% 的来源）。
     * 只在 UI 线程读，用 NONE 模式省掉同步开销。
     */
    val issueMask: Int by lazy(LazyThreadSafetyMode.NONE) { IssueRules.maskOf(tag, message) }

    fun matches(query: String): Boolean {
        if (query.isBlank()) return true
        return message.contains(query, ignoreCase = true) ||
            tag.contains(query, ignoreCase = true) ||
            time.contains(query, ignoreCase = true)
    }
}
