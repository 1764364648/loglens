package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 追问的消息构造。
 *
 * 最容易错的不是「有没有追问」，而是追问时把整段日志又发了一遍——
 * token 翻倍，模型注意力还会被拽回日志本身而不是用户这句话。
 */
class AiAnalyzerMessagesTest {

    private val seg = PreparedSegment(
        lines = listOf("L1 | 12:00:00.100 E/AndroidRuntime(1): FATAL EXCEPTION: main"),
        text = "正文片段-PLACEHOLDER",
        rawChars = 10,
        redacted = false,
        ids = listOf(1L)
    )

    private fun built(q: String, prior: List<AiAnalyzer.Turn> = emptyList()) =
        buildMessages(seg, q, AiAnalyzer.AnalyzeEnv(), prior)

    @Test
    fun `首轮只有 system 和 user 两条`() {
        assertEquals(listOf("system", "user"), built("").map { it.role })
        assertEquals(2, built("").size)
    }

    @Test
    fun `首轮的 user 消息里带片段`() {
        assertTrue(built("")[1].content.contains("正文片段-PLACEHOLDER"))
    }

    @Test
    fun `追问把之前的问答应答接上 最后才是这次的问题`() {
        val prior = listOf(
            AiAnalyzer.Turn("assistant", "上一轮结论"),
            AiAnalyzer.Turn("user", "第一句追问"),
            AiAnalyzer.Turn("assistant", "第二轮结论")
        )
        val msgs = built("哪一行该改", prior)
        assertEquals(
            listOf("system", "user", "assistant", "user", "assistant", "user"),
            msgs.map { it.role }
        )
        assertEquals("哪一行该改", msgs.last().content)
        assertEquals("上一轮结论", msgs[2].content)
    }

    @Test
    fun `追问时片段只出现一次`() {
        val msgs = built("修复代码怎么写", listOf(AiAnalyzer.Turn("assistant", "上一轮结论")))
        assertEquals(1, msgs.count { it.content.contains("正文片段-PLACEHOLDER") })
    }

    @Test
    fun `追问轮的首条 user 不带原问题`() {
        val first = built("")[1].content
        val inFollow = built("追问", listOf(AiAnalyzer.Turn("assistant", "上一轮结论")))[1].content
        assertEquals(first, inFollow)
    }
}
