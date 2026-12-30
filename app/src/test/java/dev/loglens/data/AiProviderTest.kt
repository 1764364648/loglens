package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiProviderTest {

    @Test
    fun `六家端点都能认出来`() {
        val cases = mapOf(
            "https://api.deepseek.com/v1" to "deepseek",
            "https://api.openai.com/v1" to "openai",
            "https://api.moonshot.cn/v1" to "kimi",
            "https://dashscope.aliyuncs.com/compatible-mode/v1" to "qwen",
            "https://open.bigmodel.cn/api/paas/v4" to "glm",
            "https://generativelanguage.googleapis.com/v1beta/openai" to "gemini",
        )
        cases.forEach { (url, id) ->
            assertEquals(url, id, providerOf(url).id)
        }
    }

    @Test
    fun `认不出的地址当自定义不乱套规则`() {
        val p = providerOf("https://my-gateway.internal/v1")
        assertTrue(p.isCustom)
        assertEquals(0, p.cacheMinTokens)
    }

    @Test
    fun `只有 Kimi 会带 TTL 参数`() {
        assertTrue(providerOf("https://api.moonshot.cn/v1").ttlParam)
        listOf(
            "https://api.deepseek.com/v1",
            "https://api.openai.com/v1",
            "https://generativelanguage.googleapis.com/v1beta/openai",
        ).forEach { assertFalse(it, providerOf(it).ttlParam) }
    }

    @Test
    fun `命中时如实报数字`() {
        val note = cacheNote(900, 1200, providerOf("https://api.openai.com/v1"))
        assertEquals("命中缓存 900 / 1200 token", note)
    }

    @Test
    fun `太短要说明是没资格而不是坏了`() {
        // 用 OpenAI 的 1024 门槛：300 token 确实不够。DeepSeek 是 64 一档，300 早就够了。
        val note = cacheNote(0, 300, providerOf("https://api.openai.com/v1"))
        assertTrue(note, note.contains("未达"))
        assertTrue(note, note.contains("1024"))
        assertTrue(note, note.contains("不会命中"))
    }

    @Test
    fun `够长但没命中要说清是前缀变了`() {
        val note = cacheNote(0, 3000, providerOf("https://api.openai.com/v1"))
        assertTrue(note, note.contains("前缀变了") || note.contains("过期"))
    }

    @Test
    fun `自定义端点不冒充别家门槛`() {
        val note = cacheNote(0, 300, providerOf("https://my-gateway.internal/v1"))
        assertEquals("本次没命中缓存", note)
    }
}
