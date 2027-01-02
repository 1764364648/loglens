package dev.loglens.logcat

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * native 批量编码的解码与时间戳格式化。
 *
 * 这两段是「直读」通道里最容易出错的地方：字节序错一个字，整批日志会变成乱码或串位；
 * 时间换算错一天，界面上所有时间会整体偏移。所以都按帧格式逐字节钉住。
 */
class NativeBatchDecodeTest {

    private fun tlv(
        prio: Int,
        pid: Int,
        tid: Int,
        sec: Long,
        nsec: Long,
        tag: String,
        msg: String,
        uid: Int = -1
    ): ByteArray {
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        val msgBytes = msg.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(25 + tagBytes.size + msgBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(prio.toByte())
        buf.putInt(pid)
        buf.putInt(tid)
        buf.putInt(sec.toInt())
        buf.putInt(nsec.toInt())
        // 1.6.11x 起帧头多了 logged uid（liblog 直读才有，子进程通道是 -1）：
        // 少了这 4 个字节，短读会让 tagLen 落到 msg 区，整批解不出来
        buf.putInt(uid)
        buf.putShort(tagBytes.size.toShort())
        buf.put(tagBytes)
        buf.putShort(msgBytes.size.toShort())
        buf.put(msgBytes)
        return buf.array()
    }

    @Test
    fun `单条解码字段全部对得上`() {
        val bytes = tlv(4, 1234, 5678, 1_800_000_000L, 123_000_000L, "ActivityManager", "Start proc 4321")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN) // 故意给大端，decode 必须自己纠正

        var seen = 0
        LiblogReader.decode(buf, bytes.size) { prio, pid, tid, nanos, tag, msg, gotUid ->
            assertEquals(-1, gotUid)
            seen++
            assertEquals(4, prio)
            assertEquals(1234, pid)
            assertEquals(5678, tid)
            assertEquals(1_800_000_000_123_000_000L, nanos)
            assertEquals("ActivityManager", tag)
            assertEquals("Start proc 4321", msg)
        }
        assertEquals(1, seen)
    }

    @Test
    fun `多条连续解码不串位`() {
        val a = tlv(5, 10, 11, 1_800_000_001L, 0L, "OkHttp", "a")
        val b = tlv(6, 20, 21, 1_800_000_002L, 5L, "VipSchedProxy", "Vip failed: errno=13")
        val bytes = a + b
        val buf = ByteBuffer.wrap(bytes)

        val got = mutableListOf<String>()
        LiblogReader.decode(buf, bytes.size) { _, pid, _, _, tag, msg, _ -> got += "$pid|$tag|$msg" }
        assertEquals(listOf("10|OkHttp|a", "20|VipSchedProxy|Vip failed: errno=13"), got)
    }

    @Test
    fun `空 tag 与空正文也能解`() {
        val bytes = tlv(3, 1, 2, 1_800_000_003L, 0L, "", "")
        val buf = ByteBuffer.wrap(bytes)
        var ok = false
        LiblogReader.decode(buf, bytes.size) { _, pid, _, _, tag, msg, _ ->
            ok = true
            assertEquals(1, pid)
            assertEquals("", tag)
            assertEquals("", msg)
        }
        assertEquals(true, ok)
    }

    @Test
    fun `半条数据不会被当成完整条目`() {
        val full = tlv(4, 1, 2, 1_800_000_004L, 0L, "Tag", "hello")
        val buf = ByteBuffer.wrap(full)
        var seen = 0
        // 少给 3 字节：正文读不全，这一条必须整体丢弃，不能吐出半截字符串
        LiblogReader.decode(buf, full.size - 3) { _, _, _, _, _, _, _ -> seen++ }
        assertEquals(0, seen)
    }

    @Test
    fun `时间格式化与系统时区一致`() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val millis = 1_800_000_000_123L // 2027-01-15 20:00:00.123 +08:00
            val expect = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
                .format(Date(millis))
            val got = EpochClock.format(millis * 1_000_000L)
            assertEquals(expect, got)
        } finally {
            TimeZone.setDefault(old)
        }
    }

    @Test
    fun `跨日与跨年边界`() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
            // 2027-01-01 00:00:00.000 +08:00 与 2026-12-31 23:59:59.999 +08:00
            for (ms in listOf(1_798_732_800_000L, 1_798_732_799_999L)) {
                assertEquals(fmt.format(Date(ms)), EpochClock.format(ms * 1_000_000L))
            }
        } finally {
            TimeZone.setDefault(old)
        }
    }
}
