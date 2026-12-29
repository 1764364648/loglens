package dev.loglens.logcat

import dev.loglens.data.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手写快速解析的分支覆盖。
 *
 * 这条路径替代了原来那句 7 组捕获的大正则，格式判定全靠位置扫描，所以每条边界都得钉住：
 * 少认一种格式，用户日志就会整段变成「续行」，表现是「日志突然没了」。
 */
class ParserFastPathTest {

    private var id = 0L
    private fun parse(line: String) = LogcatParser.parse(line) { id++ }

    @Test
    fun `标准 threadtime 行`() {
        val e = parse("12-29 19:40:01.123  1234  5678 I ActivityManager: Start proc 4321:com.example/u0a123")!!
        assertEquals(LogLevel.INFO, e.level)
        assertEquals(1234, e.pid)
        assertEquals(5678, e.tid)
        assertEquals("ActivityManager", e.tag)
        assertEquals("Start proc 4321:com.example/u0a123", e.message)
        assertTrue(e.time.endsWith(" 19:40:01.123"))
    }

    @Test
    fun `-v year 带年份的行`() {
        val e = parse("2026-12-29 19:40:01.123  1234  5678 W VipSchedProxy: Vip failed")!!
        assertEquals(LogLevel.WARN, e.level)
        assertEquals("VipSchedProxy", e.tag)
        assertTrue(e.time.startsWith("2026-12-29"))
    }

    @Test
    fun `message 里带冒号不影响 tag 切分`() {
        val e = parse("12-29 19:40:01.123  3929  5512 E AppOps: attributionTag: com.dada.mobile.android: u0a12")!!
        assertEquals("AppOps", e.tag)
        assertEquals("attributionTag: com.dada.mobile.android: u0a12", e.message)
    }

    @Test
    fun `空 message 也要出条目`() {
        val e = parse("12-29 19:40:01.123  1  2 D Tag:")!!
        assertEquals("Tag", e.tag)
        assertEquals("", e.message)
    }

    @Test
    fun `单数字 pid tid`() {
        val e = parse("12-29 19:40:01.123  1  2 V A: x")!!
        assertEquals(1, e.pid)
        assertEquals(2, e.tid)
        assertEquals("A", e.tag)
    }

    @Test
    fun `brief 行仍走正则兜底`() {
        val e = parse("12-29 19:40:01.123 I/am_proc_start( 1234): [0,4321,12,com.example]")!!
        assertEquals("am_proc_start", e.tag)
        assertEquals(1234, e.pid)
        assertEquals(0, e.tid)
        assertTrue(e.message.startsWith("[0,4321,12,com.example]"))
    }

    @Test
    fun `堆栈续行返回 null`() {
        assertNull(parse("    at com.example.MainActivity.onCreate(MainActivity.kt:42)"))
    }

    @Test
    fun `时间戳格式不对时退化成 raw 行`() {
        // 秒后面的分隔符不是点：不算标准行，但也不能整行丢掉，落回 raw（原行为）
        val e = parse("12-29 19:40:01,123  1234  5678 I Tag: msg")!!
        assertTrue(e.isRaw)
        assertEquals(LogLevel.RAW, e.level)
    }

    @Test
    fun `崩溃头仍然判定为崩溃`() {
        val e = parse("12-29 19:40:01.127  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main")!!
        assertTrue(e.isCrash)
        assertEquals("AndroidRuntime", e.tag)
    }

    @Test
    fun `tag 相同的行共用同一个字符串实例`() {
        val a = parse("12-29 19:40:01.123  1  2 I OkHttp: a")!!
        val b = parse("12-29 19:40:01.124  3  4 W OkHttp: b")!!
        assertTrue("tag 应被池化复用", a.tag === b.tag)
    }
}
