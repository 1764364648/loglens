package dev.loglens.logcat

import java.io.InputStream

/**
 * `logcat -B` 的二进制条目流解析。
 *
 * 为什么要这条路：liblog 的 `android_logger_list_read` 用的是**当前进程的身份**，
 * 所以 app 进程自己直读只在本进程有 READ_LOGS 时成立；root / Shizuku 换的是
 * 它们拉起的那个子进程的身份，换不到我们身上。但 `logcat -B` 让那个子进程
 * 直接吐结构化条目（logger_entry + 正文），不再格式化成一行文本，格式化那层照样省掉。
 *
 * 帧结构（小端）：
 *   u16 len | u16 hdr_size | i32 pid | u32 tid | u32 sec | u32 nsec
 *   [v3: u32 lid] [v4: u32 uid] | 正文(len 字节)
 * 正文首字节是优先级，之后是 tag\0message（main/system/crash 等文本型缓冲）。
 * 老版本 hdr_size 记为 __pad 恒为 0，按 20 处理。
 */
object LogcatBinaryFrames {

    private const val MAX_ENTRY = 8 * 1024
    private const val CAP = 64 * 1024

    private fun u16(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    /**
     * 从流里逐帧解出条目。返回 true 表示流正常读到底，false 表示帧格式不可识别
     * （调用方据此回退到 `-v threadtime` 文本模式）。
     */
    fun decode(
        input: InputStream,
        onFrame: (prio: Int, pid: Int, tid: Int, nanos: Long, tag: String, msg: String) -> Unit
    ): Boolean {
        val buf = ByteArray(CAP)
        var pos = 0
        var fill = 0
        var badFrames = 0

        while (true) {
            // 剩余不足一帧时把尾巴搬到开头，再补读
            if (fill - pos < MAX_ENTRY) {
                if (pos > 0) {
                    System.arraycopy(buf, pos, buf, 0, fill - pos)
                    fill -= pos
                    pos = 0
                }
                // 搬完可能还是满的（剩余 >= 一帧），那就先交给下面的解析
                if (fill < CAP) {
                    val n = input.read(buf, fill, CAP - fill)
                    if (n < 0) {
                        // 正常结束；残留的不完整帧直接丢掉
                        return true
                    }
                    fill += n
                }
            }

            while (fill - pos >= 4) {
                val len = u16(buf, pos)
                var hdr = u16(buf, pos + 2)
                if (hdr == 0) hdr = 20
                if (hdr != 20 && hdr != 24 && hdr != 28) {
                    // 不是我们能认的帧头：给几次机会（可能是流里混了别的东西），
                    // 连续出现就判定这条通道不可用
                    if (++badFrames > 8) return false
                    pos++
                    continue
                }
                val need = hdr + len
                if (need <= 0 || need > MAX_ENTRY) {
                    if (++badFrames > 8) return false
                    pos++
                    continue
                }
                if (fill - pos < need) break // 半帧，等更多字节

                val pid = i32(buf, pos + 4)
                val tid = i32(buf, pos + 8)
                val sec = i32(buf, pos + 12).toLong() and 0xFFFFFFFFL
                val nsec = i32(buf, pos + 16).toLong() and 0xFFFFFFFFL
                val body = pos + hdr
                if (len < 2) {
                    pos += need
                    continue
                }
                val prio = buf[body].toInt() and 0xFF
                // tag 以 '\0' 结束，之后是正文
                var tagEnd = body + 1
                val limit = body + len
                while (tagEnd < limit && buf[tagEnd].toInt() != 0) tagEnd++
                if (tagEnd >= limit) {
                    // 没有 tag 结束符：这条不可靠，跳过
                    if (++badFrames > 8) return false
                    pos += need
                    continue
                }
                val tag = String(buf, body + 1, tagEnd - body - 1, Charsets.UTF_8)
                val msgOff = tagEnd + 1
                val msg = if (msgOff < limit) String(buf, msgOff, limit - msgOff, Charsets.UTF_8) else ""

                badFrames = 0
                onFrame(prio, pid, tid, sec * 1_000_000_000L + nsec, tag, msg)
                pos += need
            }
        }
    }
}
