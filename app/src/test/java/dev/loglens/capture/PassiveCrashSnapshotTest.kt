package dev.loglens.capture

import dev.loglens.data.AppGraph
import dev.loglens.data.AppRepository
import dev.loglens.data.LogBuffer
import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.logcat.LogSink
import dev.loglens.logcat.LogcatEngine
import dev.loglens.logcat.LogcatSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 「崩溃前预录」到底录不录得到崩 —— 这条链以前只有真机崩一次才知道答案：
 * 设置里开关亮着，真崩了却一份快照都没有，用户只会说这功能没用。
 *
 * 这里把整条链在 JVM 上跑完：
 * `startPassive`（不建落盘） → onEntry 收到活崩溃 → beginCrashSnapshot → 快照文件落盘。
 * 断言的重点是**不落盘的是日常日志，崩溃现场必须落**。
 */
class PassiveCrashSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sources = CopyOnWriteArrayList<FakeSource>()

    private class FakeSource(private val listener: LogcatEngine.Listener) : LogcatSource {
        var starts = 0
        var stops = 0
        var lastSaveArgs: Triple<Boolean, Boolean, Set<LogBuffer>>? = null

        override fun start(
            packageName: String,
            uid: Int?,
            pid: Int?,
            includeEvents: Boolean,
            globalMode: Boolean,
            buffers: Set<LogBuffer>
        ) {
            starts++
            lastSaveArgs = Triple(includeEvents, globalMode, buffers)
        }

        override fun stop() {
            stops++
        }

        fun ready() = listener.onStarted("main", "logcat -v threadtime")

        fun emit(vararg entries: LogEntry) = entries.forEach { listener.onEntry(it) }
    }

    private class FakeSink : LogSink {
        override var onFatal: ((String) -> Unit)? = null
        override val currentFile: File = File("fake.log")
        var starts = 0
        override fun start(packageName: String) {
            starts++
        }
        override fun enqueue(entry: LogEntry) {}
        override fun stop() {}
    }

    private val app = AppRepository.AppItem(
        packageName = "com.example.target",
        label = "目标应用",
        uid = 10_123,
        isSystem = false
    )

    private val sinks = CopyOnWriteArrayList<FakeSink>()
    private lateinit var session: CaptureSession
    private lateinit var crashDir: File

    @Before
    fun setUp() {
        AppGraph.install()
        sources.clear()
        sinks.clear()
        crashDir = File(tmp.newFolder("crash"), "crash").also { it.mkdirs() }
        session = CaptureSession(
            CaptureDeps(
                appContext = null,          // 单测没有真 Context：快照目录靠注入
                logs = { AppGraph.logs },
                procRefresh = null,
                binderAlive = { true },
                permissionGranted = { true },
                canStart = { true },
                uidOf = { app.uid },
                pidsFor = { _, _ -> listOf(4242) },
                newSource = { l -> FakeSource(l).also { sources.add(it) } },
                newSink = { FakeSink().also { sinks.add(it) } },
                startService = {},
                crashDir = { crashDir },
            )
        )
        CaptureController.install(session)
    }

    @After
    fun tearDown() {
        CaptureController.stop()
    }

    private fun awaitTrue(timeoutMs: Long = 3_000, pred: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (pred()) return true
            Thread.sleep(5)
        }
        return pred()
    }

    private fun entry(
        msg: String,
        id: Long = 1,
        level: LogLevel = LogLevel.INFO,
        crash: Boolean = false,
    ) = LogEntry(
        id = id,
        time = "01-02 07:44:0${id % 10}.000",
        pid = 4242,
        tid = 4243,
        level = level,
        tag = if (crash) "AndroidRuntime" else "AppLog",
        message = msg,
        isCrash = crash,
        uid = app.uid,
    )

    @Test
    fun `预录不建落盘文件 但崩溃时落快照`() {
        CaptureController.startPassive(app)
        assertTrue("引擎应被拉起 sources=${sources.size}", awaitTrue { sources.isNotEmpty() })
        val eng = sources.single()
        eng.ready()
        assertTrue("预录应进 Capturing", awaitTrue { CaptureController.state.value is CaptureController.State.Capturing })
        assertTrue("会话应标记为预录", CaptureController.isPassive())

        // 日常日志：只进内存窗口，一个日志文件都不许建
        eng.emit(entry("正常一行", id = 1), entry("再来一行", id = 2))
        Thread.sleep(120)
        assertEquals("预录期间不许建任何落盘写入器", 0, sinks.size)
        assertFalse("崩溃目录此时不该有快照", crashDir.listFiles()?.isNotEmpty() == true)
        assertEquals("两行都该进内存窗口", 2, AppGraph.logs.recent(10).count { it.message.startsWith("正常") || it.message.startsWith("再来") })

        // 真崩溃：FATAL EXCEPTION 且级别到 E，且是活行（非历史）
        eng.emit(entry("FATAL EXCEPTION: main", id = 3, level = LogLevel.ERROR, crash = true))

        assertTrue("崩溃必须落一份快照", awaitTrue { (crashDir.listFiles()?.size ?: 0) == 1 })
        val f = crashDir.listFiles()!!.single()
        assertTrue("文件名要带时间戳，实际=${f.name}", Regex("crash_\\d{8}_\\d{6}\\.log").matches(f.name))
        val text = f.readText()
        assertTrue("正文要有目标应用", text.contains("目标应用：目标应用"))
        assertTrue("正文要有崩溃行", text.contains("FATAL EXCEPTION: main"))
        assertTrue("正文要带上崩溃前的行", text.contains("正常一行") && text.contains("再来一行"))
        assertTrue("正文不能是空壳", f.length() > 100)

        assertEquals("崩溃也不该顺手开正常落盘", 0, sinks.size)
        assertTrue("预录会话仍在跑，别被崩溃带停", CaptureController.state.value is CaptureController.State.Capturing)

        // 同一波崩溃（SIGABRT 连刷十几行）只存一份
        eng.emit(
            entry("FATAL EXCEPTION: main", id = 4, level = LogLevel.ERROR, crash = true),
            entry("Fatal signal 6 (SIGABRT)", id = 5, level = LogLevel.ERROR, crash = true),
        )
        Thread.sleep(200)
        assertEquals("同一波崩溃只落一份", 1, crashDir.listFiles()?.size)
    }

    @Test
    fun `历史回放里的崩溃不写快照`() {
        CaptureController.startPassive(app)
        assertTrue(awaitTrue { sources.isNotEmpty() })
        val eng = sources.single()
        eng.ready()
        assertTrue(awaitTrue { CaptureController.state.value is CaptureController.State.Capturing })

        eng.emit(
            entry("FATAL EXCEPTION: main", id = 1, level = LogLevel.ERROR, crash = true)
                .copy(isHistorical = true)
        )
        Thread.sleep(200)
        assertEquals("开始采集之前的旧崩溃不得写现场快照", 0, crashDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `普通 ERROR 不是崩溃 不写快照`() {
        CaptureController.startPassive(app)
        assertTrue(awaitTrue { sources.isNotEmpty() })
        val eng = sources.single()
        eng.ready()
        assertTrue(awaitTrue { CaptureController.state.value is CaptureController.State.Capturing })

        eng.emit(
            entry("Force finishing activity com.example.target/.Main", id = 1, level = LogLevel.ERROR, crash = false)
        )
        Thread.sleep(200)
        assertEquals(0, crashDir.listFiles()?.size ?: 0)
    }

    @Test
    fun `升级成正式采集时开落盘 停止后预录标志复位`() {
        CaptureController.startPassive(app)
        assertTrue(awaitTrue { sources.isNotEmpty() })
        sources.single().ready()
        assertTrue(awaitTrue { CaptureController.state.value is CaptureController.State.Capturing })

        // 用户在设置里点了「开始捕获」：同一个包升级，必须从「不落盘」变成「落盘」
        CaptureController.start(app, saveToFile = true, includeEvents = true)
        assertTrue("升级必须建落盘写入器", awaitTrue { sinks.isNotEmpty() })
        assertNotNull(sinks.first())
        assertTrue("升级后不再算预录", awaitTrue { !CaptureController.isPassive() })

        CaptureController.stop()
        assertTrue(awaitTrue { CaptureController.state.value is CaptureController.State.Idle })
        assertFalse("停止后预录标志必须复位", CaptureController.isPassive())
    }
}
