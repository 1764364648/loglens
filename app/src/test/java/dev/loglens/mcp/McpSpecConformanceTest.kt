package dev.loglens.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对着 MCP 2025-06-18 规范钉住几处 MUST。
 *
 * 审计时发现的偏差：版本协商「看起来像日期就回声」、未知工具回 isError、必填参数不校验。
 * 这三条都是规范里写死的口径，靠人记不住，写在这里。
 */
class McpSpecConformanceTest {

    @Test
    fun `版本协商只认白名单，未来版本号不回声`() {
        // 支持的就回同一个（MUST）
        assertEquals("2025-06-18", McpServer.negotiateVersion("2025-06-18"))
        assertEquals("2025-03-26", McpServer.negotiateVersion("2025-03-26"))
        // 不支持的必须回一个自己真支持的版本，不能把对方的号原样回声
        assertEquals("2025-06-18", McpServer.negotiateVersion("2026-07-28"))
        assertEquals("2025-06-18", McpServer.negotiateVersion("2099-01-01"))
        // 乱写 / 空
        assertEquals("2025-06-18", McpServer.negotiateVersion(""))
        assertEquals("2025-06-18", McpServer.negotiateVersion(null))
        assertEquals("2025-06-18", McpServer.negotiateVersion("1.0.0"))
    }

    @Test
    fun `工具清单的字段与注解名按规范写`() {
        val arr = McpTools.definitionJson()
        assertEquals(13, arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i)
            assertTrue(t.has("name"))
            assertTrue(t.has("description"))
            val schema = t.getJSONObject("inputSchema")
            assertEquals("object", schema.getString("type"))
            val ann = t.getJSONObject("annotations")
            // 规范字段名是 readOnlyHint / destructiveHint / idempotentHint / openWorldHint
            assertTrue(ann.has("readOnlyHint"))
            assertTrue(ann.has("destructiveHint"))
            assertTrue(ann.has("idempotentHint"))
            assertTrue(ann.has("openWorldHint"))
        }
    }

    @Test
    fun `写操作在注解里标成非只读`() {
        val arr = McpTools.definitionJson()
        val byName = (0 until arr.length()).associate { i ->
            val t = arr.getJSONObject(i)
            t.getString("name") to t.getJSONObject("annotations")
        }
        assertTrue(byName.getValue("loglens_status").getBoolean("readOnlyHint"))
        assertTrue(byName.getValue("search_logs").getBoolean("readOnlyHint"))
        assertFalse(byName.getValue("start_capture").getBoolean("readOnlyHint"))
        assertFalse(byName.getValue("control_capture").getBoolean("readOnlyHint"))
    }

    @Test
    fun `缺必填参数当场报错，不静默跑默认值`() {
        val e = runCatching { McpTools.call("search_logs", JSONObject()) }.exceptionOrNull()
        assertTrue(e is McpTools.BadArgs)
        assertTrue(e!!.message!!.contains("query"))

        val e2 = runCatching { McpTools.call("get_context", JSONObject()) }.exceptionOrNull()
        assertTrue(e2 is McpTools.BadArgs)
        assertTrue(e2!!.message!!.contains("id"))
    }

    @Test
    fun `空白字符串不算给了参数`() {
        val e = runCatching { McpTools.call("search_logs", JSONObject().put("query", "  ")) }
            .exceptionOrNull()
        assertTrue(e is McpTools.BadArgs)
    }

    @Test
    fun `未知工具按 -32602 的语义走，不是 isError`() {
        // 服务端用 has() 判断后回协议错误；这里钉住「清单里没有它」
        assertFalse(McpTools.has("delete_all_logs"))
        assertTrue(McpTools.has("loglens_status"))
    }
}
