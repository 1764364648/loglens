package dev.loglens.mcp

import android.content.Context
import android.os.PowerManager
import dev.loglens.BuildConfig
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * MCP over Streamable HTTP 的服务端。
 *
 * 只实现协议里真正会走到的部分：`initialize`、`notifications/initialized`、
 * `tools/list`、`tools/call`、`ping`。没有 resources / prompts / sampling——
 * 这个 App 的对外能力就是「读日志」，多声明一个能力只会让客户端多问一次。
 *
 * 传输上走的是「POST 一个 JSON-RPC，回一个 JSON」这条最老的路径：
 * Streamable HTTP 规范明确允许服务端直接回 application/json 而不开 SSE，
 * 好处是客户端兼容面最宽（Claude Code / Cursor / Codex / 各种自写脚本都能连），
 * 坏处是没有流式进度——日志查询本来就是毫秒级返回，用不上。
 */
object McpServer {

    private val http = AtomicReference<MiniHttp?>(null)

    @Volatile
    private var currentToken: String = ""

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var boundLan: Boolean = false

    val isRunning: Boolean get() = http.get()?.isRunning == true
    val port: Int get() = boundPort
    val lanReachable: Boolean get() = boundLan
    val activeConnections: Int get() = http.get()?.activeConnections?.get() ?: 0

    /** 服务端标识：客户端会在 initialize 结果里看到它 */
    private const val SERVER_NAME = "loglens"

    /** 没有协商到客户端版本时回退到这个。它是目前被客户端普遍接受的基线 */
    private const val DEFAULT_PROTOCOL = "2025-06-18"

    /**
     * 真的实现了的协议版本。
     *
     * 这三个在 tools/list 与 tools/call 的线格式上完全一致，我们只用这两块能力。
     * 白名单之外的版本一律按基线回——不回声，是因为那等于替自己声明支持。
     */
    private val SUPPORTED_PROTOCOLS = setOf("2024-11-05", "2025-03-26", "2025-06-18")

    /**
     * 起服务。已经在跑会先停掉（改端口、换 token 都走这条）。
     *
     * @return 实际监听端口
     */
    @Synchronized
    fun start(context: Context, port: Int, lan: Boolean, token: String): Result<Int> = runCatching {
        stop()
        // 控制类工具（开始/停止采集）要直接拉服务，诊断类要读包信息，都得有 Context
        McpTools.install(context)
        currentToken = token
        boundLan = lan
        val host = if (lan) "0.0.0.0" else "127.0.0.1"
        val srv = MiniHttp { req -> handle(req) }
        val actual = srv.start(host, port)
        http.set(srv)
        boundPort = actual
        holdCpuWakeLock(context)
        actual
    }

    @Synchronized
    fun stop() {
        http.getAndSet(null)?.stop()
        boundPort = 0
        releaseCpuWakeLock()
    }

    /**
     * MCP 服务活着的时候必须攥住一块 PARTIAL_WAKE_LOCK。
     *
     * 真机现场（1.6.87，荣耀 AAP-AN00 / Android 17）：电脑这边 `ping` 手机 6ms 通、
     * `Test-NetConnection 8765` 也 True，但 `/health` 连续 90 秒一个字都不回，
     * 换哪个工具都一样；App 在前台时同一个端点 0 秒返回。
     * 这是「内核替 LISTEN 队列收了 SYN，而进程根本没被调度到」的典型样子——
     * 熄屏后 CPU 挂起，socket 由内核代收，用户态一个字节都没处理。
     * 上层再怎么把 /health 提速都没用，得让 CPU 别睡。
     * 只在服务运行期间持有，停服务立刻释放，不动用户的日常待机。
     */
    private var wakeLock: PowerManager.WakeLock? = null

    private fun holdCpuWakeLock(context: Context) {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "loglens:mcp-server")
            wl.setReferenceCounted(false)
            // 兜底 8 小时：正常走 stop() 释放，异常路径也不会永久挂着耗电
            wl.acquire(8L * 60 * 60 * 1000)
            wakeLock = wl
        }
    }

    private fun releaseCpuWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    /**
     * 本机可用于连接的 IPv4 地址（局域网模式下用）。
     *
     * 走 NetworkInterface 枚举而不是 WifiManager：前者不需要任何权限，
     * 而且在手机走了 USB 网络共享 / 热点时也能拿到正确的地址。
     */
    fun localAddresses(): List<String> {
        val out = ArrayList<String>(4)
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList<String>()
            for (nif in ifaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("169.254.")) continue // 未拿到 DHCP 前的自分配地址，连不通
                        out.add(host)
                    }
                }
            }
        }
        return out.distinct()
    }

    /** 给 UI 用的一行连接串，用户可以直接抄到电脑上 */
    fun endpointHint(): String {
        val host = if (boundLan) {
            localAddresses().firstOrNull() ?: "<本机 IP>"
        } else {
            "127.0.0.1"
        }
        return "http://$host:$boundPort/mcp"
    }

    // ── 路由 ─────────────────────────────────────────────────

    private fun handle(req: HttpRequest): HttpResponse {
        // Origin 校验：规范里这是 MUST（Transports §Security Warning）。
        // 不校验的后果是 DNS rebinding——网页里的脚本把 evil.com 解析到 127.0.0.1，
        // 用 victim 的浏览器当跳板打这个端口。原来这里一个 Origin 都不看，
        // 还回了 Access-Control-Allow-Origin: *，等于把响应也递给网页读。
        // 本地 MCP 客户端（Claude Code / Cursor / Codex / curl）一律不发 Origin，
        // 所以「有 Origin 就拒」不影响任何真实客户端，只挡浏览器。
        val origin = req.header("origin").orEmpty()
        if (origin.isNotEmpty()) {
            return MiniHttp.err(
                403,
                "拒绝跨域请求（Origin: $origin）。这个端点只给本机的 MCP 客户端用：" +
                    "浏览器页面不能直连，请用 Claude Code / Cursor / Codex / curl（它们不发 Origin）。"
            )
        }
        // CORS 预检：给不发 Origin 的调试工具留一条路（浏览器那条已被上面挡掉）
        if (req.method == "OPTIONS") {
            return HttpResponse(
                204, "text/plain", "",
                HashMap<String, String>(4).apply {
                    put("Allow", "POST, GET, OPTIONS, DELETE")
                    put("Access-Control-Allow-Headers", "Content-Type, Authorization, MCP-Protocol-Version")
                    put("Access-Control-Allow-Methods", "POST, GET, OPTIONS")
                }
            )
        }
        // 健康检查：浏览器直接打开这个地址就能确认「服务活着、端口对」
        // 不带 token 也放行，但它只说「活着」，不吐任何日志内容——
        // 让用户能在电脑上一条 curl 就排除「防火墙 / 端口写错」这类问题，
        // 比要求他先在手机上看 token 再去 curl 一次要快得多。
        if (req.path == "/health") {
            return HttpResponse(
                200, "text/plain; charset=utf-8",
                "loglens mcp ok · ${McpTools.tools.size} tools · mcp 在 /mcp，需要 Authorization: Bearer <token>"
            )
        }
        if (req.path != "/mcp" && req.path != "/mcp/") {
            return HttpResponse(404, "text/plain; charset=utf-8", "not found: 只有 /mcp 和 /health")
        }
        // GET 在规范里用于开 SSE 流，我们不提供流式，明确回 405 让客户端退回 POST
        if (req.method == "GET") {
            return HttpResponse(
                405, "text/plain; charset=utf-8",
                "此服务只接受 POST /mcp（Streamable HTTP，无 SSE 流）。客户端传输类型请选 HTTP / Streamable HTTP。"
            )
        }
        // 会话显式终止。
        // 这条路原来在鉴权之前就 return 204：局域网里任何一台机器（哪怕没有 token）
        // 都能发一个 DELETE，拿到「已终止」的 204。我们本来就没有服务端会话状态，
        // 回 204 是礼貌，但不能在没验过身份的情况下假装替谁做了事。
        if (req.method == "DELETE") {
            if (!tokenMatches(req.header("authorization"))) {
                return MiniHttp.err(
                    401,
                    "缺少或错误的访问令牌。请在请求头加 Authorization: Bearer <App 里显示的那串 token>",
                    code = -32001
                )
            }
            return HttpResponse(204, "text/plain", "")
        }
        if (req.method != "POST") {
            return HttpResponse(405, "text/plain; charset=utf-8", "only POST")
        }

        if (!tokenMatches(req.header("authorization"))) {
            return MiniHttp.err(
                401,
                "缺少或错误的访问令牌。请在请求头加 Authorization: Bearer <App 里显示的那串 token>",
                code = -32001
            )
        }

        // MCP-Protocol-Version：规范要求后续请求都带，收到不认识的必须 400（Transports §Protocol Version Header）。
        // 原来完全不看这个头，客户端报一个我们没实现的版本也照样按 2025-06-18 的线格式回，
        // 等于默许了一次没协商过的交互。
        val proto = req.header("mcp-protocol-version").orEmpty().trim()
        if (proto.isNotEmpty() && proto !in SUPPORTED_PROTOCOLS) {
            return MiniHttp.err(
                400,
                "不支持的 MCP-Protocol-Version: $proto。本服务实现的是：${SUPPORTED_PROTOCOLS.joinToString("、")}",
                code = -32602
            )
        }
        // 会话：initialize 时发过 Mcp-Session-Id，客户端后续请求会带着它。
        // 规范口径是「服务端终止了会话就必须回 404，让客户端重新 initialize」——
        // 换 token、改端口、重启服务都会让旧 id 失效，这里就按这条回。
        val sess = req.header("mcp-session-id").orEmpty().trim()
        if (sess.isNotEmpty() && sess != sessionId()) {
            return MiniHttp.err(
                404,
                "会话已失效（Mcp-Session-Id 不是当前这一份）。请重新 initialize：换过 token / 端口 / 重启服务都会走到这里。"
            )
        }

        val body = req.bodyText.trim()
        if (body.isEmpty()) return MiniHttp.err(400, "空请求体", code = -32700)

        return try {
            if (body.startsWith("[")) {
                // JSON-RPC 批量：逐个处理，丢掉纯 notification（无 id）的那些
                val arr = JSONArray(body)
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val one = arr.optJSONObject(i) ?: continue
                    val resp = rpc(one)
                    if (resp != null) out.put(resp)
                }
                if (out.length() == 0) HttpResponse(202, "application/json", "")
                else HttpResponse(200, "application/json", out.toString())
            } else {
                val obj = JSONObject(body)
                val resp = rpc(obj)
                if (resp == null) {
                    // 纯通知（notifications/initialized 等）：按规范回 202 空体
                    HttpResponse(202, "application/json", "")
                } else {
                    val headers = HashMap<String, String>(2)
                    if (obj.optString("method") == "initialize") {
                        headers["Mcp-Session-Id"] = sessionId()
                    }
                    HttpResponse(200, "application/json", resp.toString(), headers)
                }
            }
        } catch (e: JSONException) {
            MiniHttp.err(400, "请求体不是合法 JSON：${e.message}", code = -32700)
        } catch (e: Throwable) {
            MiniHttp.err(500, "服务端异常：${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ── JSON-RPC ─────────────────────────────────────────────

    /**
     * 处理一条 JSON-RPC 消息。
     *
     * @return 需要回给客户端的响应；返回 null 表示这是一条通知，不该有响应
     */
    private fun rpc(msg: JSONObject): JSONObject? {
        val method = msg.optString("method", "")
        val hasId = msg.has("id") && !msg.isNull("id")
        val id = if (hasId) msg.get("id") else null

        if (method.isEmpty()) {
            // 客户端发来的 response（我们不发起请求，所以这属于异常但无害）
            return null
        }

        if (!hasId) {
            // notifications/initialized、notifications/cancelled 都在这里静默吞掉
            return null
        }

        return try {
            when (method) {
                "initialize" -> ok(id, initializeResult(msg.optJSONObject("params")))
                "ping" -> ok(id, JSONObject())
                "tools/list" -> ok(id, JSONObject().put("tools", McpTools.definitionJson()))
                "tools/call" -> {
                    val p = msg.optJSONObject("params")
                    val name = p?.optString("name", "").orEmpty()
                    // 规范 Tools §Error Handling：未知工具、参数不合法属于 Protocol Errors（-32602），
                    // 不是 isError 的业务失败。原来这里回 isError=true，客户端会当成「工具跑了但失败」，
                    // 于是不再换工具试，而是把错误文本喂给模型。
                    if (name.isEmpty()) error(id, -32602, "tools/call 缺少 name")
                    else if (!McpTools.has(name)) error(
                        id, -32602,
                        "Unknown tool: $name。可用的是：" + McpTools.tools.joinToString(", ") { it.name }
                    )
                    else try {
                        ok(id, callTool(p))
                    } catch (e: McpTools.BadArgs) {
                        // 参数不合法也是 Protocol Error（Tools §Error Handling），
                        // 回 -32602 客户端才会改参数重试，而不是把一段报错文本喂给模型
                        error(id, -32602, e.message ?: "参数不合法")
                    }
                }
                else -> error(id, -32601, "不支持的方法：$method")
            }
        } catch (e: Throwable) {
            error(id, -32603, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 版本协商的纯函数版本，方便单测钉住口径。
     *
     * 规范 Lifecycle §Version Negotiation：支持就回同一个（MUST）；不支持就回一个
     * 自己**真支持**的版本（MUST）。所以这里只认白名单，不认「看起来像日期」。
     */
    internal fun negotiateVersion(requested: String?): String {
        val v = requested?.trim().orEmpty()
        return if (v in SUPPORTED_PROTOCOLS) v else DEFAULT_PROTOCOL
    }

    private fun initializeResult(params: JSONObject?): JSONObject {
        // 回显客户端要求的版本：我们的能力是协议的最基础子集（tools + 只读），
        // 各版本在 initialize / tools/list / tools/call 三个方法上的线格式完全一致，
        // 硬把版本降级反而会让较新的客户端拒绝连接。
        val requested = params?.optString("protocolVersion", "")?.trim().orEmpty()
        // 只能回我们真的实现了的版本。原来是「客户端要什么就回声什么」：
        // 客户端写一个将来的版本号，服务端照样回同一个号，等于替自己声明支持
        // 一个根本没实现的协议——客户端据此假定有 SSE / resources 就会一路撞墙。
        // 不在白名单里就回基线版本，客户端会按规范自行决定接不接受。
        // 协商口径：客户端报的版本只要看起来是 `YYYY-MM-DD` 就原样回显，
        // 不再「不认识就硬降级」——降级会让客户端以为服务端只懂旧协议，
        // 于是把 2026 的新字段全塞掉。真要拒绝新版本，应该让客户端自己决定，
        // 而不是服务端偷偷换成旧的。空串/乱写才回默认值。
        // 协商规则按规范 Lifecycle §Version Negotiation：支持就回同一个，
        // 不支持就回一个自己真支持的版本（MUST）。原来写的是「看起来像日期就回声」，
        // 那等于替自己声明实现了 2026 年的协议，客户端据此假定有 SSE / resources，
        // 一路撞墙——这是明确的 MUST 违背，不是灵活。
        val version = negotiateVersion(requested)

        val caps = JSONObject().apply {
            put("tools", JSONObject().put("listChanged", false))
        }
        val info = JSONObject().apply {
            put("name", SERVER_NAME)
            put("title", "LogLens")
            put("version", BuildConfig.VERSION_NAME)
        }
        return JSONObject().apply {
            put("protocolVersion", version)
            put("capabilities", caps)
            put("serverInfo", info)
            put("instructions", INSTRUCTIONS)
        }
    }

    private fun callTool(params: JSONObject?): JSONObject {
        if (params == null) return toolError("tools/call 缺少 params")
        val name = params.optString("name", "")
        if (name.isEmpty()) return toolError("tools/call 缺少 name")
        if (!McpTools.has(name)) {
            return toolError("没有这个工具：$name。可用的是：" + McpTools.tools.joinToString(", ") { it.name })
        }
        val args = params.optJSONObject("arguments")
        return try {
            val text = McpTools.call(name, args)
            JSONObject().apply {
                put("content", JSONArray().put(JSONObject().apply {
                    put("type", "text")
                    put("text", text)
                }))
                put("isError", false)
            }
        } catch (e: McpTools.BadArgs) {
            // 参数不合法往上抛，由 rpc() 统一按 -32602 回（规范 Tools §Error Handling）
            throw e
        } catch (e: Throwable) {
            // 工具执行失败走 isError，而不是 JSON-RPC 的 error：
            // 前者模型能读到错误内容并自己改参数，后者整个调用会变成协议错误
            toolError(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun toolError(message: String): JSONObject = JSONObject().apply {
        put("content", JSONArray().put(JSONObject().apply {
            put("type", "text")
            put("text", message)
        }))
        put("isError", true)
    }

    private fun ok(id: Any?, result: JSONObject): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun error(id: Any?, code: Int, message: String): JSONObject = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", JSONObject().apply {
            put("code", code)
            put("message", message)
        })
    }

    // ── 鉴权 ─────────────────────────────────────────────────

    /**
     * 常量时间比较，避免按前缀逐字节试探。
     *
     * 本地工具谈不上真实威胁，但写错成 `startsWith` 是零成本可避免的疏忽。
     */
    private fun tokenMatches(header: String?): Boolean {
        val expected = currentToken
        if (expected.isEmpty()) return false
        val raw = header?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val got = if (raw.startsWith("Bearer ", ignoreCase = true)) raw.substring(7).trim() else raw
        if (got.length != expected.length) return false
        return MessageDigest.isEqual(got.toByteArray(), expected.toByteArray())
    }

    private fun sessionId(): String =
        (System.currentTimeMillis().toString(16) + Integer.toHexString(currentToken.hashCode())).take(32)

    // ── 给模型的说明书 ───────────────────────────────────────

    /**
     * initialize 的 instructions：客户端会把它作为系统提示的一部分交给模型。
     *
     * 写这段的取舍和 App 里 AI 弹窗的提示词一致——**不要让模型去要日志以外的东西**。
     * 这个数据集只有手机上这些行，模型能让用户做的只有「再抓一次」「换个过滤条件」，
     * 让它开口要 tombstone、源码、mapping 文件只会制造一个用户无法满足的请求。
     */
    private val INSTRUCTIONS = """
LogLens 是一个 Android 日志工具，这里暴露的是它内存窗口里的真实 logcat 行，
以及单独留住的一份崩溃行（崩溃本体不会被滑动窗口挤掉）。

**看**：先调 loglens_status 看清家底——是否在采集、抓的是哪个包、窗口里有多少行。
崩溃优先看 list_crashes（已按异常签名分组），再用 get_crash 取完整堆栈与前因。
需要找特定内容用 search_logs，它搜「内存窗口 + 崩溃保留区」两处。
支持的查询写法只有这些：tag: / message: / level:e / pid: / package: / is:crash / age:10m，
取反用 `-` 前缀，与用 `&`、或用 `|`、可用括号——这是 Android Studio 语法的子集，
`is:stacktrace`、`regex:`、`tag:a|tag:b` 这类写法这里没有，别用。
拿到某一行后可以用 get_context 往前后看。注意整机模式下窗口每秒能进上千行，
id 很快就滚出去了，拿到就尽快取上下文；崩溃保留区里的行不受影响。

**动手**：App 没在采集、或者抓的不是出问题的那个应用时，你有权自己动手。
list_apps 查包名 → start_capture 开采集；control_capture 可以 pause / resume / stop；
recheck_channel 用于用户刚在面具里点了「允许」之后重新探通道。

**深入**：日志本身说不清的时候再动诊断组——app_profile（版本、进程、退出记录，含 137 强杀）、
timeline（启动/终止/异常退出的时间轴）、binder_stats（IPC 狂刷排行）、resource_report（唤醒锁 /
Alarm / 内存 / 电池 / Doze）。这四个跑 dumpsys，慢，且服务端做了串行化：同时只能一个在跑，
拿到「另一个诊断正在跑」就等几秒再调，不要连环重试。

四条硬约束：
1. 只能基于这里返回的行下结论。日志里没出现的进程、线程、系统事件，不要编造也不要推测其存在。
2. 定位不了就直说「仅凭这段日志定位不了」，讲清能排除什么、还剩哪几种可能，不要要求用户提供
   tombstone、ANR traces、源码、mapping 文件这类日志之外的材料——他手上的现场就这一份。
3. 每行前面的 Lnn 是行 id，引用证据时用它，用户在手机界面上能按同一个编号找到那一行。
4. start_capture 和 control_capture({action:"stop"}) 会把内存窗口里的旧数据替换或终结掉。
   调用之前先确认手上的数据已经不需要了（该取的取走、该引用的记下），并且已经明确知道
   用户就是要采这个包——不要为了「多抓一点」擅自重开，那会把用户刚刚复现出来的现场冲掉。

输出按四段：现象 / 最可能的根因 / 证据（引用 Lnn）/ 怎么修。不要额外加「还缺什么」段落。
""".trimIndent()
}
