package dev.loglens.logcat

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `-B` 拆帧的吞吐底价。
 *
 * 文本模式实测 51.9 万行/秒（同数据 1650ms），其中大头是把一行重新切开做
 * 位置扫描 + 时区格式化。二进制这条把「切」的活交给 logcat，我们只按帧头切片，
 * 底价应该显著低于文本模式——否则这条路不值得维护。
 */
class ThroughputBinaryFramesTest {

    /** 在同一段字节上反复读的流，免去造 30 万份副本 */
    private class RepeatStream(private val data: ByteArray, private var times: Int, private val chunk: Int) :
        InputStream() {
        private var pos = 0
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) == 1) b[0].toInt() and 0xFF else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (times <= 0) return -1
            if (pos >= data.size) {
                pos = 0
                times--
                if (times <= 0) return -1
            }
            val n = minOf(len, chunk, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }
    }

    private fun frame(pid: Int, tid: Int, tag: String, msg: String): ByteArray {
        val tagBytes = tag.toByteArray(Charsets.UTF_8)
        val msgBytes = msg.toByteArray(Charsets.UTF_8)
        val body = ByteArray(1 + tagBytes.size + 1 + msgBytes.size)
        body[0] = 4
        System.arraycopy(tagBytes, 0, body, 1, tagBytes.size)
        body[1 + tagBytes.size] = 0
        System.arraycopy(msgBytes, 0, body, 2 + tagBytes.size, msgBytes.size)
        val buf = ByteBuffer.allocate(20 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(body.size.toShort())
        buf.putShort(0)
        buf.putInt(pid)
        buf.putInt(tid)
        buf.putInt(1_800_000_000.toInt())
        buf.putInt(123_000_000)
        buf.put(body)
        return buf.array()
    }

    @Test
    fun `拆帧吞吐`() {
        // 一秒 100 万条的极端场景：造 1 万帧后重复 100 次
        val one = frame(3929, 5512, "HwInputMethodManagerSe", "Process Permission error! uid:10102")
        val block = ByteArray(one.size * 10_000)
        for (i in 0 until 10_000) System.arraycopy(one, 0, block, i * one.size, one.size)

        var count = 0L
        var sink = 0
        val started = System.nanoTime()
        val ok = LogcatBinaryFrames.decode(RepeatStream(block, 100, 8192)) { _, _, _, _, tag, _ ->
            count++
            sink += tag.length
        }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        val perSec = count * 1000 / maxOf(tookMs, 1)
        println("BINARY_FRAMES 帧数=$count 耗时=${tookMs}ms ≈${perSec}帧/秒 sink=$sink")

        assertTrue(ok)
        assertTrue("应解出 100 万帧，实际 $count", count == 1_000_000L)
        assertTrue("二进制拆帧应远快于文本模式（51.9 万行/秒），实际 $perSec", perSec > 1_000_000)
    }
}
