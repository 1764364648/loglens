package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 崩溃快照的文件口径。
 *
 * 这块以前藏在 `CaptureSession.writeCrashSnapshot` 里，只有真机崩一次才知道写出来的是不是空文件。
 * 真机上踩过的坑：快照目录里越堆越多、正文里「崩溃前 200 行」其实是空数组、
 * 续行没缩进读起来一团浆糊。现在全是纯函数，直接往临时目录写就能验。
 */
class CrashSnapshotFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun line(i: Int, msg: String = "第 $i 行") = LogEntry(
        id = i.toLong(),
        time = "01-02 07:%02d:00.000".format(i % 60),
        pid = 4242,
        tid = 4243,
        level = LogLevel.INFO,
        tag = "TestTag",
        message = msg,
    )

    @Test
    fun `文件名带时间戳`() {
        assertEquals("crash_20270102_074412.log", CrashSnapshotFiles.fileName("20270102_074412"))
    }

    @Test
    fun `正文含目标应用 崩溃行 和按顺序的 200 行`() {
        val recent = (1..200).map { line(it) }
        val text = CrashSnapshotFiles.render(
            stamp = "20270102_074412",
            target = "京东",
            crashLine = "E AndroidRuntime: FATAL EXCEPTION: main",
            recent = recent,
        )
        val lines = text.trim().lines()
        assertTrue(lines[0].contains("崩溃现场快照"))
        assertTrue(lines[0].contains("20270102_074412"))
        assertTrue(lines[1].startsWith("目标应用：京东"))
        assertTrue(lines[2].startsWith("崩溃行：E AndroidRuntime: FATAL EXCEPTION: main"))
        assertTrue(lines[3].contains("最近 200 行"))
        // 顺序必须是「旧 → 新」：recent() 已经 reverse 过，这里要保证没有被再翻一次
        assertTrue(lines[4].contains("第 1 行"))
        assertTrue(lines.last().contains("第 200 行"))
        assertEquals("正文行数 = 头 4 行 + 200 行", 204, lines.size)
    }

    @Test
    fun `续行缩进保留 不污染时间列`() {
        val recent = listOf(
            line(1, "FATAL EXCEPTION: main"),
            line(2, "java.lang.NullPointerException: boom").copy(isContinuation = true),
        )
        val text = CrashSnapshotFiles.render("20270102_074412", "某应用", "E AndroidRuntime: x", recent)
        val body = text.lines()
        assertTrue(body[4].contains("01-02"))
        assertTrue("续行只留缩进 + 正文", body[5].startsWith("    java.lang.NullPointerException"))
        assertFalse("续行不该再带时间列", body[5].contains("4242"))
    }

    @Test
    fun `最多留 5 份 删的是最旧的`() {
        val dir = tmp.newFolder("crash")
        val base = 1_700_000_000_000L
        repeat(7) { i ->
            CrashSnapshotFiles.write(
                dir = dir,
                stamp = "2027010%d_0000%02d".format(i % 10, i),
                target = "应用$i",
                crashLine = "E X: 崩溃$i",
                recent = listOf(line(i)),
            ).also { it.setLastModified(base + i * 1000L) }
        }
        // 第 7 份写入时 prune 发生在写入前，所以再 prune 一次让口径和线上一致
        CrashSnapshotFiles.prune(dir)
        val left = dir.listFiles()!!.sortedByDescending { it.lastModified() }
        assertEquals("只留 5 份", 5, left.size)
        val texts = left.joinToString("\n") { it.readText() }
        assertTrue("最新那份必须在", texts.contains("应用6"))
        assertFalse("最旧两份必须被删", texts.contains("应用0"))
        assertFalse(texts.contains("应用1"))
        assertTrue(texts.contains("应用2"))
    }

    @Test
    fun `重复写入同一时间戳不产生垃圾文件`() {
        val dir = tmp.newFolder("crash2")
        val f1 = CrashSnapshotFiles.write(dir, "20270102_074412", "A", "E X: 1", listOf(line(1)))
        val f2 = CrashSnapshotFiles.write(dir, "20270102_074412", "A", "E X: 2", listOf(line(2)))
        assertEquals(f1.absolutePath, f2.absolutePath)
        assertEquals(1, dir.listFiles()!!.size)
        assertTrue(f2.readText().contains("E X: 2"))
    }
}
