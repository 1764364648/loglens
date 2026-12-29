package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 崩溃存档：它的存在就是为了让「顶部写着崩溃 N、AI 说没检测到崩溃」不再同时出现，
 * 所以这几条要锁住——抄下来的段必须是自洽的（索引对得上 lines），且不能重复占位。
 */
class CrashArchiveTest {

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

    private fun crashLines(): List<LogEntry> = listOf(
        e(1, 0, "普通日志 A"),
        e(2, 0, "普通日志 B", ms = 500),
        e(3, 1, "FATAL EXCEPTION: main", crash = true),
        e(4, 1, "java.lang.NullPointerException: boom", cont = true),
        e(5, 1, "\tat com.x.Y.z(Y.kt:1)", cont = true),
        e(6, 3, "崩溃后的收尾日志", ms = 200)
    )

    @Before
    fun setUp() {
        CrashArchive.clear()
    }

    @Test
    fun `存档里的索引与副本自洽，能直接交给 buildEpisode`() {
        val lines = crashLines()
        val eps = CrashEpisodes.scan(lines)
        assertTrue(eps.isNotEmpty())
        CrashArchive.offer(eps, lines)

        val hit = CrashArchive.latest()
        assertNotNull(hit)
        val h = hit!!
        // 副本下标必须落在副本范围内，且崩溃首行确实在那一段里
        assertTrue(h.episode.from >= 0)
        assertTrue(h.episode.to <= h.lines.lastIndex)
        assertTrue(h.episode.headIdx in h.episode.from..h.episode.to)
        assertTrue(h.lines[h.episode.headIdx].isCrash)

        val seg = LogSegment.buildEpisode(h.lines, h.episode)
        assertTrue(seg.crashKinds > 0)
        assertTrue(seg.lines.any { it.contains("NullPointerException") })
    }

    @Test
    fun `同一次崩溃重复扫描不会重复占位`() {
        val lines = crashLines()
        repeat(5) {
            CrashArchive.offer(CrashEpisodes.scan(lines), lines)
        }
        assertEquals(1, CrashArchive.size())
    }

    @Test
    fun `没有崩溃时存档为空`() {
        val plain = listOf(e(1, 0, "普通日志"), e(2, 1, "还是普通日志"))
        CrashArchive.offer(CrashEpisodes.scan(plain), plain)
        assertNull(CrashArchive.latest())
        assertEquals(0, CrashArchive.size())
    }

    @Test
    fun `越界的事件被丢弃而不是抄出半截`() {
        val lines = crashLines()
        val eps = CrashEpisodes.scan(lines)
        assertTrue(eps.isNotEmpty())
        // 故意给一个范围超出 lines 的事件：来源坐标系不一致时宁可不存，也不能存错段
        CrashArchive.offer(eps.map { it.copy(from = it.from, to = 999) }, lines)
        assertEquals(0, CrashArchive.size())
    }
}
