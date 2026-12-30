package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 磁盘回读：环形缓冲把前因挤掉之后，唯一的兜底。
 * 这里用真实落盘格式（`FileLogWriter.enqueue` 写出来的样子）验证解析，
 * 不用自己编一种「像日志」的格式。
 */
class LogHistoryTest {

    private fun tmpDir(): File = Files.createTempDirectory("loghistory").toFile()

    @Test
    fun `回读只取更早的同进程行`() {
        val dir = tmpDir()
        File(dir, "com.app_20261230_130000.log").writeText(
            """
            2026-12-30 13:00:00.100  17141  17152  W ActivityManager: low memory
            2026-12-30 13:00:00.200  17141  17152  I Cart: restore from background
            2026-12-30 13:00:00.300  17141  17152  E AndroidRuntime: FATAL EXCEPTION: main
            2026-12-30 13:00:00.300  9999  9999  I Other: unrelated
            """.trimIndent()
        )
        val tail = LogHistory.before(dir, "2026-12-30 13:00:00.300", 17141, 15)
        assertEquals(2, tail.lines.size)
        assertEquals("low memory", tail.lines[0].message)
        assertEquals("restore from background", tail.lines[1].message)
        assertEquals("2026-12-30 13:00:00.100", tail.earliest)
        // 崩溃头本身不该被当成「前因」再发一遍
        assertTrue(tail.lines.none { it.message.contains("FATAL EXCEPTION") })
    }

    @Test
    fun `续行并入它上面那条头行`() {
        val dir = tmpDir()
        File(dir, "com.app_20261230_130000.log").writeText(
            """
            2026-12-30 13:00:00.100  17141  1  I Cart: state dump:
                a=1
                b=2
            2026-12-30 13:00:00.300  17141  1  E AndroidRuntime: FATAL EXCEPTION: main
            """.trimIndent()
        )
        val tail = LogHistory.before(dir, "2026-12-30 13:00:00.300", 17141, 15)
        assertEquals(1, tail.lines.size)
        assertEquals("state dump:\na=1\nb=2", tail.lines[0].message)
    }

    @Test
    fun `没有文件时返回空并说明扫了几个`() {
        val tail = LogHistory.before(tmpDir(), "2026-12-30 13:00:00.300", 17141, 15)
        assertTrue(tail.lines.isEmpty())
        assertEquals(0, tail.files)
        assertEquals("", tail.earliest)
    }

    @Test
    fun `达到上限就停不多取`() {
        val dir = tmpDir()
        val sb = StringBuilder()
        for (i in 1..40) {
            sb.append("2026-12-30 13:00:00.0${if (i < 10) "0$i" else "$i"}  17141  1  I T: m$i\n")
        }
        File(dir, "com.app_20261230_130000.log").writeText(sb.toString())
        val tail = LogHistory.before(dir, "2026-12-30 13:00:01.000", 17141, 5)
        assertEquals(5, tail.lines.size)
        // 取的是最靠近崩溃的那 5 条，且按旧→新排
        assertEquals("m36", tail.lines[0].message)
        assertEquals("m40", tail.lines[4].message)
    }

    @Test
    fun `分片够不到时会往更旧的分片找`() {
        val dir = tmpDir()
        // 显式设 mtime，不靠 sleep —— 文件系统时间精度不够会让排序翻车
        val older = File(dir, "com.app_20261230_120000.1.log")
        older.writeText("2026-12-30 12:00:00.100  17141  1  W Old: from older shard\n")
        older.setLastModified(1_000_000L)
        val newer = File(dir, "com.app_20261230_130000.log")
        newer.writeText("2026-12-30 13:00:00.100  17141  1  I New: from newer shard\n")
        newer.setLastModified(2_000_000L)

        val tail = LogHistory.before(dir, "2026-12-30 13:00:00.500", 17141, 15)
        assertEquals(2, tail.lines.size)
        assertEquals("from older shard", tail.lines[0].message)
        assertEquals("from newer shard", tail.lines[1].message)
        assertEquals(2, tail.files)
    }
}
