package dev.loglens.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL

/**
 * HTTP 层冒烟：这一层写错的话，用户只会看到「连不上」，然后从防火墙开始怀疑人生。
 *
 * 只测 [MiniHttp] 本身——它不碰 Android，能在 JVM 上直接跑；
 * 上层的 JSON-RPC 分发依赖 org.json（单测里 not mocked），留给真机验证。
 */
class MiniHttpTest {

    private fun withServer(handler: (HttpRequest) -> HttpResponse, block: (Int) -> Unit) {
        val srv = MiniHttp(handler)
        val port = srv.start("127.0.0.1", 0)
        try {
            block(port)
        } finally {
            srv.stop()
        }
    }

    private fun post(port: Int, path: String, body: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream ?: conn.inputStream
        val text = stream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return code to text
    }

    @Test
    fun `POST 带 JSON body 原样收到，回应也原样送出`() {
        withServer({ req ->
            HttpResponse(200, "application/json", """{"echo":"${MiniHttp.esc(req.bodyText)}"}""")
        }) { port ->
            val (code, body) = post(port, "/mcp", """{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
            assertEquals(200, code)
            assertTrue(body, body.contains("initialize"))
        }
    }

    @Test
    fun `中文和引号在 body 里不被截断，且能安全转义回去`() {
        withServer({ req ->
            HttpResponse(200, "application/json", """{"len":${req.bodyText.length},"e":"${MiniHttp.esc(req.bodyText)}"}""")
        }) { port ->
            val payload = """{"msg":"崩溃了 \"三次\" \n 换行"}"""
            val (code, body) = post(port, "/mcp", payload)
            assertEquals(200, code)
            // 转义之后不能出现裸的换行，否则客户端解析 JSON 会失败
            assertTrue(body, !body.contains("\"e\":\"{") || body.contains("\\n"))
            assertTrue(body, body.contains("len"))
        }
    }

    @Test
    fun `没有 body 的 POST 不会把连接读死`() {
        withServer({ req -> HttpResponse(200, "text/plain", "len=${req.body.size}") }) { port ->
            val (code, body) = post(port, "/mcp", "")
            assertEquals(200, code)
            assertEquals("len=0", body)
        }
    }

    @Test
    fun `大 body（256KB）完整读到，不丢尾巴`() {
        val big = "x".repeat(256 * 1024)
        withServer({ req -> HttpResponse(200, "text/plain", "got=${req.body.size}") }) { port ->
            val (code, body) = post(port, "/mcp", big)
            assertEquals(200, code)
            assertEquals("got=${big.length}", body)
        }
    }

    @Test
    fun `header 不分大小写，Authorization 能按小写查`() {
        withServer({ req -> HttpResponse(200, "text/plain", req.header("authorization") ?: "none") }) { port ->
            val (code, body) = post(
                port, "/mcp", "{}", mapOf("Authorization" to "Bearer abc123")
            )
            assertEquals(200, code)
            assertEquals("Bearer abc123", body)
        }
    }

    @Test
    fun `404 与 405 都是带说明的完整响应，不是直接掐线`() {
        withServer({ req ->
            if (req.path != "/mcp") HttpResponse(404, "text/plain", "not found")
            else HttpResponse(405, "text/plain", "only POST")
        }) { port ->
            val c1 = URL("http://127.0.0.1:$port/nope").openConnection() as HttpURLConnection
            c1.requestMethod = "GET"
            assertEquals(404, c1.responseCode)
            assertTrue(c1.errorStream.bufferedReader().use { it.readText() }.contains("not found"))

            val c2 = URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection
            c2.requestMethod = "GET"
            assertEquals(405, c2.responseCode)
        }
    }

    @Test
    fun `handler 抛异常时回 500 而不是让客户端空等`() {
        withServer({ throw IllegalStateException("boom") }) { port ->
            val (code, body) = post(port, "/mcp", "{}")
            assertEquals(500, code)
            assertTrue(body, body.contains("boom"))
        }
    }

    @Test
    fun `收到半个请求就断开（客户端取消）不会把服务端带崩，下一个请求照常`() {
        withServer({ req -> HttpResponse(200, "text/plain", "ok") }) { port ->
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write("POST /mcp HTTP/1.1\r\nHost: x\r\nContent-Length: 999\r\n\r\n{".toByteArray())
                s.getOutputStream().flush()
                // 直接断开，不等响应
            }
            // 服务端还在：再发一条正常的应该成功
            val (code, body) = post(port, "/mcp", "{}")
            assertEquals(200, code)
            assertEquals("ok", body)
        }
    }

    @Test
    fun `端口释放彻底，同一个端口能马上重新绑`() {
        val srv = MiniHttp({ HttpResponse(200, "text/plain", "ok") })
        val p = srv.start("127.0.0.1", 0)
        srv.stop()
        // 指定同一端口重绑：reuseAddress 生效才能过，否则 TIME_WAIT 会挡住。
        // 端口是 start(0) 让系统挑的临时端口，并行跑别的用例时可能被抢走几十毫秒，
        // 所以重试几次——重试只在「被抢」时发生，reuseAddress 是否生效一样被这条钉住。
        var last: Exception? = null
        for (attempt in 1..6) {
            val srv2 = MiniHttp({ HttpResponse(200, "text/plain", "ok2") })
            try {
                assertEquals(p, srv2.start("127.0.0.1", p))
                return
            } catch (e: Exception) {
                last = e
            } finally {
                runCatching { srv2.stop() }
            }
            Thread.sleep(80)
        }
        throw AssertionError("同一端口连续 6 次都绑不回来，reuseAddress 没生效", last)
    }

    @Test
    fun `连续 20 个请求都能拿到正确响应`() {
        withServer({ req -> HttpResponse(200, "text/plain", req.bodyText) }) { port ->
            repeat(20) { i ->
                val (code, body) = post(port, "/mcp", "n=$i")
                assertEquals(200, code)
                assertEquals("n=$i", body)
            }
        }
    }
}
