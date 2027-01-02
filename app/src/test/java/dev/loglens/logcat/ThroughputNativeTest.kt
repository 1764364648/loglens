package dev.loglens.logcat

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 直读通道的解码吞吐：这批数字决定了「绕开 logcat 子进程 + 文本格式化」到底值不值。
 *
 * 用真实形态的条目（带 tag、几十字节正文）铺满，读的是解码 + 出字符串这段；
 * LogEntry 对象构建与列表插入由引擎侧负责，不在这里算。
 */
class ThroughputNativeTest {

    private fun build(count: Int): ByteArray {
        val tags = arrayOf("ActivityManager", "OkHttp", "VipSchedProxy", "AppOps", "power", "GnssDftHandler")
        val msgs = arrayOf(
            "Start proc 4321:com.example/u0a123 for activity",
            "Vip failed to open /proc/vip/ioctl, errno=13, Permission denied",
            "notifyNcDftBundleEvent eventId ： 9",
            "attributionTag: com.dada.mobile.android: u0a12",
            "Failed to get SystemSuspend service",
            "Reading a NULL string not supported here. "
        )
        val buf = ByteBuffer.allocate(count * (25 + 24 + 72)).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val tag = tags[i % tags.size].toByteArray()
            val msg = msgs[i % msgs.size].toByteArray()
            buf.put(4)
            buf.putInt(1000 + i % 50)
            buf.putInt(1000 + i % 50)
            buf.putInt(1_800_000_000 + i / 1000)
            buf.putInt((i % 1000) * 1_000_000)
            buf.putInt(10_000 + i % 200)   // 帧头里的 logged uid
            buf.putShort(tag.size.toShort())
            buf.put(tag)
            buf.putShort(msg.size.toShort())
            buf.put(msg)
        }
        // 必须只取已写入部分：array() 会带上未用的容量，尾部空字节会被当成条目继续解
        return java.util.Arrays.copyOf(buf.array(), buf.position())
    }

    @Test
    fun `百万条直读批次解码`() {
        val count = 1_000_000
        run(build(50_000)) // 预热 JIT
        val bytes = build(count)
        val t0 = System.nanoTime()
        val seen = run(bytes)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val perSec = if (ms <= 0) Long.MAX_VALUE else seen * 1000L / ms
        println("NATIVE_DECODE 行数=$seen 耗时=${ms}ms ≈${perSec}行/秒")
        assertTrue("解出来的条数必须等于写入条数", seen == count.toLong())
        assertTrue("解码吞吐应远高于设备实际输出速率", perSec > 200_000)
    }

    private fun run(bytes: ByteArray): Long {
        val buf = ByteBuffer.wrap(bytes)
        var n = 0L
        var sum = 0
        LiblogReader.decode(buf, bytes.size) { _, _, _, nanos, tag, msg, _ ->
            sum += tag.length + msg.length + (nanos and 0xFF).toInt()
            n++
        }
        assertTrue("防止求和被优化掉", sum >= 0)
        return n
    }
}
