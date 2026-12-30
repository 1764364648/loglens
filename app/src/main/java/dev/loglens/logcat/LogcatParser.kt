package dev.loglens.logcat

import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel

/**
 * 解析 `logcat -v threadtime` 的输出。
 *
 * 正常行形如：
 * `10-27 14:03:22.123  1234  1250 I ActivityManager: Start proc 4321:com.tencent.mm/u0a123`
 */
object LogcatParser {

    /**
     * 年份推断的状态。
     *
     * logcat 的 threadtime 只给 MM-dd，没有年份，跨天/跨年占日志时按「单调不减」推：
     * 本月之后的月份视为去年，12 月→1 月进位到下一年。
     *
     * 这份状态**必须每路日志流各持一个**：主日志流和 events 流是两个线程同时解析，
     * 放在 object 上时 `@Synchronized` 只能保住原子性，语义仍会交叉污染——events 的
     * 日期和 main 的日期不同步时 `lastMonth` 会来回跳，跨年判断整段错位。
     */
    class Clock internal constructor() {

        private var lastYear = -1
        private var lastMonth = -1

        /**
         * 同一秒里几百行日志的 MM-dd 是同一个，日期补全结果也是同一个。
         * 原来每行都要 split + Calendar.getInstance() + String.format()（后者一次就是几微秒），
         * 高频刷屏时它是解析线程最大的固定开销之一。缓存上一次的输入/输出即可。
         */
        private var dateKey: String? = null
        private var dateOut: String = ""
        private var dateYear = -1
        private var dateMonth = -1

        internal fun reset() {
            synchronized(this) {
                lastYear = -1
                lastMonth = -1
                dateKey = null
            }
        }

        internal fun fullDate(mmdd: String): String = synchronized(this) {
            val cached = dateKey
            if (cached == mmdd && dateYear == lastYear && dateMonth == lastMonth) {
                dateOut
            } else {
                val parts = mmdd.split("-")
                val y3 = parts.getOrNull(0)?.toIntOrNull()
                val m3 = parts.getOrNull(1)?.toIntOrNull()
                // `-v year` 时 logcat 自己带了年份，直接用，不要再按「单调不减」猜一遍
                if (parts.size == 3 && y3 != null && m3 != null) {
                    lastYear = y3
                    lastMonth = m3
                    dateKey = mmdd
                    dateOut = mmdd
                    dateYear = y3
                    dateMonth = m3
                    mmdd
                } else {
                    val m = y3
                    if (m == null) {
                        mmdd
                    } else {
                        val d = parts.getOrNull(1) ?: "01"
                        val now = java.util.Calendar.getInstance()
                        val nowYear = now.get(java.util.Calendar.YEAR)
                        val nowMonth = now.get(java.util.Calendar.MONTH) + 1
                        val year = when {
                            lastYear < 0 -> if (m > nowMonth) nowYear - 1 else nowYear
                            m < lastMonth - 6 -> lastYear + 1
                            m > lastMonth + 6 -> lastYear - 1
                            else -> lastYear
                        }
                        lastYear = year
                        lastMonth = m
                        // 拼字符串代替 String.format：format 要解析格式串 + 走 Formatter，单次开销大得多
                        val out = year.toString() + "-" + m.toString().padStart(2, '0') + "-" +
                            d.padStart(2, '0')
                        dateKey = mmdd
                        dateOut = out
                        dateYear = lastYear
                        dateMonth = lastMonth
                        out
                    }
                }
            }
        }
    }

    /** 不传 clock 的调用方（单测、一次性解析）共用的默认状态 */
    private val defaultClock = Clock()

    fun resetClock() = defaultClock.reset()

    /**
     * tag 去重池。
     *
     * 一个进程的 tag 通常就一两百种，但每行都会新建一个 String。5000 行缓冲里
     * 重复的 tag 字符串能占掉相当一部分堆，还会让 GC 每次都多扫一堆短命对象。
     * 池化之后同一 tag 复用同一个实例，内存与 GC 都省。多路流是不同线程，用并发 Map。
     */
    private val tagPool = java.util.concurrent.ConcurrentHashMap<String, String>(256)

    private fun internTag(tag: String): String {
        if (tagPool.size > 4096) tagPool.clear()
        return tagPool.putIfAbsent(tag, tag) ?: tag
    }

    /** 手写解析的中间结果：不带 id，失败时不消耗 id，保证 id 连续 */
    private class Raw(
        val date: String,
        val time: String,
        val pid: Int,
        val tid: Int,
        val level: Char,
        val tag: String,
        val msg: String
    )

    /**
     * `logcat -v threadtime` 的手写解析：格式是定长 + 定分隔符，根本不需要正则。
     *
     * 原来每行跑一次 7 组捕获的大正则（外加 destructured 产生的中间数组），
     * 是解析线程最贵的一笔。这里按位置扫描，零正则、零临时对象，只在最后切 3 段子串。
     * 任何位置对不上就返回 null，交回正则路径兜底（brief 行、异常格式仍走原逻辑）。
     */
    private fun fastThreadtime(line: String): Raw? {
        val n = line.length
        var i = 0
        while (i < n && line[i] != ' ') i++
        val dateLen = i
        if (dateLen != 5 && dateLen != 10) return null
        for (k in 0 until dateLen) {
            val c = line[k]
            if (c != '-' && c !in '0'..'9') return null
        }
        if (line[dateLen - 3] != '-') return null
        if (dateLen == 10 && line[2] != '-') return null
        val date = line.substring(0, dateLen)

        while (i < n && line[i] == ' ') i++
        if (i + 12 > n) return null
        for (k in 0 until 12) {
            val c = line[i + k]
            val ok = when (k) {
                2, 5 -> c == ':'
                8 -> c == '.'
                else -> c in '0'..'9'
            }
            if (!ok) return null
        }
        val time = line.substring(i, i + 12)
        i += 12

        while (i < n && line[i] == ' ') i++
        val pidStart = i
        while (i < n && line[i] in '0'..'9') i++
        if (i == pidStart) return null
        val pid = line.substring(pidStart, i).toIntOrNull() ?: return null

        while (i < n && line[i] == ' ') i++
        val tidStart = i
        while (i < n && line[i] in '0'..'9') i++
        if (i == tidStart) return null
        val tid = line.substring(tidStart, i).toIntOrNull() ?: return null

        while (i < n && line[i] == ' ') i++
        if (i >= n) return null
        val lvl = line[i]
        if (lvl !in "VDIWEFA") return null
        i++

        while (i < n && line[i] == ' ') i++
        val tagStart = i
        var colon = -1
        while (i < n) {
            if (line[i] == ':') { colon = i; break }
            i++
        }
        if (colon < 0) return null
        var tagEnd = colon
        while (tagEnd > tagStart && line[tagEnd - 1] == ' ') tagEnd--
        val tagRaw = line.substring(tagStart, tagEnd)
        val tag = if (tagRaw.isEmpty()) "-" else internTag(tagRaw)

        var m = colon + 1
        if (m < n && line[m] == ' ') m++
        val msg = if (m < n) line.substring(m) else ""

        return Raw(date, time, pid, tid, lvl, tag, msg)
    }

    private val THREADTIME = Regex(
        "^((?:\\d{4}-)?\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFA])\\s+(.*?)\\s*:[ ]?(.*)$"
    )

    /** events buffer 的 brief 行：`10-27 14:03:22.123 I/am_proc_start( 1234): [0,4321,...]` */
    private val BRIEF = Regex(
        "^((?:\\d{4}-)?\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+([VDIWEFA])/(.*?)\\(\\s*(\\d+)\\)\\s*:[ ]?(.*)$"
    )

    // `-v year` 会在日期前多一个 `yyyy-`；不认它，整行就匹配不上，被当成上一行的续行
    private val DATE_PREFIX = Regex("^(?:\\d{4}-)?\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}")

    /** 行首的时间戳 + 级别，用来剥掉前缀后再看正文是不是一句崩溃头 */
    private val HEAD = Regex("^\\s*(?:\\d{4}-)?\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s+[VDIWEFA]\\s+")

    /**
     * 崩溃头的严格形态。
     *
     * 只用「以这几个短语开头」还不够：崩溃采集 SDK 自己会打
     * 「Native crash handler installed」，同样以 Native crash 开头，照样被算成崩溃。
     * 所以每条都收成完整形态 —— 系统打这些行时格式固定，业务日志模仿不来。
     *
     * `FATAL EXCEPTION` 后面必须跟冒号（`FATAL EXCEPTION: main`）；
     * `Fatal signal` / `signal N` 必须带信号号；`ANR in` 后面必须是进程名；
     * tombstone 头是三组以上的 `***`。
     *
     * 不含 `Force finishing activity`：这是 ActivityManager 主动结束一个 Activity
     * （切后台被杀、任务栈清理、用户划掉任务卡），每个应用每次退后台都可能来一行，
     * 和「崩溃」没有关系。以前把它当崩溃头，结果是「明明没崩，却记了 3 次崩溃」。
     *
     * 不包含 `Native crash`：这条只有墓碑文件里才有，logcat 里出现的基本都是 SDK 自述。
     */
    private val CRASH_HEAD = listOf(
        Regex("^FATAL EXCEPTION\\s*:", RegexOption.IGNORE_CASE),
        Regex("^Fatal signal \\d+ \\(SIG", RegexOption.IGNORE_CASE),
        Regex("^signal \\d+ \\(SIG", RegexOption.IGNORE_CASE),
        Regex("^ANR in \\S", RegexOption.IGNORE_CASE),
        Regex("^\\*\\*\\* \\*\\*\\*", RegexOption.IGNORE_CASE),
        Regex("^Abort message\\s*:", RegexOption.IGNORE_CASE)
    )

    /** 正文是否本身就是一句崩溃头（大小写不敏感） */
    private fun isCrashHead(body: String): Boolean {
        val b = body.trimStart()
        if (b.isEmpty()) return false
        return CRASH_HEAD.any { it.matchAt(b, 0) != null }
    }

    /** 已知级别的行：级别必须到 ERROR 以上，且正文以崩溃头开头 */
    fun isCrash(level: LogLevel, message: String): Boolean =
        level.priority >= LogLevel.ERROR.priority && isCrashHead(message)

    /** 级别未知的原始行：剥掉时间戳后只看正文开头，宁可认它也不能整行 contains */
    fun isCrash(line: String): Boolean = isCrashHead(HEAD.replaceFirst(line, ""))

    fun startsWithTimestamp(line: String): Boolean = DATE_PREFIX.containsMatchIn(line)

    /**
     * @param clock 年份推断状态，由调用方按日志流各持一个；不传则共用默认状态。
     *   放在 `nextId` 前面，是为了让 `parse(line) { ... }` 这种尾随 lambda 写法仍然成立。
     * @param nextId id 分配器，单测里直接给自增值
     * @return 解析结果；无法解析且不像新行时返回 null（调用方按续行处理）
     */
    fun parse(line: String, clock: Clock = defaultClock, nextId: () -> Long): LogEntry? {
        fastThreadtime(line)?.let { r ->
            val level = LogLevel.fromChar(r.level)
            return LogEntry(
                id = nextId(),
                time = (clock.fullDate(r.date) + " " + r.time).trim(),
                pid = r.pid,
                tid = r.tid,
                level = level,
                tag = r.tag,
                message = r.msg,
                isCrash = isCrash(level, r.msg)
            )
        }
        THREADTIME.find(line)?.let { m ->
            val (date, time, pid, tid, lvl, tag, msg) = m.destructured
            val level = LogLevel.fromChar(lvl[0])
            return LogEntry(
                id = nextId(),
                time = "${clock.fullDate(date)} $time".trim(),
                pid = pid.toIntOrNull() ?: 0,
                tid = tid.toIntOrNull() ?: 0,
                level = level,
                tag = tag.trim().let { if (it.isEmpty()) "-" else internTag(it) },
                message = msg,
                isCrash = isCrash(level, msg)
            )
        }
        BRIEF.find(line)?.let { m ->
            val (date, time, lvl, tag, pid, msg) = m.destructured
            return LogEntry(
                id = nextId(),
                time = "${clock.fullDate(date)} $time".trim(),
                pid = pid.toIntOrNull() ?: 0,
                tid = 0,
                level = LogLevel.fromChar(lvl[0]),
                tag = tag.trim().ifEmpty { "events" },
                message = msg,
                isCrash = isCrash(LogLevel.fromChar(lvl[0]), msg)
            )
        }
        if (startsWithTimestamp(line)) {
            // 有时间戳但格式不认识：当作原始行，避免误并入上一条
            return LogEntry(
                id = nextId(),
                time = "",
                pid = 0,
                tid = 0,
                level = LogLevel.RAW,
                tag = "raw",
                message = line,
                isCrash = isCrash(line),
                isRaw = true
            )
        }
        return null
    }
}
