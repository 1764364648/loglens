package dev.loglens.logcat

import java.nio.ByteBuffer

/**
 * liblog 直读通道。
 *
 * 走的是 logd 的二进制读接口（`android_logger_list_read`），拿到的是已经结构化的
 * log_msg：pid / tid / 时间戳 / 优先级 / tag / 正文都在里面，不用再像读 logcat 那样
 * 逐行做文本格式化再解析回来。
 *
 * 这条路只有「本进程自己有有效 READ_LOGS 权限位」时才成立（也就是自授权通道）。
 * root / Shizuku 通道下本进程没有权限，直读必然失败，仍走 su / Shizuku 拉起 logcat。
 *
 * 符号是否齐全在 [probe] 里探测；探测失败或读取中途报错，由上层回退到 logcat 子进程，
 * 不会影响功能可用性。
 */
object LiblogReader {

    private var loadState = 0 // 0 未试, 1 可加载, -1 不可加载
    private var probeState = 0 // 0 未试, 1 符号齐全, -1 缺符号

    private fun loadOk(): Boolean {
        if (loadState != 0) return loadState > 0
        loadState = try {
            System.loadLibrary("loglensreader")
            1
        } catch (t: Throwable) {
            -1
        }
        return loadState > 0
    }

    /** 库能加载 + liblog 导出了 reader 符号，才算这条通道可用 */
    fun probe(): Boolean {
        if (probeState != 0) return probeState > 0
        probeState = try {
            if (loadOk() && nativeProbe() == 1) 1 else -1
        } catch (t: Throwable) {
            -1
        }
        return probeState > 0
    }

    private external fun nativeProbe(): Int
    private external fun nativeOpen(mask: Int, tail: Int): Long
    private external fun nativeReadBatch(handle: Long, out: ByteBuffer, capacity: Int, maxEntries: Int): Int
    private external fun nativeClose(handle: Long)
    private external fun nativeHdrHist(): String

    /** 帧头长度直方图（诊断用）：不同 ROM 的尾部字段不同，uid 偏移跟着 hdr 变 */
    fun hdrHist(): String = try {
        if (probe()) nativeHdrHist() else "-"
    } catch (t: Throwable) {
        "-"
    }

    /** buffers 位掩码：bit0 main、bit3 system、bit4 crash（和 LOG_ID_* 对齐） */
    fun open(mask: Int, tail: Int = 0): Long = try {
        if (!probe()) 0L else nativeOpen(mask, tail)
    } catch (t: Throwable) {
        0L
    }

    fun close(handle: Long) {
        if (handle == 0L) return
        try {
            nativeClose(handle)
        } catch (t: Throwable) {
            // 关不掉就算了，进程退出时也会回收
        }
    }

    /**
     * 读一批。返回写入 [out] 的字节数；0 表示这轮暂时没有新日志；负数表示失败。
     */
    fun readBatch(handle: Long, out: ByteBuffer, maxEntries: Int = 512): Int = try {
        nativeReadBatch(handle, out, out.capacity(), maxEntries)
    } catch (t: Throwable) {
        -1
    }

    private var scratch = ByteArray(0)

    /**
     * 解码一批。格式与 native 侧写入严格对应：
     * 1.6.100 起中间多了 i32 uid（logged uid，v1 帧为 -1）：
     * u8 prio | i32 pid | i32 tid | u32 sec | u32 nsec | i32 uid | u16 tagLen | tag | u16 msgLen | msg
     *
     * 复用一块 scratch 字节数组给 tag / msg 用，避免每行再分两次小数组。
     */
    fun decode(
        buf: ByteBuffer,
        byteCount: Int,
        sink: (prio: Int, pid: Int, tid: Int, nanos: Long, tag: String, msg: String, uid: Int) -> Unit
    ) {
        if (buf.order() != java.nio.ByteOrder.LITTLE_ENDIAN) buf.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i + 25 <= byteCount) {
            val prio = buf.get(i).toInt() and 0xFF
            i += 1
            val pid = buf.getInt(i); i += 4
            val tid = buf.getInt(i); i += 4
            val sec = buf.getInt(i).toLong() and 0xFFFFFFFFL; i += 4
            val nsec = buf.getInt(i).toLong() and 0xFFFFFFFFL; i += 4
            val uid = buf.getInt(i); i += 4
            val tagLen = buf.getShort(i).toInt() and 0xFFFF; i += 2
            if (i + tagLen + 2 > byteCount) return
            val tag = if (tagLen == 0) "" else {
                ensureScratch(tagLen)
                buf.position(i)
                buf.get(scratch, 0, tagLen)
                String(scratch, 0, tagLen, Charsets.UTF_8)
            }
            i += tagLen
            val msgLen = buf.getShort(i).toInt() and 0xFFFF; i += 2
            if (i + msgLen > byteCount) return
            val msg = if (msgLen == 0) "" else {
                ensureScratch(msgLen)
                buf.position(i)
                buf.get(scratch, 0, msgLen)
                String(scratch, 0, msgLen, Charsets.UTF_8)
            }
            i += msgLen
            sink(prio, pid, tid, sec * 1_000_000_000L + nsec, tag, msg, uid)
        }
    }

    private fun ensureScratch(size: Int) {
        if (scratch.size < size) scratch = ByteArray(size)
    }
}

/**
 * 把 logd 给的「秒 + 纳秒」换成界面用的 `MM-dd HH:mm:ss.SSS`。
 *
 * 不用 SimpleDateFormat / Date：百万行那点格式化会变成一条明显的热点；这里就是
 * 一次时区偏移查询（缓存 5 分钟）+ 纯整数民历换算，不分配中间对象。
 */
object EpochClock {

    private var cachedOffsetSec = 0
    private var cachedAtMs = 0L
    private var lastNanos = -1L
    private var lastText = ""

    private var cachedZoneId = ""

    private fun offsetSecAt(nanos: Long): Int {
        val ms = nanos / 1_000_000L
        val zone = java.util.TimeZone.getDefault()
        val now = System.currentTimeMillis()
        // 时区 ID 也纳入缓存键：用户改了时区（或 DST 切换）要立刻跟上，不能等 5 分钟
        if (cachedAtMs != 0L && zone.id == cachedZoneId && now - cachedAtMs < 300_000L) {
            return cachedOffsetSec
        }
        cachedZoneId = zone.id
        cachedOffsetSec = zone.getOffset(ms) / 1000
        cachedAtMs = now
        return cachedOffsetSec
    }

    fun format(nanos: Long): String {
        if (nanos == lastNanos) return lastText
        val secTotal = nanos / 1_000_000_000L + offsetSecAt(nanos)
        val millis = ((nanos / 1_000_000L) % 1000L).toInt()
        val days = Math.floorDiv(secTotal, 86400L)
        var rem = Math.floorMod(secTotal, 86400L).toInt()
        val hour = rem / 3600
        rem -= hour * 3600
        val minute = rem / 60
        val second = rem - minute * 60

        // civil_from_days（Howard Hinnant）：把「天数」换成年月日，全是整数运算
        val z = days + 719468L
        val era = Math.floorDiv(z, 146097L)
        val doe = z - era * 146097L
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
        // Hinnant 的年份：yoe 是 400 年周期内的年偏移，加回 era 才是完整年份；
        // 3 月之前属于上一个日历年。原版写法是 `y += (m <= 2)`，用的是**换算后**的月份 m（1..12）；
        // 这里手边只有 mp（0..11：3~12 月是 0..9，1~2 月是 10~11），判据必须换成 mp >= 10。
        // 曾经写成 `mp <= 2`：1、2 月少算一年，3、4、5 月多算一年——12 月测不出来，跨年立刻错。
        val y = yoe + era * 400
        val year = (if (mp >= 10) y + 1 else y).toInt()

        val sb = StringBuilder(23)
        sb.append(year).append('-')
        if (month < 10) sb.append('0')
        sb.append(month).append('-')
        if (day < 10) sb.append('0')
        sb.append(day).append(' ')
        if (hour < 10) sb.append('0')
        sb.append(hour).append(':')
        if (minute < 10) sb.append('0')
        sb.append(minute).append(':')
        if (second < 10) sb.append('0')
        sb.append(second).append('.')
        if (millis < 100) sb.append('0')
        if (millis < 10) sb.append('0')
        sb.append(millis)

        lastNanos = nanos
        lastText = sb.toString()
        return lastText
    }
}
