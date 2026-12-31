package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 片段裁剪与脱敏：这两件事直接决定「用户会不小心把什么发出去」，必须锁住。 */
class LogSegmentTest {

    private fun e(id: Long, msg: String, level: LogLevel = LogLevel.INFO) = LogEntry(
        id = id,
        time = "11-28 10:00:00.000",
        pid = 100,
        tid = 1,
        level = level,
        tag = "T",
        message = msg
    )

    @Test
    fun `选中行按时间正序裁成带行号的片段`() {
        val lines = (1L..5L).map { e(it, "msg $it") }
        val seg = LogSegment.build(lines, setOf(3L, 4L), context = 0, redactOn = false)
        assertEquals(2, seg.lines.size)
        assertEquals(listOf(3L, 4L), seg.ids)
        // 行前缀用的是**全局行 id**，不是片段内序号：AI 引的 Lnn 必须和手机列表同一个坐标，
        // 否则「按同一个编号找到那一行」这句话就是假的（LogSegment 第 370~378 行有原委）。
        assertTrue(seg.lines[0].startsWith("L3 | "))
        assertTrue(seg.lines[1].startsWith("L4 | "))
        assertTrue(seg.text.contains("msg 3"))
        assertTrue(seg.text.contains("msg 4"))
    }

    @Test
    fun `上下文向外扩行但不越过边界`() {
        val lines = (1L..5L).map { e(it, "m$it") }
        val head = LogSegment.build(lines, setOf(1L), context = 2, redactOn = false)
        assertEquals(listOf(1L, 2L, 3L), head.ids)

        val tail = LogSegment.build(lines, setOf(5L), context = 2, redactOn = false)
        assertEquals(listOf(3L, 4L, 5L), tail.ids)
    }

    @Test
    fun `空选择或空日志返回空片段`() {
        val lines = listOf(e(1, "a"))
        assertTrue(LogSegment.build(lines, emptySet(), 0).text.isEmpty())
        assertTrue(LogSegment.build(emptyList(), setOf(1L), 0).text.isEmpty())
    }

    @Test
    fun `崩溃头行带双箭头标记而堆栈续行不带`() {
        val lines = listOf(
            LogEntry(1, "11-28 10:00:00.000", 100, 1, LogLevel.ERROR, "AndroidRuntime",
                "FATAL EXCEPTION: main", isCrash = true),
            LogEntry(2, "11-28 10:00:00.001", 100, 1, LogLevel.ERROR, "AndroidRuntime",
                "java.lang.NullPointerException", isContinuation = true),
            LogEntry(3, "11-28 10:00:00.002", 100, 1, LogLevel.ERROR, "AndroidRuntime",
                "    at a.b(C.kt:9)", isContinuation = true)
        )
        val seg = LogSegment.build(lines, setOf(1L, 2L, 3L), redactOn = false)
        assertEquals(1, seg.crashHeads)
        // 标记紧跟在行号后面，在正文（含时间戳）之前
        assertTrue(seg.lines[0].startsWith("L1 | >> "))
        assertTrue(seg.lines[0].contains("FATAL EXCEPTION"))
        // 续行是同一个崩溃的堆栈，不该被标成第二个崩溃头
        assertFalse(seg.lines[1].contains(">>"))
        assertFalse(seg.lines[2].contains(">>"))
    }

    @Test
    fun `普通日志片段没有崩溃头标记`() {
        val lines = (1L..3L).map { e(it, "普通 msg $it") }
        val seg = LogSegment.build(lines, setOf(1L, 2L, 3L), redactOn = false)
        assertEquals(0, seg.crashHeads)
        assertFalse(seg.text.contains(">>"))
    }

    @Test
    fun `筛选视图只剩崩溃行时用全量补齐崩溃前因`() {
        fun t(n: Long) = "2026-11-28 10:00:00.00$n"
        val full = listOf(
            LogEntry(1, t(1), 100, 1, LogLevel.WARN, "ActivityManager", "low memory, killing pid 100"),
            LogEntry(2, t(2), 100, 1, LogLevel.INFO, "Cart", "restore from background: cart is null"),
            LogEntry(3, t(3), 100, 1, LogLevel.ERROR, "AndroidRuntime", "FATAL EXCEPTION: main", isCrash = true),
            LogEntry(4, t(4), 100, 1, LogLevel.ERROR, "AndroidRuntime", "java.lang.NullPointerException", isContinuation = true),
            LogEntry(5, t(5), 100, 1, LogLevel.ERROR, "AndroidRuntime", "    at a.b(C.kt:9)", isContinuation = true)
        )
        // 用户搜了 is:crash，视图里只剩崩溃行和堆栈
        val filtered = full.filter { it.id >= 3 }
        val eps = CrashEpisodes.scan(filtered)
        assertEquals(1, eps.size)

        // 不补池：前因确实丢了
        val bare = LogSegment.buildEpisode(filtered, eps[0], redactOn = false)
        assertFalse(bare.text.contains("low memory"))
        assertFalse(bare.text.contains("cart is null"))

        // 给全量池：前因补回来
        val widened = LogSegment.buildEpisode(filtered, eps[0], redactOn = false, contextPool = full)
        assertTrue(widened.text.contains("low memory"))
        assertTrue(widened.text.contains("cart is null"))
        assertTrue(widened.text.contains("FATAL EXCEPTION"))
        assertEquals(5, widened.lines.size)
        assertEquals(1, widened.crashHeads)
    }

    @Test
    fun `磁盘历史行用 H 前缀且不参与回跳`() {
        val seg = PreparedSegment(
            lines = listOf("L1 | >> FATAL EXCEPTION: main"),
            text = "L1 | >> FATAL EXCEPTION: main",
            rawChars = 32,
            redacted = true,
            ids = listOf(5L)
        )
        val hist = LogEntry(
            id = -1, time = "2026-12-30 12:59:59.900", pid = 17141, tid = 1,
            level = LogLevel.WARN, tag = "ActivityManager", message = "low memory"
        )
        val merged = seg.withHistory(listOf(hist))

        assertEquals(2, merged.lines.size)
        assertEquals(1, merged.historyLines)
        // H 前缀和正文 L 分开编号，引 L1 时不会指到历史行
        assertTrue(merged.lines[0].startsWith("H1 | "))
        assertTrue(merged.lines[1].startsWith("L1 | "))
        // 历史行在内存列表里不存在，id 填 -1，点结论跳不过去也不该跳错
        assertEquals(-1L, merged.ids[0])
        assertEquals(5L, merged.ids[1])
        assertTrue(merged.text.contains("low memory"))
    }

    @Test
    fun `没有历史行时不改变片段`() {
        val seg = PreparedSegment(listOf("L1 | x"), "L1 | x", 5, true, listOf(1L))
        assertEquals(seg, seg.withHistory(emptyList()))
    }

    @Test
    fun `池里找不到崩溃头时保持原样不瞎补`() {
        fun t(n: Long) = "2026-11-28 10:00:00.00$n"
        val view = listOf(
            LogEntry(3, t(3), 100, 1, LogLevel.ERROR, "AndroidRuntime", "FATAL EXCEPTION: main", isCrash = true),
            LogEntry(4, t(4), 100, 1, LogLevel.ERROR, "AndroidRuntime", "java.lang.NullPointerException", isContinuation = true)
        )
        val otherPool = listOf(
            LogEntry(99, t(9), 200, 1, LogLevel.INFO, "Other", "unrelated")
        )
        val eps = CrashEpisodes.scan(view)
        val seg = LogSegment.buildEpisode(view, eps[0], redactOn = false, contextPool = otherPool)
        assertEquals(2, seg.lines.size)
        assertFalse(seg.text.contains("unrelated"))
    }

    @Test
    fun `脱敏打掉 key 邮箱 手机号 长串`() {
        val s = LogSegment.redact(
            "api_key=sk-abcdefgh12345678 user a@b.com phone 13812345678 id abcdef0123456789ab"
        )
        assertFalse(s.contains("sk-abcdefgh12345678"))
        assertFalse(s.contains("a@b.com"))
        assertFalse(s.contains("13812345678"))
        assertFalse(s.contains("abcdef0123456789ab"))
        assertTrue(s.contains("<已脱敏>"))
        assertTrue(s.contains("<邮箱>"))
        assertTrue(s.contains("<手机号>"))
    }

    @Test
    fun `脱敏不碰普通日志行`() {
        val s = "D/OkHttp( 1234): GET https://api.example.com/v1/items 200 in 45ms"
        assertEquals(s, LogSegment.redact(s))
    }

    @Test
    fun `关闭脱敏时原文原样进片段`() {
        val seg = LogSegment.build(
            listOf(e(1, "token=abcd1234efgh5678")), setOf(1L), 0, redactOn = false
        )
        assertTrue(seg.text.contains("abcd1234efgh5678"))
        assertFalse(seg.text.contains("<已脱敏>"))
    }

    // ── 去重 ─────────────────────────────────────────────────

    @Test
    fun `连续刷屏折叠成一条并标注次数`() {
        val lines = (1L..6L).map { e(it, "heartbeat tick") }
        val seg = LogSegment.build(lines, (1L..6L).toSet(), 0, redactOn = false)
        // 第一行保留 + 一行折叠说明
        assertEquals(2, seg.lines.size)
        assertEquals(5, seg.collapsedLines)
        assertTrue(seg.text.contains("又连续出现 5 次"))
        assertTrue(seg.lines[0].startsWith("L1 | "))
    }

    @Test
    fun `同一崩溃第二次只留指向首次的引用`() {
        val boom = "java.lang.NullPointerException: boom"
        val lines = listOf(
            c(1, "FATAL EXCEPTION: main", crash = true),
            c(2, boom, cont = true),
            c(3, "\tat com.x.Y.z(Y.kt:1)", cont = true),
            e(4, "别的事情"),
            c(5, "FATAL EXCEPTION: main", crash = true),
            c(6, boom, cont = true),
            c(7, "\tat com.x.Y.z(Y.kt:1)", cont = true)
        )
        val seg = LogSegment.build(lines, lines.map { it.id }.toSet(), 0, redactOn = false)
        // 第一次 3 行 + 普通 1 行 + 引用 1 行
        assertEquals(5, seg.lines.size)
        assertTrue(seg.text.contains("同一崩溃第 2 次"))
        assertTrue(seg.text.contains("与 L1 那次完全相同"))
        assertEquals(1, seg.crashKinds)
    }

    @Test
    fun `不同崩溃各自完整保留`() {
        val lines = listOf(
            c(1, "FATAL EXCEPTION: main", crash = true),
            c(2, "java.lang.IllegalStateException: a", cont = true),
            c(3, "FATAL EXCEPTION: main", crash = true),
            c(4, "java.lang.OutOfMemoryError: b", cont = true)
        )
        val seg = LogSegment.build(lines, lines.map { it.id }.toSet(), 0, redactOn = false)
        assertEquals(4, seg.lines.size)
        assertEquals(0, seg.collapsedLines)
        assertEquals(2, seg.crashKinds)
        assertTrue(seg.text.contains("IllegalStateException"))
        assertTrue(seg.text.contains("OutOfMemoryError"))
    }

    @Test
    fun `关掉折叠时原样发送`() {
        val lines = (1L..6L).map { e(it, "same") }
        val seg = LogSegment.build(lines, (1L..6L).toSet(), 0, redactOn = false, dedupe = false)
        assertEquals(6, seg.lines.size)
        assertEquals(0, seg.collapsedLines)
    }

    // ── 多种崩溃一起发 ───────────────────────────────────────

    @Test
    fun `一次分析带上多种不同崩溃`() {
        val lines = crashPair(1, 1, "java.lang.IllegalStateException: a") +
            crashPair(3, 20, "java.lang.OutOfMemoryError: b")
        val seg = LogSegment.buildEpisodes(lines, CrashEpisodes.scan(lines), redactOn = false)
        assertTrue(seg.text.contains("本次共 2 种崩溃"))
        assertTrue(seg.text.contains("崩溃 1/2"))
        assertTrue(seg.text.contains("崩溃 2/2"))
        assertTrue(seg.text.contains("IllegalStateException"))
        assertTrue(seg.text.contains("OutOfMemoryError"))
        assertEquals(2, seg.crashKinds)
        // 段与段之间行号连续，AI 引用的 Lnn 在全文里都能找到。
        // 前缀是全局 id：第一段从 id=1 起，所以第一个 L 号是 L1；第二段 id 从 3 起。
        assertTrue(seg.lines.any { it.startsWith("L1 | ") })
        assertTrue(seg.lines.any { it.startsWith("L3 | ") })
    }

    @Test
    fun `同一签名只保留最新一次但标注次数`() {
        val lines = crashPair(1, 1, "java.lang.NullPointerException: boom") +
            crashPair(3, 30, "java.lang.NullPointerException: boom")
        val seg = LogSegment.buildEpisodes(lines, CrashEpisodes.scan(lines), redactOn = false)
        assertTrue(seg.text.contains("本次共 1 种崩溃"))
        assertEquals(1, seg.crashKinds)
        assertTrue(seg.text.contains("同签名共 2 次"))
    }

    /** 造一次崩溃：FATAL 主行 + 异常续行 */
    private fun crashPair(id: Long, sec: Int, exception: String): List<LogEntry> {
        val time = "2026-12-29 00:00:" + "%02d".format(sec) + ".000"
        return listOf(
            LogEntry(id, time, 100, 1, LogLevel.FATAL, "AndroidRuntime", "FATAL EXCEPTION: main", isCrash = true),
            LogEntry(id + 1, time, 100, 1, LogLevel.ERROR, "AndroidRuntime", exception, isContinuation = true)
        )
    }

    private fun c(id: Long, msg: String, cont: Boolean = false, crash: Boolean = false) = LogEntry(
        id = id,
        time = "11-28 10:00:00.000",
        pid = 100,
        tid = 1,
        level = if (crash) LogLevel.FATAL else LogLevel.ERROR,
        tag = "AndroidRuntime",
        message = msg,
        isCrash = crash,
        isContinuation = cont
    )
    @Test
    fun `没崩溃时自动挑最近的 ERROR 行，不用用户手勾`() {
        // 入参按新→旧：id 1 最新
        val lines = listOf(
            e(1, "ok"),
            e(2, "boom", LogLevel.ERROR),
            e(3, "warn", LogLevel.WARN),
            e(4, "boom again", LogLevel.ERROR)
        )
        val pick = LogSegment.autoPick(lines)
        assertEquals(setOf(2L, 4L), pick.ids)
        assertEquals(2, pick.total)
        assertTrue(pick.label.contains("ERROR"))
    }

    @Test
    fun `没有 ERROR 时退到 WARN`() {
        val lines = listOf(e(1, "a"), e(2, "w", LogLevel.WARN), e(3, "i"))
        val pick = LogSegment.autoPick(lines)
        assertEquals(setOf(2L), pick.ids)
        assertTrue(pick.label.contains("WARN"))
    }

    @Test
    fun `连 WARN 都没有时退回最近若干行原文`() {
        val lines = (1L..10L).map { e(it, "m$it") }
        val pick = LogSegment.autoPick(lines, limit = 4)
        assertEquals(setOf(1L, 2L, 3L, 4L), pick.ids)
        assertTrue(pick.label.contains("原文"))
    }
}
