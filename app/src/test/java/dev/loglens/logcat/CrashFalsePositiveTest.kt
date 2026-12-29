package dev.loglens.logcat

import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.data.LogRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两个「明明没崩却报崩溃」的来源：
 *
 * 1. `Force finishing activity` 是 ActivityManager 主动结束 Activity（切后台被杀、任务栈清理），
 *    每个应用退后台都可能来一行，以前被当成崩溃头；
 * 2. 历史整段落盘后回读的旧日志里本来就有上次的 `FATAL EXCEPTION`，
 *    它们是过去发生的事，不能算进「本次会话崩溃」。
 */
class CrashFalsePositiveTest {

    @Test
    fun `Force finishing activity 不算崩溃`() {
        assertFalse(
            LogcatParser.isCrash(
                LogLevel.ERROR,
                "Force finishing activity com.smile.gifmaker/com.yxcorp.gifshow.HomeActivity"
            )
        )
    }

    @Test
    fun `真正的崩溃头仍然认`() {
        assertTrue(
            LogcatParser.isCrash(
                LogLevel.ERROR,
                "FATAL EXCEPTION: main\nProcess: com.smile.gifmaker, PID: 3929"
            )
        )
        assertTrue(LogcatParser.isCrash(LogLevel.ERROR, "Fatal signal 11 (SIGSEGV), code 1"))
        assertTrue(LogcatParser.isCrash(LogLevel.ERROR, "ANR in com.smile.gifmaker"))
        assertTrue(
            LogcatParser.isCrash(LogLevel.ERROR, "*** *** *** *** *** *** *** *** *** *** *** ***")
        )
    }

    @Test
    fun `历史里的崩溃不算本次会话崩溃`() {
        val historical = LogEntry(
            id = 1, time = "", pid = 100, tid = 1, level = LogLevel.ERROR,
            tag = "AndroidRuntime", message = "FATAL EXCEPTION: main",
            isCrash = true, isHistorical = true
        )
        assertTrue(historical.isCrash)
        assertFalse(historical.isLiveCrash)

        val live = historical.copy(isHistorical = false)
        assertTrue(live.isLiveCrash)
    }

    @Test
    fun `仓库只把现场崩溃计入会话崩溃数`() {
        val repo = LogRepository(defaultCapacity = 100)
        repo.add(
            LogEntry(
                id = 1, time = "", pid = 100, tid = 1, level = LogLevel.ERROR,
                tag = "AndroidRuntime", message = "FATAL EXCEPTION: main",
                isCrash = true, isHistorical = true
            )
        )
        assertEquals(1L, repo.statsSnapshot().total)
        assertEquals(0, repo.statsSnapshot().crashes)

        repo.add(
            LogEntry(
                id = 2, time = "", pid = 100, tid = 1, level = LogLevel.ERROR,
                tag = "AndroidRuntime", message = "FATAL EXCEPTION: main",
                isCrash = true
            )
        )
        assertEquals(2L, repo.statsSnapshot().total)
        assertEquals(1, repo.statsSnapshot().crashes)
    }
}
