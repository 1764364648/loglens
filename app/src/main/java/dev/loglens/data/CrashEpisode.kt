package dev.loglens.data

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 一次崩溃事件：从「崩溃前发生了什么」到「堆栈打完」的整段。
 *
 * 之所以要有这一层：`LogEntry.isCrash` 只是行级布尔，它不告诉你「这十几行是一件事、
 * 属于哪个 pid、从哪到哪」。让用户自己去挑哪几行是崩溃，等于要求他先会看日志——
 * 而他打开 AI 正是因为不会看。所以由工具切好，用户只点「分析这个崩溃」。
 */
data class CrashEpisode(
    /** 在传入列表里的起始下标（含崩溃前的上下文） */
    val from: Int,
    /** 结束下标（含） */
    val to: Int,
    /** 崩溃首行下标 */
    val headIdx: Int,
    /** 异常签名，如 java.lang.NullPointerException */
    val sig: String,
    val kind: Kind,
    val pid: Int,
    /** 事件本体行数（不含前置上下文） */
    val bodyLines: Int,
    /** 同一签名在整份列表里出现过几次 */
    val repeats: Int,
    val time: String
) {
    enum class Kind { JAVA, ANR, NATIVE, UNKNOWN }

    /** 给界面用的一句话标题 */
    val title: String
        get() = when (kind) {
            Kind.ANR -> "ANR：$sig"
            Kind.NATIVE -> "Native 崩溃：$sig"
            Kind.JAVA -> sig
            Kind.UNKNOWN -> "崩溃：$sig"
        }
}

object CrashEpisodes {

    private const val LOOKAHEAD_MS = 1500L
    private const val LOOKBEHIND_MS = 2000L
    private const val NEAR_MS = 500L
    /** 相邻崩溃标记行并进同一组的最大时间差（同一次 native 崩溃的多行头） */
    private const val MERGE_MS = 2000L
    /** tombstone 块内「不看 pid 也吸收」的时间间隙 */
    private const val BLOCK_GAP_MS = 300L
    private const val MAX_TAIL = 40
    private const val MAX_HEAD = 15

    private val FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    /** 只有时分秒、没有日期的行（`01:47:33` / `01:47:33.123`） */
    private val TIME_ONLY = Regex("^\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,3})?$")
    private val EXCEPTION = Regex(
        """([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*\.(?:[A-Za-z_$][\w$]*Exception|[A-Za-z_$][\w$]*Error))"""
    )

    /**
     * 从时间正序的列表里切出所有崩溃事件。
     *
     * 切法是「向下吸堆栈、向上吸前因」：向下吸收续行与同 pid 的紧邻行，
     * 向上吸收 2 秒内同 pid 的行（崩溃前的最后几条，通常就是触发点）。
     */
    fun scan(lines: List<LogEntry>): List<CrashEpisode> {
        if (lines.size < 1) return emptyList()
        val ts = LongArray(lines.size) { parseTime(lines[it].time) }
        val raw = ArrayList<CrashEpisode>()

        var i = 0
        while (i < lines.size) {
            if (!lines[i].isCrash) {
                i++
                continue
            }
            val pid = lines[i].pid
            var end = i
            while (end + 1 < lines.size && end - i < MAX_TAIL) {
                val n = end + 1
                val e = lines[n]
                if (e.isCrash) {
                    // 同一次 native 崩溃在 logcat 里是连续几行崩溃标记：tombstone 的 `*** ***` 头、
                    // `signal 6 (SIGABRT)`、`Abort message: ...` 各自都会被 isCrash 判中。
                    // 原来遇到下一个 isCrash 一律 break，于是一次崩溃被切成 2~3 个独立的「崩溃」，
                    // 真机上实测：同一 pid、同一毫秒出现三条不同签名的崩溃，看起来像崩了三次。
                    //
                    // 这里不再要求 pid 相同：tombstone 头那几行的 pid 常为 0 或与主进程行不一致，
                    // 按 pid 卡会把同一块又拆开。只按时间紧邻（≤2s）判断。
                    if (within(ts, end, n, MERGE_MS)) {
                        end = n
                        continue
                    }
                    break
                }
                val samePid = pid <= 0 || e.pid == pid
                val cont = e.isContinuation && samePid
                val near = samePid && within(ts, end, n, LOOKAHEAD_MS)
                // tombstone 块中间的 Build fingerprint / pid: / ABI: 等行 pid 与崩溃进程对不上，
                // 按 pid 卡会把它排除掉、块在后面那行就断了。时间极近（≤300ms）时不论 pid 都吸收。
                val tight = within(ts, end, n, BLOCK_GAP_MS)
                if (cont || near || tight) end = n else break
            }

            var start = i
            while (start > 0 && i - start < MAX_HEAD) {
                val p = lines[start - 1]
                if (p.isCrash) break
                val samePid = pid > 0 && p.pid == pid
                val near = within(ts, start, start - 1, if (samePid) LOOKBEHIND_MS else NEAR_MS)
                if (near) start-- else break
            }

            // 本体尾部常挂一行「空消息的续行」（`·/AndroidRuntime: ` 这种）：
            // 实测 list_crashes 报「本体 28 行」，点进去第 28 行是空的，
            // 读起来像多收了一条不属于崩溃的内容。裁剪时至少保留崩溃头这一行。
            // 注意 i = end + 1 仍按原 end 前进，否则会把裁掉的空行再扫一遍、切出重复组。
            var trimmedEnd = end
            while (trimmedEnd > i && lines[trimmedEnd].message.isBlank()) trimmedEnd--
            val body = lines.subList(i, trimmedEnd + 1)
            raw.add(
                CrashEpisode(
                    from = start,
                    to = trimmedEnd,
                    headIdx = i,
                    sig = signatureOf(body),
                    kind = kindOf(body),
                    pid = pid,
                    bodyLines = body.size,
                    repeats = 1,
                    time = lines[i].time
                )
            )
            i = end + 1
        }

        if (raw.isEmpty()) return emptyList()
        val counts = raw.groupingBy { it.sig }.eachCount()
        return raw.map { it.copy(repeats = counts[it.sig] ?: 1) }
    }

    /**
     * 崩溃签名：整块往下扫，取第一个像 `xxxException` / `xxxError` 的。
     *
     * 不能只看首行——首行通常是 `FATAL EXCEPTION: main`，里面没有类名，
     * 两种不同崩溃会被认成同一种（这个错是单测抓出来的）。
     */
    fun signatureOf(block: List<LogEntry>): String {
        block.forEach { e ->
            EXCEPTION.find(e.message)?.let { return it.value }
        }
        // native / ANR 没有 Java 异常名，退回信号名或首行
        block.forEach { e ->
            Regex("""signal \d+ \(SIG\w+\)""").find(e.message)?.let { return it.value }
            if (e.message.startsWith("ANR in ")) return e.message.substringAfter("ANR in ").substringBefore(',').trim()
        }
        val head = block.firstOrNull()?.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        return head.take(100)
    }

    fun kindOf(block: List<LogEntry>): CrashEpisode.Kind {
        block.forEach { e ->
            val m = e.message
            if (m.startsWith("ANR in ")) return CrashEpisode.Kind.ANR
            if (m.contains("Fatal signal") || m.contains("Native crash") ||
                m.startsWith("*** *** ***") || m.contains("signal 11 (SIGSEGV)")
            ) {
                return CrashEpisode.Kind.NATIVE
            }
            if (m.contains("FATAL EXCEPTION")) return CrashEpisode.Kind.JAVA
        }
        return CrashEpisode.Kind.UNKNOWN
    }

    private fun within(ts: LongArray, a: Int, b: Int, limitMs: Long): Boolean {
        val ta = ts[a]
        val tb = ts[b]
        // 时间解析不出来时按「近」处理，行数上限会兜住
        if (ta <= 0 || tb <= 0) return true
        return kotlin.math.abs(tb - ta) <= limitMs
    }

    /**
     * 时间解析不了就没有判据可用（[within] 会退回「总是近」），合并与时间窗全部失效。
     *
     * **实测踩过的坑**：logcat 原生时间戳是 `12-30 22:24:09.033` —— 没有年份。
     * 原来只按 `yyyy-MM-dd HH:mm:ss.SSS` 解析，必然失败返回 -1，于是：
     * `within` 恒为 true（同一次 native 崩溃照样被拆成两三组），
     * 崩溃前因的时间窗也形同虚设（12-30 的崩溃下面挂 12-29 的堆栈）。
     * 现在补当前年份再解析；跨年那几天会差一年，但块内只做相对比较，影响可以忽略。
     */
    fun parseTime(t: String): Long {
        if (t.isBlank()) return -1L
        val s = t.trim()
        val zone = ZoneId.systemDefault()
        fun parse(x: String): Long? = runCatching {
            LocalDateTime.parse(x, FMT).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()

        parse(s)?.let { return it }
        val year = LocalDate.now().year
        val now = System.currentTimeMillis()
        // logcat 的原生时间戳不带年份，只能补「当年」。跨年那一刻（1-1 00:0x 正在读
        // 12-31 23:5x）补当年会落到未来一整年，`session_crashes` 的 `>= startedAt` 立刻为真，
        // 昨天的崩溃就被算成「本次会话崩溃」。补完若比现在超前 10 分钟以上，按去年算。
        for (y in intArrayOf(year, year - 1)) {
            val cand = parse("$y-$s") ?: (if (!s.contains('.')) parse("$y-$s.000") else null)
            if (cand != null && cand <= now + 600_000L) return cand
        }
        // 再退一层：有些行**连日期都没有**，只有 `01:47:33` 这种纯时间
        // （events/brief 缓冲里解析不出日期时会退化成这样）。原来这里一律 -1，
        // 于是 loglens_status 的 window_note 报「时间戳解析不出」，而窗口明明只覆盖 2 秒、
        // 不可能是别的日子。按「今天」补日期；和补年一样，超前 10 分钟以上算昨天。
        val timeOnly = TIME_ONLY.matchEntire(s)
        if (timeOnly != null) {
            val hms = if (s.contains('.')) s else "$s.000"
            for (d in listOf(LocalDate.now(), LocalDate.now().minusDays(1))) {
                val mmdd = String.format(java.util.Locale.US, "%02d-%02d", d.monthValue, d.dayOfMonth)
                val cand = parse("${d.year}-$mmdd $hms")
                if (cand != null && cand <= now + 600_000L) return cand
            }
        }
        return -1L
    }
}
