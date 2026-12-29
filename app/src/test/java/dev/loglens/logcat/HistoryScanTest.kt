package dev.loglens.logcat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 历史整段落盘之后的两步：只读帧头地数条目（[LogcatBinaryFrames.scan]），
 * 以及按尾部偏移回读（[LogcatBinaryFrames.decode]）。
 *
 * 这两步决定了「百万条历史不进内存」到底成不成立：数错了总计就错，
 * 尾部偏移错了界面上就一条都不显示。
 */
class HistoryScanTest {

    private fun frame(pid: Int, sec: Long, nsec: Long, tag: String, msg: String): ByteArray {
        val body = ByteBuffer.allocate(1 + tag.length + 1 + msg.length)
        body.put(4) // INFO
        body.put(tag.toByteArray())
        body.put(0)
        body.put(msg.toByteArray())
        val b = body.array()
        val out = ByteBuffer.allocate(20 + b.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(b.size.toShort())
        out.putShort(20)
        out.putInt(pid)
        out.putInt(pid + 1)
        out.putInt(sec.toInt())
        out.putInt(nsec.toInt())
        out.put(b)
        return out.array()
    }

    private fun writeHistory(file: File, frames: List<ByteArray>) {
        file.outputStream().use { o -> frames.forEach { o.write(it) } }
    }

    @Test
    fun `scan 只数被接受的条目并给出尾部起点`() {
        val f = File.createTempFile("history", ".bin")
        try {
            val frames = ArrayList<ByteArray>()
            // 交替写：70 条别人的、30 条目标的
            for (i in 0 until 100) {
                val pid = if (i % 10 < 3) 222 else 111
                frames.add(frame(pid, 1000L + i, 0, "T$i", "m$i"))
            }
            writeHistory(f, frames)

            val scan = LogcatBinaryFrames.scan(f, 5) { it == 222 }!!
            assertEquals(30L, scan.count)
            // 目标只落在 i%10 < 3 上，所以最后一个目标是 i=92
            assertEquals((1000L + 92) * 1_000_000_000L, scan.lastNanos)
            assertTrue(scan.tailOffset > 0L)
        } finally {
            f.delete()
        }
    }

    @Test
    fun `尾部偏移回读出来的就是最后 N 条目标条目`() {
        val f = File.createTempFile("history", ".bin")
        try {
            val frames = ArrayList<ByteArray>()
            for (i in 0 until 100) {
                val pid = if (i % 10 < 3) 222 else 111
                frames.add(frame(pid, 1000L + i, 0, "T$i", "m$i"))
            }
            writeHistory(f, frames)

            val scan = LogcatBinaryFrames.scan(f, 5) { it == 222 }!!
            val pids = ArrayList<Int>()
            val msgs = ArrayList<String>()
            FileInputStream(f).use { ins ->
                ins.channel.position(scan.tailOffset)
                LogcatBinaryFrames.decode(ins) { _, pid, _, _, _, msg ->
                    pids.add(pid)
                    msgs.add(msg)
                }
            }
            // 回读范围是「最后 5 条目标条目」起点到文件末尾，中间夹着的非目标条目
            // 也会被解出来（后续由 pid 过滤挡掉），所以这里只核对目标那几条
            val kept = msgs.filterIndexed { i, _ -> pids[i] == 222 }
            assertEquals(listOf("m81", "m82", "m90", "m91", "m92"), kept)
            assertEquals("m92", kept.last())
        } finally {
            f.delete()
        }
    }

    @Test
    fun `空文件和半帧都不会抛异常`() {
        val f = File.createTempFile("history", ".bin")
        try {
            f.writeBytes(ByteArray(0))
            assertEquals(null, LogcatBinaryFrames.scan(f, 5) { true })
            // 只有 3 字节，连帧头都不完整：同样当作没内容
            f.writeBytes(byteArrayOf(1, 2, 3))
            assertEquals(null, LogcatBinaryFrames.scan(f, 5) { true })
        } finally {
            f.delete()
        }
    }
}
