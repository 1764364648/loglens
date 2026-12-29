package dev.loglens.logcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `logcat -B` 二进制流的拆帧。
 *
 * 这条通道给 root / Shizuku 用：logcat 以那两个身份跑，吐原始 logger_entry，
 * 我们只解析、不格式化。拆帧错一个字节，整条流就会错位，所以帧结构逐字节钉住。
 */
class LogcatBinaryFramesTest {

    private fun frame(
        hdr: Int,
        pid: Int,
        tid: Int,
        sec: Long,
        nsec: Long,
        tag: String,
        msg: String,
        prio: Int = 4
    ): ByteArray {
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        val msgBytes = msg.toByteArray(Charsets.UTF_8)
        val body = ByteArray(1 + tagBytes.size + 1 + msgBytes.size)
        body[0] = prio.toByte()
        System.arraycopy(tagBytes, 0, body, 1, tagBytes.size)
        body[1 + tagBytes.size] = 0
        System.arraycopy(msgBytes, 0, body, 2 + tagBytes.size, msgBytes.size)

        val buf = ByteBuffer.allocate(hdr + body.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(body.size.toShort())
        // hdr==0 对应老版本 log_msg 的 __pad；解析侧要把它当成 20
        buf.putShort(if (hdr == 20) 0 else hdr.toShort())
        buf.putInt(pid)
        buf.putInt(tid)
        buf.putInt(sec.toInt())
        buf.putInt(nsec.toInt())
        if (hdr >= 24) buf.putInt(0) // lid
        if (hdr >= 28) buf.putInt(0) // uid
        buf.put(body)
        return buf.array()
    }

    /** 每次只给 1 字节的流，模拟管道分片到达 */
    private class DripStream(private val data: ByteArray) : InputStream() {
        private var i = 0
        override fun read(): Int = if (i < data.size) data[i++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (i >= data.size) return -1
            b[off] = data[i++]
            return 1
        }
    }

    private fun collect(input: InputStream): Pair<List<String>, Boolean> {
        val out = mutableListOf<String>()
        val ok = LogcatBinaryFrames.decode(input) { prio, pid, tid, nanos, tag, msg ->
            out += "$prio|$pid|$tid|$nanos|$tag|$msg"
        }
        return out to ok
    }

    @Test
    fun `老格式帧（hdr 记 0）`() {
        val data = frame(20, 1234, 5678, 1_800_000_000L, 123_000_000L, "ActivityManager", "Start proc 4321")
        val (got, ok) = collect(ByteArrayInputStream(data))
        assertTrue(ok)
        assertEquals(listOf("4|1234|5678|1800000000123000000|ActivityManager|Start proc 4321"), got)
    }

    @Test
    fun `v4 帧（hdr 28）`() {
        val data = frame(28, 3929, 5512, 1_800_000_001L, 0L, "VipSchedProxy", "Vip failed: errno=13", prio = 6)
        val (got, ok) = collect(ByteArrayInputStream(data))
        assertTrue(ok)
        assertEquals(listOf("6|3929|5512|1800000001000000000|VipSchedProxy|Vip failed: errno=13"), got)
    }

    @Test
    fun `多帧连续与分片到达都正确`() {
        val a = frame(20, 1, 2, 1_800_000_002L, 0L, "A", "one")
        val b = frame(24, 3, 4, 1_800_000_003L, 5L, "B", "two")
        val c = frame(28, 5, 6, 1_800_000_004L, 0L, "C", "three")
        val joined = a + b + c

        val whole = collect(ByteArrayInputStream(joined)).first
        val drip = collect(DripStream(joined)).first
        assertEquals(3, whole.size)
        assertEquals("分片到达必须与整块到达解出同样的结果", whole, drip)
        assertTrue(whole[0].endsWith("|A|one"))
        assertTrue(whole[2].endsWith("|C|three"))
    }

    @Test
    fun `空正文与空 tag`() {
        val data = frame(20, 1, 2, 1_800_000_005L, 0L, "", "")
        val (got, ok) = collect(ByteArrayInputStream(data))
        assertTrue(ok)
        assertEquals(listOf("4|1|2|1800000005000000000||"), got)
    }

    @Test
    fun `半帧不吐半条`() {
        val data = frame(20, 1, 2, 1_800_000_006L, 0L, "Tag", "hello world")
        val (got, ok) = collect(ByteArrayInputStream(data.copyOf(data.size - 5)))
        assertTrue("截断时正常结束，不抛错", ok)
        assertEquals(0, got.size)
    }

    @Test
    fun `帧头不认识时判定该通道不可用`() {
        val junk = ByteArray(64) { 0x7F }
        val (_, ok) = collect(ByteArrayInputStream(junk))
        assertFalse("连续非法帧头必须返回 false，交给上层回退文本模式", ok)
    }

    @Test
    fun `正文里带换行也照原样交给上层`() {
        val data = frame(20, 1000, 1000, 1_800_000_007L, 0L, "AndroidRuntime", "FATAL EXCEPTION: main\n\tat a.b(C.kt:1)")
        val (got, ok) = collect(ByteArrayInputStream(data))
        assertTrue(ok)
        assertEquals(1, got.size)
        assertTrue(got[0].contains("FATAL EXCEPTION: main\n\tat a.b(C.kt:1)"))
    }
}
