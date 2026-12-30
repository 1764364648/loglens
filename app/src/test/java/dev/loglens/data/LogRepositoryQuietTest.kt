package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 熄屏/后台只落盘：条目照样计入总数、崩溃照样留段，但不进 UI 缓冲。
 * 这是省电路径的核心契约——内存不涨，界面不为它重组，落盘由调用方保证。
 */
class LogRepositoryQuietTest {

    private fun entry(id: Long, crash: Boolean = false, cont: Boolean = false) =
        LogEntry(
            id = id,
            time = "12-30 10:00:00.000",
            pid = 100,
            tid = 101,
            level = if (cont) LogLevel.ERROR else LogLevel.INFO,
            tag = "test",
            message = if (crash) "FATAL EXCEPTION: main" else "line $id",
            isCrash = crash,
            isContinuation = cont
        )

    @Test
    fun `只落盘时条目不进 UI 缓冲但计入总数`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(200) { repo.add(entry(repo.nextId()), uiVisible = false) }
        assertTrue(repo.snapshot().isEmpty())
        assertEquals(200L, repo.statsSnapshot().total)
    }

    @Test
    fun `只落盘时崩溃仍然计入会话崩溃并留在保留区`() {
        val repo = LogRepository(defaultCapacity = 100)
        repo.add(entry(repo.nextId(), crash = true), uiVisible = false)
        repeat(2) { repo.add(entry(repo.nextId(), cont = true), uiVisible = false) }
        assertEquals(1, repo.statsSnapshot().crashes)
        assertEquals(3, repo.crashKept().size)
        assertTrue(repo.snapshot().isEmpty())
    }

    @Test
    fun `恢复可见后旧的行不会凭空出现`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(50) { repo.add(entry(repo.nextId()), uiVisible = false) }
        repeat(3) { repo.add(entry(repo.nextId())) }
        assertEquals(3, repo.snapshot().size)
        assertEquals(53L, repo.statsSnapshot().total)
    }
}
