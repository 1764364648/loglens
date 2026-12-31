package dev.loglens.ui

import dev.loglens.data.PreparedSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 结论里的引用行要能点回原日志，失败文案要能给出下一步。
 *
 * 这里的 L 号是**全局行 id**（和手机列表、get_context({id}) 同一个坐标），不是片段内第几行。
 * 曾经在片段内重新编 1..n，结果 get_crash 输出的 L4 和界面上的 L4 是两条不同的日志，
 * 「按这个编号找到那一行」这句话直接失效，模型引的证据也指不回原文。
 *
 * 依据 Seer / PAIR 那套：结论必须能顺着证据回到具体行，出错时必须说清
 * 发生了什么、下一步做什么，而不是丢一个异常名。
 */
class AiDialogRefsTest {

    private fun seg(ids: List<Long>) = PreparedSegment(
        lines = ids.map { "L$it | fake" },
        text = ids.joinToString("\n") { "L$it | fake" },
        rawChars = 4,
        redacted = false,
        ids = ids
    )

    @Test
    fun `全角括号里的L行号映射到对应id`() {
        val seg = seg(listOf(101L, 102L, 103L))
        assertEquals(listOf("L102" to 102L), parseRefs("根因在（L102）这一行", seg))
    }

    @Test
    fun `半角括号也认`() {
        val seg = seg(listOf(101L, 102L))
        assertEquals(listOf("L101" to 101L), parseRefs("see (L101)", seg))
    }

    @Test
    fun `H前缀是磁盘回读的行 内存里没有位置 不给跳`() {
        val seg = seg(listOf(-1L, 101L))
        assertTrue(parseRefs("看（H1）和（L101）", seg).none { it.first == "H1" })
        assertEquals(listOf("L101" to 101L), parseRefs("看（H1）和（L101）", seg))
    }

    @Test
    fun `同一行被引多次只出一个chip`() {
        val seg = seg(listOf(101L, 102L))
        assertEquals(1, parseRefs("（L101）先说，（L101）再说", seg).size)
    }

    @Test
    fun `越界行号直接忽略 不猜`() {
        val seg = seg(listOf(101L))
        assertTrue(parseRefs("（L7）", seg).isEmpty())
        assertTrue(parseRefs("（L0）", seg).isEmpty())
    }

    @Test
    fun `id 为负的行不显示chip`() {
        val seg = seg(listOf(-1L, -1L))
        assertTrue(parseRefs("（L1）（L2）", seg).isEmpty())
    }

    @Test
    fun `失败文案各自给出下一步`() {
        assertTrue(errorHint("HTTP 429 …").contains("频率"))
        assertTrue(errorHint("HTTP 401 x").contains("Key"))
        assertTrue(errorHint("HTTP 404 x").contains("/v1"))
        assertTrue(errorHint("HTTP 503 x").contains("服务端"))
        assertTrue(errorHint("SocketTimeoutException read timed out").contains("90 秒"))
        assertTrue(errorHint("UnknownHostException x").contains("网络"))
        assertEquals("", errorHint("完全不相干的东西"))
    }
}
