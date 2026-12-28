package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 片段裁剪与脱敏：这两件事直接决定「用户会不小心把什么发出去」，必须锁住。 */
class LogSegmentTest {

    private fun e(id: Long, msg: String) = LogEntry(
        id = id,
        time = "11-28 10:00:00.000",
        pid = 100,
        tid = 1,
        level = LogLevel.INFO,
        tag = "T",
        message = msg
    )

    @Test
    fun `选中行按时间正序裁成带行号的片段`() {
        val lines = (1L..5L).map { e(it, "msg $it") }
        val seg = LogSegment.build(lines, setOf(3L, 4L), context = 0, redactOn = false)
        assertEquals(2, seg.lines.size)
        assertEquals(listOf(3L, 4L), seg.ids)
        assertTrue(seg.lines[0].startsWith("L1 | "))
        assertTrue(seg.lines[1].startsWith("L2 | "))
        assertTrue(seg.text.contains("msg 3"))
        assertTrue(seg.text.contains("msg 4"))
    }

    @Test
    fun `上下文向外扩行但不越过边界`() {
        val lines = (1L..5L).map { e(it, "m$it") }
        val head = LogSegment.build(lines, setOf(1L), context = 2, redactOn = false)
        assertEquals(listOf(1L, 2L, 3L), head.ids)

        val tail = LogSegment.build(lines, setOf(5L), context = 2, redactOn = false)
        assertEquals(listOf(3L, 4L, 5L), tail.ids)
    }

    @Test
    fun `空选择或空日志返回空片段`() {
        val lines = listOf(e(1, "a"))
        assertTrue(LogSegment.build(lines, emptySet(), 0).text.isEmpty())
        assertTrue(LogSegment.build(emptyList(), setOf(1L), 0).text.isEmpty())
    }

    @Test
    fun `脱敏打掉 key 邮箱 手机号 长串`() {
        val s = LogSegment.redact(
            "api_key=sk-abcdefgh12345678 user a@b.com phone 13812345678 id abcdef0123456789ab"
        )
        assertFalse(s.contains("sk-abcdefgh12345678"))
        assertFalse(s.contains("a@b.com"))
        assertFalse(s.contains("13812345678"))
        assertFalse(s.contains("abcdef0123456789ab"))
        assertTrue(s.contains("<已脱敏>"))
        assertTrue(s.contains("<邮箱>"))
        assertTrue(s.contains("<手机号>"))
    }

    @Test
    fun `脱敏不碰普通日志行`() {
        val s = "D/OkHttp( 1234): GET https://api.example.com/v1/items 200 in 45ms"
        assertEquals(s, LogSegment.redact(s))
    }

    @Test
    fun `关闭脱敏时原文原样进片段`() {
        val seg = LogSegment.build(
            listOf(e(1, "token=abcd1234efgh5678")), setOf(1L), 0, redactOn = false
        )
        assertTrue(seg.text.contains("abcd1234efgh5678"))
        assertFalse(seg.text.contains("<已脱敏>"))
    }
}
