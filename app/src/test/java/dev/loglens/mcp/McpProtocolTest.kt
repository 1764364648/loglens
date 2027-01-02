package dev.loglens.mcp

import dev.loglens.data.AppGraph
import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.data.LogRepository
import dev.loglens.data.ProcNames
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * MCP 协议层端到端：真的起一个 [MiniHttp]，用真的 HTTP 请求走完
 * initialize → notifications/initialized → tools/list → tools/call。
 *
 * 之前这层没法测，是因为 `org.json` 在 JVM 单测里是 stub；build.gradle 里换成
 * 官方 `org.json:json` 之后就能跑通了——这样「客户端能不能握手成功」这件事，
 * 不必等装到手机上才知道。
 *
 * 这里刻意验的是**规矩**而不是内容：字段名、状态码、错误码、isError 的用法。
 * 工具输出的措辞会随版本变，不该进测试。
 */
class McpProtocolTest {

    private val token = "test-token-0123456789abcdef0123456789abcdef"
    private lateinit var repo: LogRepository

    @Before
    fun setUp() {
        repo = LogRepository()
        AppGraph.install(repo, ProcNames())
        seed()
    }

    @After
    fun tearDown() {
        McpServer.stop()
    }

    /**
     * 造一份像真的窗口：普通行 + 一次崩溃 + 崩溃后的系统收尸
     *
     * 时间必须跟着「现在」走。写死 `12-30 19:20` 的时候，跑测试那天只要离它超过几分钟，
     * 「窗口落后 N 秒」的提示就会盖掉正常输出，一条本来对的功能被这套数据判成失败。
     */
    /** 最近一分钟内的时间串，格式与 logcat threadtime 一致（MM-dd HH:mm:ss.SSS） */
    private fun nowStamp(sec: Int): String =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(System.currentTimeMillis() - 60_000L + sec * 1000L))

    private fun seed() {
        fun add(
            level: LogLevel, tag: String, msg: String,
            crash: Boolean = false, cont: Boolean = false
        ) {
            repo.add(
                LogEntry(
                    id = repo.nextId(),
                    time = nowStamp(repo.statsSnapshot().total.toInt() % 10),
                    pid = 10461,
                    tid = 10462,
                    level = level,
                    tag = tag,
                    message = msg,
                    isCrash = crash,
                    isContinuation = cont
                )
            )
        }
        add(LogLevel.INFO, "ActivityThread", "handleBindApplication")
        add(LogLevel.WARN, "Choreographer", "Skipped 42 frames")
        add(
            LogLevel.FATAL, "AndroidRuntime",
            "FATAL EXCEPTION: main\njava.lang.IllegalStateException: 状态机被提前释放 token=abcdef1234567890",
            crash = true
        )
        add(LogLevel.FATAL, "AndroidRuntime", "at dev.loglens.demo.MainActivity.onCreate(MainActivity.kt:42)", cont = true)
        add(LogLevel.FATAL, "AndroidRuntime", "\tat android.app.Activity.performCreate(Activity.java:8000)", cont = true)
        add(LogLevel.INFO, "ActivityManager", "Process dev.loglens.demo (pid 10461) has died")
        add(LogLevel.ERROR, "LogLens", "落盘失败: disk full")
    }

    private fun startServer(): Int =
        McpServer.start(TestContext(), 0, false, token).getOrThrow()

    /**
     * 协议层只用到 Context 的两个面：`applicationContext`（McpTools 存起来）和
     * `packageName`（pid→包名表里钉本应用那一条）。用 ContextWrapper 壳子给这两个值就够，
     * 不需要真设备，也不必为测试往生产代码里开洞。
     * android.jar 的方法在 `unitTests.isReturnDefaultValues` 下返回默认值，所以 super(null) 不会崩。
     */
    private class TestContext : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
        override fun getPackageName(): String = "dev.loglens"
    }

    private fun post(port: Int, body: String, bearer: String? = token): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json, text/event-stream")
        if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
        val text = stream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return code to text
    }

    private fun rpc(port: Int, json: String, bearer: String? = token): Pair<Int, String> =
        post(port, json, bearer)

    private fun callTool(port: Int, name: String, args: String = "{}"): JSONObject {
        val (code, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""
        )
        assertEquals(200, code)
        val o = JSONObject(body)
        assertFalse("协议层不该报错：" + body, o.has("error"))
        return o.getJSONObject("result")
    }

    // ── 握手 ────────────────────────────────────────────────

    @Test
    fun `initialize 回显客户端版本并声明 tools 能力`() {
        val port = startServer()
        val (code, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}"""
        )
        assertEquals(200, code)
        val result = JSONObject(body).getJSONObject("result")
        assertEquals("2025-06-18", result.getString("protocolVersion"))
        assertTrue(result.getJSONObject("capabilities").has("tools"))
        val info = result.getJSONObject("serverInfo")
        assertEquals("loglens", info.getString("name"))
        assertTrue(info.getString("version").isNotEmpty())
        // instructions 是客户端会塞进系统提示的内容，不能是空串
        assertTrue(result.getString("instructions").contains("Lnn"))
    }

    @Test
    fun `客户端给不认识的版本时回自己支持的基线，不回声`() {
        // 规范 Lifecycle §Version Negotiation：服务端只回自己真支持的版本。
        // 原来这里断言「2026-03-01 原样回声」——那等于声明实现了未来协议，
        // 客户端据此假定有 SSE / resources，一路撞墙。
        val port = startServer()
        val (_, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2026-03-01"}}"""
        )
        assertEquals("2025-06-18", JSONObject(body).getJSONObject("result").getString("protocolVersion"))
    }

    @Test
    fun `notifications initialized 回 202 且没有响应体`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, code)
        assertTrue(body, body.isEmpty())
    }

    @Test
    fun `ping 返回空 result`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","id":3,"method":"ping"}""")
        assertEquals(200, code)
        assertTrue(JSONObject(body).has("result"))
    }

    // ── 工具清单 ────────────────────────────────────────────

    @Test
    fun `tools list 给出十三个工具，inputSchema 都是合法对象`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        assertEquals(200, code)
        val tools = JSONObject(body).getJSONObject("result").getJSONArray("tools")
        // 13 个：前 5 个是只读查询，后面是启停采集（两个破坏性）+ 通道/画像/时间线/统计。
        // 破坏性层只到这里为止——清空缓冲、换 token、改端口、任意路径导出一律不给。
        assertEquals(13, tools.length())
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertEquals(
            listOf(
                "loglens_status", "list_crashes", "get_crash", "search_logs", "get_context",
                "list_apps", "start_capture", "control_capture", "recheck_channel",
                "app_profile", "timeline", "binder_stats", "resource_report"
            ),
            names
        )
        val destructive = setOf("start_capture", "control_capture")
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            assertTrue(t.getString("description").isNotEmpty())
            val schema = t.getJSONObject("inputSchema")
            assertEquals("object", schema.getString("type"))
            assertTrue(schema.has("properties"))
            // 只读工具声明 readOnlyHint，客户端据此可以不弹确认框；
            // start/control 必须不带 readOnlyHint，否则客户端会静默替他启停采集。
            val name = t.getString("name")
            val ann = t.optJSONObject("annotations")
            val readOnly = ann?.optBoolean("readOnlyHint") ?: false
            if (name in destructive) {
                assertFalse("$name 不该声明 readOnly", readOnly)
            } else {
                assertTrue("$name 应声明 readOnly", readOnly)
            }
        }
        // search_logs 的 query 是必填，漏了 required 客户端会允许空调用
        val search = (0 until tools.length())
            .map { tools.getJSONObject(it) }
            .first { it.getString("name") == "search_logs" }
        assertEquals(
            "query",
            search.getJSONObject("inputSchema").getJSONArray("required").getString(0)
        )
        // start_capture 的 package 也是必填——global_mode=true 时同样要它，
        // 曾经漏了 required，客户端发个空对象就变成「无目标采集」，用户以为在抓却什么都没抓。
        val start = (0 until tools.length())
            .map { tools.getJSONObject(it) }
            .first { it.getString("name") == "start_capture" }
        val startRequired = start.getJSONObject("inputSchema").getJSONArray("required")
        assertTrue(
            "start_capture 的 required 里必须有 package：$startRequired",
            (0 until startRequired.length()).any { startRequired.getString(it) == "package" }
        )
    }

    // ── 鉴权 ────────────────────────────────────────────────

    @Test
    fun `没有 token 一律 401，且不泄露工具清单`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", bearer = null)
        assertEquals(401, code)
        val o = JSONObject(body)
        assertTrue(o.has("error"))
        assertFalse(body, body.contains("search_logs"))
    }

    @Test
    fun `错误 token 也是 401`() {
        val port = startServer()
        val (code, _) = rpc(port, """{"jsonrpc":"2.0","id":1,"method":"ping"}""", bearer = "wrong")
        assertEquals(401, code)
    }

    @Test
    fun `健康检查不需要 token，也不吐日志内容`() {
        val port = startServer()
        val conn = URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        assertEquals(200, conn.responseCode)
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        assertTrue(text, text.contains("ok"))
        assertFalse(text, text.contains("IllegalStateException"))
        conn.disconnect()
    }

    // ── 错误路径 ────────────────────────────────────────────

    @Test
    fun `未知方法回 -32601`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","id":4,"method":"resources/list"}""")
        assertEquals(200, code)
        assertEquals(-32601, JSONObject(body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun `未知工具按规范回协议错误 -32602，并列出可用的工具`() {
        // 规范 Tools §Error Handling：Unknown tools 属于 Protocol Errors，
        // 走 JSON-RPC error（-32602），不是 isError 的业务失败。
        val port = startServer()
        val (_, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"drop_database"}}"""
        )
        val err = JSONObject(body).getJSONObject("error")
        assertEquals(-32602, err.getInt("code"))
        val msg = err.getString("message")
        assertTrue(msg, msg.contains("Unknown tool"))
        assertTrue(msg, msg.contains("search_logs"))
    }

    // ── 工具输出 ────────────────────────────────────────────

    @Test
    fun `status 报出窗口行数与采集状态`() {
        val text = callTool(startServer(), "loglens_status")
            .getJSONArray("content").getJSONObject(0).getString("text")
        val o = JSONObject(text)
        assertEquals(7, o.getInt("memory_window_lines"))
        assertEquals(false, o.getBoolean("capturing"))
        assertTrue(o.has("total_lines_read"))
    }

    @Test
    fun `list_crashes 能认出那次崩溃，并给出 index`() {
        val text = callTool(startServer(), "list_crashes")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("[0]"))
        assertTrue(text, text.contains("IllegalStateException"))
        assertTrue(text, text.contains("pid 10461"))
    }

    @Test
    fun `get_crash 返回带编号和崩溃头标记的片段`() {
        val text = callTool(startServer(), "get_crash", """{"index":0}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("IllegalStateException"))
        assertTrue(text, text.contains(">>"))
        // 编号前缀必须和界面一致，否则用户没法按编号在手机上找到那一行
        assertTrue(text, Regex("""L\d+ \| """).containsMatchIn(text))
    }

    @Test
    fun `search_logs 跑 is 语法，并按 L 编号输出`() {
        val text = callTool(startServer(), "search_logs", """{"query":"is:crash","limit":20}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("IllegalStateException"))
        assertTrue(text, Regex("""L\d+ \| """).containsMatchIn(text))
    }

    @Test
    fun `search_logs 对崩溃里的 token 做脱敏`() {
        val text = callTool(startServer(), "search_logs", """{"query":"状态机","redact":true}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertFalse("明文 token 不该出现在返回里：" + text, text.contains("abcdef1234567890"))
    }

    @Test
    fun `search_logs 语法写错时给可读提示，不是静默返回空`() {
        val text = callTool(startServer(), "search_logs", """{"query":"tag~:(["}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("解析失败"))
    }

    @Test
    fun `search_logs 空 query 按参数不合法挡在协议层`() {
        val port = startServer()
        val (_, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"search_logs","arguments":{"query":""}}}"""
        )
        val err = JSONObject(body).getJSONObject("error")
        assertEquals(-32602, err.getInt("code"))
        assertTrue(err.getString("message"), err.getString("message").contains("query"))
    }

    @Test
    fun `get_context 用 id 定位并把命中行标出来`() {
        val head = repo.snapshot().first { it.isCrash }
        val text = callTool(startServer(), "get_context", """{"id":${head.id},"before":3,"after":3}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains(">> L${head.id}"))
        assertTrue(text, text.contains("IllegalStateException"))
    }

    @Test
    fun `get_context 的 id 不存在时说清是被挤掉了`() {
        val text = callTool(startServer(), "get_context", """{"id":999999}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("没有 id=999999"))
    }

    // ── 1.6.53 的四处修复（真机不可达，这里用协议层端到端把语义锁住）──────

    @Test
    fun `list_crashes 接受绝对时间，和 get_crash 用同一套写法`() {
        // 之前 since 只认「15m / 2h」这种相对量，绝对时间被直接拒，
        // 而 get_crash 的 time 又收绝对时间——同一个工具集里两套时间口径。
        for (raw in listOf("2026-12-31", "2026-12-31 00:00:00", "2026-12-31T00:00:00")) {
            val text = callTool(startServer(), "list_crashes", """{"since":"$raw"}""")
                .getJSONArray("content").getJSONObject(0).getString("text")
            assertFalse("$raw 不该被当成非法输入：$text", text.contains("不是合法"))
            assertFalse("$raw 不该被当成非法输入：$text", text.contains("看不懂"))
        }
        // 未来的绝对时间：结果为空，但要说清是「这个时间之后没有崩溃」，不是「没有崩溃」
        val future = callTool(startServer(), "list_crashes", """{"since":"2099-01-01 00:00:00"}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(future, future.contains("之后"))
    }

    @Test
    fun `list_crashes 的非法 since 明说错在哪`() {
        val text = callTool(startServer(), "list_crashes", """{"since":"随便写的"}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("since"))
        assertFalse("不能静默按 24 小时兜底：" + text, text.contains("[0]"))
    }

    @Test
    fun `get_crash 同时给两个选择器时说明按哪个取`() {
        val sig = repo.snapshot().first { it.isCrash }.message.lines().last()
        val text = callTool(startServer(), "get_crash", """{"index":0,"signature":"$sig"}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        // 不许静默丢弃其中一个：要么说清按谁取，要么两个都用上
        assertTrue("多选择器必须解释：" + text, text.contains("signature") && (
            text.contains("忽略") || text.contains("其余") || text.contains("同时")
            ))
    }

    @Test
    fun `search_logs 用 package 查本应用时不会假装没命中`() {
        val text = callTool(startServer(), "search_logs", """{"query":"package:dev.loglens","limit":20}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        // 本应用包名一定认识（bindSelf 钉过），要么命中，要么说清 pid 表里只有自己
        assertTrue(
            "本应用包名不该是 0 命中还一声不响：" + text,
            text.contains("L10") || text.contains("通道") || text.contains("pid:")
        )
    }

    @Test
    fun `空正文的整机日志行不会显示成一片空白`() {
        repo.add(
            LogEntry(
                id = repo.nextId(),
                time = nowStamp(9),
                pid = 10461,
                tid = 10462,
                level = LogLevel.INFO,
                tag = "thermal-service",
                message = ""
            )
        )
        val text = callTool(startServer(), "search_logs", """{"query":"tag:thermal-service"}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue("空正文要说出来，不能只留一个 tag 名：" + text, text.contains("没有正文"))
    }

    // ── 本应用进程名映射 ────────────────────────────────────

    @Test
    fun `本应用的每一代 pid 都认得出来`() {
        val procs = ProcNames()
        procs.bindSelf(10461, "dev.loglens")
        procs.bindSelf(20994, "dev.loglens")
        // 重启后旧进程写的行还在窗口里，旧 pid 也得能映射回本应用
        assertEquals("dev.loglens", procs.nameOf(10461))
        assertEquals("dev.loglens", procs.nameOf(20994))
        assertEquals(2, procs.snapshot().size)
        // ps 表为空时，本应用这几条都不算「外来进程」
        assertEquals(0, procs.foreignCount())
    }
}
