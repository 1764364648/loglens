package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 崩溃相关的日志要「事前就留住」，不是等被挤出窗口后再去磁盘回读。
 *
 * 现场问题：抓 160 万条刷屏日志，崩溃时 buffer 里只剩崩溃本体，前因全被滚掉，
 * 发给模型的就是一个没有前因的裸堆栈。既然分析需要哪几类行已经明确，
 * 采集时就该按这个清单分层保留。
 */
class LogRepositoryContextKeepTest {

    private fun entry(
        id: Long,
        crash: Boolean = false,
        cont: Boolean = false,
        tag: String = "test",
        time: String = "12-30 10:00:00.000",
    ) = LogEntry(
        id = id,
        time = time,
        pid = 100,
        tid = 101,
        level = if (cont || crash) LogLevel.ERROR else LogLevel.INFO,
        tag = tag,
        message = if (crash) "FATAL EXCEPTION: main" else "line $id",
        isCrash = crash,
        isContinuation = cont
    )

    @Test
    fun `崩溃前因被缓冲挤掉之后 证据池里仍然拿得到最近40行`() {
        val repo = LogRepository(defaultCapacity = 50)
        repeat(80) { repo.add(entry(repo.nextId())) }
        val crashId = repo.nextId()
        repo.add(entry(crashId, crash = true))
        repeat(200) { repo.add(entry(repo.nextId())) }   // 灌爆缓冲，前因早已滚出窗口

        assertTrue(repo.snapshot().none { it.id in 41L..80L })

        val before = repo.analysisPool().filter { it.id < crashId }
        assertEquals(40, before.size)
        assertEquals((41L..80L).toList(), before.map { it.id })
    }

    @Test
    fun `崩溃之后紧跟的30行也固化`() {
        val repo = LogRepository(defaultCapacity = 50)
        repeat(80) { repo.add(entry(repo.nextId())) }
        val crashId = repo.nextId()
        repo.add(entry(crashId, crash = true))
        repeat(200) { repo.add(entry(repo.nextId())) }

        val after = repo.analysisPool().filter { it.id > crashId }.map { it.id }
        assertEquals((crashId + 1..crashId + 30).toList(), after)
    }

    @Test
    fun `系统侧关键行单独保留 不受应用刷屏影响`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(10) { repo.add(entry(repo.nextId(), tag = "ActivityManager")) }
        repeat(3000) { repo.add(entry(repo.nextId())) }   // 刷屏把它彻底淹掉

        val pool = repo.analysisPool()
        assertEquals(10, pool.count { it.tag == "ActivityManager" })
    }

    @Test
    fun `熄屏后台也能固化前因 不依赖界面缓冲`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(60) { repo.add(entry(repo.nextId()), uiVisible = false) }
        val crashId = repo.nextId()
        repo.add(entry(crashId, crash = true), uiVisible = false)

        assertTrue(repo.snapshot().isEmpty())   // 省电模式本来就不进界面缓冲
        assertEquals(40, repo.analysisPool().count { it.id < crashId })
        assertEquals(1, repo.crashKept().size)
    }

    @Test
    fun `证据池按 id 去重且升序`() {
        val repo = LogRepository(defaultCapacity = 200)
        repeat(20) { repo.add(entry(repo.nextId())) }
        val crashId = repo.nextId()
        repo.add(entry(crashId, crash = true))
        repeat(3) { repo.add(entry(repo.nextId(), cont = true)) }

        val ids = repo.analysisPool().map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertEquals(ids.sorted(), ids)
        // 续行同时在崩溃段和上下文段里，去重后只该出现一次
        assertEquals(1, ids.count { it > crashId && it == crashId + 1 })
    }

    @Test
    fun `连续两次崩溃不会把同一批前因重复固化`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(30) { repo.add(entry(repo.nextId())) }
        repo.add(entry(repo.nextId(), crash = true, time = "12-30 10:00:00.000"))
        repo.add(entry(repo.nextId(), cont = true))
        // 第二次崩溃内容一样但时间是新的——这是真机上最常见的情形（同一个 bug 反复崩），
        // 保留区必须留成两段；指纹判重只该合并「同一条被重放」，不该合并「同内容的两次事件」。
        repo.add(entry(repo.nextId(), crash = true, time = "12-30 10:00:00.500"))

        val ids = repo.analysisPool().map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertEquals(2, repo.crashKept().count { it.isCrash })
    }

    @Test
    fun `清空缓冲时证据池一起清掉`() {
        val repo = LogRepository(defaultCapacity = 100)
        repeat(10) { repo.add(entry(repo.nextId(), tag = "ActivityManager")) }
        repo.add(entry(repo.nextId(), crash = true))
        repo.clear()
        assertTrue(repo.analysisPool().isEmpty())
    }
}
