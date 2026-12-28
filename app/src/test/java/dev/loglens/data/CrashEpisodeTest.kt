package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 崩溃事件切分：用户不该知道哪几行是崩溃，切错了整个 AI 分析就是错的，所以这块要锁住。 */
class CrashEpisodeTest {

    private fun t(sec: Int, ms: Int = 0) = "2026-12-29 00:00:" + "%02d".format(sec) + "." + "%03d".format(ms)

    private fun e(
        id: Long,
        sec: Int,
        msg: String,
        pid: Int = 100,
        crash: Boolean = false,
        cont: Boolean = false,
        ms: Int = 0
    ) = LogEntry(
        id = id,
        time = t(sec, ms),
        pid = pid,
        tid = 1,
        level = if (crash) LogLevel.FATAL else LogLevel.INFO,
        tag = "T",
        message = msg,
        isCrash = crash,
        isContinuation = cont
    )

    @Test
    fun `切出一次崩溃并带上前后上下文`() {
        val lines = listOf(
            e(1, 0, "普通日志 A"),
            e(2, 0, "普通日志 B", ms = 500),
            e(3, 1, "FATAL EXCEPTION: main", crash = true),
            e(4, 1, "java.lang.NullPointerException: boom", cont = true),
            e(5, 1, "\tat com.x.Y.z(Y.kt:1)", cont = true),
            e(6, 1, "崩溃后的收尾日志", ms = 200),
            e(7, 10, "十秒后的无关日志")
        )
        val eps = CrashEpisodes.scan(lines)
        assertEquals(1, eps.size)
        val ep = eps[0]
        assertEquals(2, ep.headIdx)
        assertEquals(0, ep.from)          // 向上吃到 2 秒内同 pid
        assertEquals(5, ep.to)            // 向下吃到堆栈与紧邻行
        assertEquals(4, ep.bodyLines)     // 本体 2..5
        assertEquals("java.lang.NullPointerException", ep.sig)
        assertEquals(CrashEpisode.Kind.JAVA, ep.kind)
        assertEquals(1, ep.repeats)
    }

    @Test
    fun `两种不同崩溃不会被并成一个`() {
        val lines = listOf(
            e(1, 1, "FATAL EXCEPTION: main", crash = true),
            e(2, 1, "java.lang.IllegalStateException: a", cont = true),
            e(3, 20, "FATAL EXCEPTION: main", crash = true),
            e(4, 20, "java.lang.OutOfMemoryError: b", cont = true)
        )
        val eps = CrashEpisodes.scan(lines)
        assertEquals(2, eps.size)
        assertEquals("java.lang.IllegalStateException", eps[0].sig)
        assertEquals("java.lang.OutOfMemoryError", eps[1].sig)
    }

    @Test
    fun `同一签名出现两次会计数但不合并成一条`() {
        val lines = listOf(
            e(1, 1, "FATAL EXCEPTION: main", crash = true),
            e(2, 1, "java.lang.NullPointerException: boom", cont = true),
            e(3, 30, "FATAL EXCEPTION: main", crash = true),
            e(4, 30, "java.lang.NullPointerException: boom", cont = true)
        )
        val eps = CrashEpisodes.scan(lines)
        assertEquals(2, eps.size)
        assertTrue(eps.all { it.repeats == 2 })
    }

    @Test
    fun `ANR 与 native 能分出类型`() {
        val lines = listOf(
            e(1, 1, "ANR in com.foo.bar (com.foo.bar/.Main)", crash = true),
            e(2, 40, "*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***", crash = true),
            e(3, 40, "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)", cont = true)
        )
        val eps = CrashEpisodes.scan(lines)
        assertEquals(2, eps.size)
        assertEquals(CrashEpisode.Kind.ANR, eps[0].kind)
        assertEquals(CrashEpisode.Kind.NATIVE, eps[1].kind)
        assertTrue(eps[1].sig.contains("SIGSEGV"))
    }

    @Test
    fun `没有崩溃时返回空`() {
        val lines = listOf(e(1, 1, "a"), e(2, 2, "b"))
        assertTrue(CrashEpisodes.scan(lines).isEmpty())
    }

    @Test
    fun `只点中堆栈中间一行也会扩成完整事件`() {
        val lines = listOf(
            e(1, 0, "崩溃前最后一条业务日志"),
            e(2, 1, "FATAL EXCEPTION: main", crash = true),
            e(3, 1, "java.lang.NullPointerException: boom", cont = true),
            e(4, 1, "\tat com.x.Y.z(Y.kt:1)", cont = true),
            e(5, 10, "很久以后")
        )
        // 用户只点了第 4 行（堆栈里的一行），并不知道自己是点在崩溃里
        val seg = LogSegment.build(lines, setOf(4L), 0, redactOn = false)
        assertTrue(seg.text.contains("FATAL EXCEPTION"))
        assertTrue(seg.text.contains("NullPointerException"))
        assertTrue(seg.text.contains("崩溃前最后一条业务日志"))
    }
}
