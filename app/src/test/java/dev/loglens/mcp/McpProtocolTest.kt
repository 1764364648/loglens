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

    /** 造一份像真的窗口：普通行 + 一次崩溃 + 崩溃后的系统收尸 */
    private fun seed() {
        fun add(
            level: LogLevel, tag: String, msg: String,
            crash: Boolean = false, cont: Boolean = false
        ) {
            repo.add(
                LogEntry(
                    id = repo.nextId(),
                    time = "12-30 19:20:0${repo.statsSnapshot().total.toInt() % 10}.123",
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
        McpServer.start(0, false, token).getOrThrow()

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
    fun `客户端给较新版本时也回显它，不硬降级`() {
        val port = startServer()
        val (_, body) = rpc(
            port,
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2026-03-01"}}"""
        )
        assertEquals("2026-03-01", JSONObject(body).getJSONObject("result").getString("protocolVersion"))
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
    fun `tools list 给出五个只读工具，inputSchema 都是合法对象`() {
        val port = startServer()
        val (code, body) = rpc(port, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        assertEquals(200, code)
        val tools = JSONObject(body).getJSONObject("result").getJSONArray("tools")
        assertEquals(5, tools.length())
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertEquals(
            listOf("loglens_status", "list_crashes", "get_crash", "search_logs", "get_context"),
            names
        )
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            assertTrue(t.getString("description").isNotEmpty())
            val schema = t.getJSONObject("inputSchema")
            assertEquals("object", schema.getString("type"))
            assertTrue(schema.has("properties"))
            // 每个工具都声明只读，客户端据此可以不弹确认框
            assertTrue(t.getJSONObject("annotations").getBoolean("readOnlyHint"))
        }
        // search_logs 的 query 是必填，漏了 required 客户端会允许空调用
        val search = (0 until tools.length())
            .map { tools.getJSONObject(it) }
            .first { it.getString("name") == "search_logs" }
        assertEquals(
            "query",
            search.getJSONObject("inputSchema").getJSONArray("required").getString(0)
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
    fun `未知工具走 isError 而不是协议错误，模型能读到原因`() {
        val result = callTool(startServer(), "drop_database")
        assertTrue(result.getBoolean("isError"))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("没有这个工具"))
        assertTrue(text, text.contains("search_logs"))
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
    fun `search_logs 空 query 被挡住`() {
        val text = callTool(startServer(), "search_logs", """{"query":""}""")
            .getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, text.contains("不能为空"))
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
}
