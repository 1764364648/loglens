package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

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

    @Test
    fun `崩溃落盘后能从文件读回来，内容和索引都对得上`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "crash-archive-test-" + System.nanoTime())
        dir.mkdirs()
        try {
            val lines = crashLines()
            CrashArchive.offer(CrashEpisodes.scan(lines), lines, dir)

            // 写盘是后台单线程：等它落下来，最多 3 秒
            var snaps = emptyList<CrashArchive.Snapshot>()
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline) {
                snaps = CrashArchive.files(dir)
                if (snaps.isNotEmpty()) break
                Thread.sleep(30)
            }
            assertEquals(1, snaps.size)
            val snap = snaps[0]
            assertTrue(snap.sig.contains("NullPointerException"))
            assertTrue(snap.lineCount > 0)

            val back = CrashArchive.load(snap.file)
            assertEquals(snap.lineCount, back.size)
            assertTrue(back.first().isCrash)
            assertTrue(back.any { it.message.contains("NullPointerException") })

            // 由存档行拼出的事件必须能直接出片段
            val seg = LogSegment.buildEpisode(
                back,
                CrashArchive.episodeOf(back, snap.sig, snap.time, back.first().pid)
            )
            assertTrue(seg.lines.isNotEmpty())
        } finally {
            dir.deleteRecursively()
            CrashArchive.clear()
        }
    }

    @Test
    fun `同一崩溃重复扫描只落一个文件`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "crash-archive-dup-" + System.nanoTime())
        dir.mkdirs()
        try {
            val lines = crashLines()
            repeat(4) { CrashArchive.offer(CrashEpisodes.scan(lines), lines, dir) }
            var snaps = emptyList<CrashArchive.Snapshot>()
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline) {
                snaps = CrashArchive.files(dir)
                if (snaps.isNotEmpty()) break
                Thread.sleep(30)
            }
            Thread.sleep(200)
            assertEquals(1, CrashArchive.files(dir).size)
        } finally {
            dir.deleteRecursively()
            CrashArchive.clear()
        }
    }
}
