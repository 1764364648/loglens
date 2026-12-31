package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 崩溃段不进普通环形缓冲的淘汰队列。
 *
 * 现场问题：抓 160 万条日志时崩过 3 次，顶部写「会话崩溃 3」，点「只看崩溃」却是 0 条——
 * 崩溃段早在第 5000 行就被挤出 buffer 了。计数与列表必须能对上。
 */
class LogRepositoryCrashKeepTest {

    private fun entry(
        id: Long,
        crash: Boolean = false,
        cont: Boolean = false,
        time: String = "12-30 10:00:00.000"
    ) =
        LogEntry(
            id = id,
            time = time,
            pid = 100,
            tid = 101,
            level = if (cont) LogLevel.ERROR else LogLevel.INFO,
            tag = "test",
            message = if (crash) "FATAL EXCEPTION: main" else "line $id",
            isCrash = crash,
            isContinuation = cont
        )

    @Test
    fun `崩溃段被普通日志挤出缓冲后仍然留得住`() {
        val repo = LogRepository(defaultCapacity = 5000)
        repeat(6000) { repo.add(entry(repo.nextId())) }
        val crash = repo.nextId()
        repo.add(entry(crash, crash = true))
        repeat(3) { repo.add(entry(repo.nextId(), cont = true)) }
        repeat(6000) { repo.add(entry(repo.nextId())) }   // 再灌一批，把崩溃段彻底挤出 5000 行窗口

        // 主缓冲里已经没有这次崩溃了——这正是「只看崩溃 0 条」的成因
        assertTrue(repo.snapshot().none { it.isCrash || it.isContinuation })

        // 但保留区里整段都在：头一行 + 三行堆栈
        val kept = repo.crashKept()
        assertEquals(4, kept.size)
        assertTrue(kept.first().isCrash)
        assertTrue(kept.drop(1).all { it.isContinuation })
    }

    @Test
    fun `普通日志不会被误收进保留区`() {
        val repo = LogRepository(defaultCapacity = 5000)
        repeat(50) { repo.add(entry(repo.nextId())) }
        assertTrue(repo.crashKept().isEmpty())
    }

    @Test
    fun `两次崩溃各自成段 中间隔着普通日志`() {
        val repo = LogRepository(defaultCapacity = 100)
        repo.add(entry(repo.nextId(), crash = true))
        repo.add(entry(repo.nextId(), cont = true))
        repeat(200) { repo.add(entry(repo.nextId())) }
        repo.add(entry(repo.nextId(), crash = true, time = "12-30 10:00:00.500"))
        val kept = repo.crashKept()
        assertEquals(3, kept.size)
        assertEquals(2, kept.count { it.isCrash })
        assertEquals(1, kept.count { it.isContinuation })
    }

    @Test
    fun `清空缓冲时保留区一起清掉`() {
        val repo = LogRepository(defaultCapacity = 100)
        repo.add(entry(repo.nextId(), crash = true))
        repo.clear()
        assertTrue(repo.crashKept().isEmpty())
        assertEquals(0, repo.statsSnapshot().crashes)
    }
}
