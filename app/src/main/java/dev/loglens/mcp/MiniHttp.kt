package dev.loglens.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 极简 HTTP/1.1 服务器，只服务 MCP 那一种流量。
 *
 * 为什么不引 Ktor / NanoHTTPD：这个 App 的安装包只有 2.5MB，Ktor 一条依赖就多 1~2MB，
 * 而我们只需要「收一个 POST 的 JSON、回一个 JSON」。手写两百行，体积零增长，
 * 也不用担心某个库突然把 minSdk 抬到 29（几个现成的 Android MCP 库都要求 29）。
 *
 * 刻意不做的事：
 * - 不做 keep-alive，每个请求回 `Connection: close`。MCP 客户端一次只发几个请求，
 *   复用连接省下的握手时间毫无意义，而一旦要处理分块编码/管线化就容易写错。
 * - 不做 TLS。本地回环和受信局域网内用，TLS 要证书要信任链，收益是零。
 * - 不做 chunked 请求体。客户端发 JSON 一定带 Content-Length。
 */
class MiniHttp(private val handler: (HttpRequest) -> HttpResponse) {

    private var server: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val connSeq = AtomicInteger(0)

    /** 同时在处理的连接数 */
    val activeConnections = AtomicInteger(0)

    val isRunning: Boolean get() = running.get()

    /**
     * 起服务，返回实际监听端口（传 0 时由系统分配）。
     *
     * @param host "0.0.0.0" 局域网可达；"127.0.0.1" 只给 adb forward 用
     */
    @Synchronized
    fun start(host: String, port: Int): Int {
        stop()
        val ss = ServerSocket()
        // 局域网模式下允许端口被 TIME_WAIT 占着时立刻重用，否则改完端口再改回去会起不来
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(host, port), 16)
        server = ss
        running.set(true)
        Thread({
            while (running.get()) {
                val s = try {
                    ss.accept()
                } catch (e: Exception) {
                    // close() 会让 accept 抛 SocketException，这是正常退出路径
                    if (!running.get()) break else continue
                }
                // 连接数封顶：自用工具几十个并发已远超真实场景，不封顶的话被扫描时线程会无限膨胀
                if (activeConnections.get() >= MAX_CONNECTIONS) {
                    runCatching { s.close() }
                    continue
                }
                activeConnections.incrementAndGet()
                Thread({ serve(s) }, "mcp-conn-${connSeq.incrementAndGet()}").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "mcp-accept").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            // 读不出请求（头超 32KB / body 超 4MB / 半截断开）时原来直接 return，
            // 客户端只看到连接被关，像是服务挂了。回一句 400 让它知道是请求本身的问题。
            // 读不出请求时原来只有一句「请求没读完整」。真正的原因可能是
            // 「body 用了 chunked」——那是协议层不支持的写法，必须单独说清，
            // 否则调用方只会以为「我发的东西丢了」，然后原样重试一遍。
            val req = try {
                readRequest(input)
            } catch (e: BadRequest) {
                runCatching { writeResponse(socket.getOutputStream(), err(400, e.message ?: "请求不合法", code = -32600)) }
                return
            } ?: run {
                runCatching {
                    writeResponse(socket.getOutputStream(),
                        err(400, "请求没读完整：请求头超过 32KB、body 超过 4MB，或者连接中途断了", code = -32600))
                }
                return
            }
            val resp = try {
                handler(req)
            } catch (e: Throwable) {
                err(500, e.message ?: e.javaClass.simpleName)
            }
            writeResponse(socket.getOutputStream(), resp)
        } catch (_: Throwable) {
            // 客户端提前断开、读超时都走这里：一个连接的失败不能影响下一个
        } finally {
            activeConnections.decrementAndGet()
            runCatching { socket.close() }
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        if (lines.isEmpty()) return null
        val start = lines[0].split(' ')
        if (start.size < 2) return null
        val method = start[0].uppercase()
        val path = start[1].substringBefore('?')
        val query = start[1].substringAfter('?', "")

        val headers = HashMap<String, String>(8)
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val c = line.indexOf(':')
            if (c <= 0) continue
            headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
        }

        // chunked 请求体：本服务不做分块解码（见类注释）。但绝不能只说「请求没读完整」——
        // 很多 HTTP 客户端在 body 较大或流式发送时会自动改成 chunked，
        // 调用方看到的是「0 响应/400」，而真正要做的是加一个 Content-Length。
        val te = headers["transfer-encoding"].orEmpty()
        if (te.contains("chunked", ignoreCase = true)) {
            throw BadRequest(
                "本服务不支持 chunked 请求体（Transfer-Encoding: chunked）。" +
                    "请带 Content-Length 发完整 JSON，例如 curl -H 'Content-Type: application/json' --data-binary @body.json。"
            )
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > MAX_BODY) {
            throw BadRequest("请求体超过上限：Content-Length=$len，单次最多 ${MAX_BODY / 1024 / 1024} MB。")
        }
        val body = if (len > 0) readExactly(input, len) else ByteArray(0)
        if (body == null) return null
        return HttpRequest(method, path, query, headers, body)
    }

    /** 读到 `\r\n\r\n` 为止，返回头部原文（不含结尾空行） */
    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream(512)
        var matched = 0
        val tail = byteArrayOf(CR, LF, CR, LF)
        while (buf.size() < MAX_HEAD) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            if (b.toByte() == tail[matched]) {
                matched++
                if (matched == 4) {
                    val all = buf.toString("ISO-8859-1")
                    return all.substring(0, all.length - 4)
                }
            } else {
                matched = if (b.toByte() == tail[0]) 1 else 0
            }
        }
        return null
    }

    private fun readExactly(input: InputStream, len: Int): ByteArray? {
        val out = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(out, read, len - read)
            if (n < 0) return null
            read += n
        }
        return out
    }

    private fun writeResponse(out: OutputStream, resp: HttpResponse) {
        val bytes = (resp.body ?: "").toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(resp.status).append(' ').append(statusText(resp.status)).append("\r\n")
        sb.append("Content-Type: ").append(resp.contentType).append("\r\n")
        sb.append("Content-Length: ").append(bytes.size).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, Authorization, Mcp-Session-Id, MCP-Protocol-Version\r\n")
        sb.append("Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n")
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id\r\n")
        resp.headers?.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        406 -> "Not Acceptable"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    /** 读请求阶段的「这不是我们能处理的东西」，带一句能照着改的说明 */
    private class BadRequest(message: String) : Exception(message)

    companion object {
        private const val CR: Byte = 13
        private const val LF: Byte = 10
        private const val MAX_HEAD = 32 * 1024
        private const val MAX_BODY = 4 * 1024 * 1024
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_CONNECTIONS = 32

        fun esc(s: String): String = buildString(s.length + 8) {
            for (c in s) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c < ' ') {
                        append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        append(c)
                    }
                }
            }
        }

        /** 统一的错误响应，保证 JSON-RPC 的 error 形状 */
        fun err(httpStatus: Int, message: String, jsonRpcId: String? = null, code: Int = -32603): HttpResponse =
            HttpResponse(
                httpStatus,
                "application/json",
                """{"jsonrpc":"2.0","id":${jsonRpcId ?: "null"},"error":{"code":$code,"message":"${esc(message)}"}}"""
            )
    }
}

data class HttpRequest(
    val method: String,
    val path: String,
    val query: String,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun header(name: String): String? = headers[name.lowercase()]
    val bodyText: String get() = body.toString(Charsets.UTF_8)
}

data class HttpResponse(
    val status: Int,
    val contentType: String = "application/json",
    val body: String? = null,
    val headers: Map<String, String>? = null
)
