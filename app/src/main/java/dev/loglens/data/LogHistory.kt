package dev.loglens.data

import java.io.File
import java.io.RandomAccessFile

/**
 * 从磁盘日志里回读「某时刻之前、某进程的最近若干行」。
 *
 * 为什么需要：内存环形缓冲只有几千行，崩溃前因（那几条 W/I 级的前兆）很容易被挤出去。
 * 但落盘是逐行无差别写的（熄屏 / 后台也照落），所以磁盘才是唯一能兜底的地方。
 *
 * 边界要诚实：磁盘本身也是滚动删除的（默认 3 份 × 32MB），日志量特别大时
 * 磁盘同样只覆盖最近一段时间。所以这里返回的是「能追到的最早时刻」，
 * 追不到就是空，绝不用别的东西凑数。
 */
object LogHistory {

    data class Tail(
        /** 正序（旧→新）的前因行 */
        val lines: List<LogEntry>,
        /** 实际扫了几个分片，0 表示没找到文件 */
        val files: Int,
        /** 磁盘里能追到的最早一行时间；空表示没读到任何匹配 */
        val earliest: String = "",
        /**
         * 因为「界面噪声」被跳过多少行。
         *
         * evt/input_focus 这类事件跟崩溃毫无关系，但它的频率高得离谱：
         * 真机上一组 FGS 崩溃的 15 行「前因」全是 focus=true/false 的来回切换，
         * 真正的 startForegroundService 那条前兆一条都没进来。
         * 调用方需要知道「不是没有前因，是被过滤掉了一批噪声」。
         */
        val skippedNoise: Int = 0
    )

    /**
     * 落盘格式（见 `FileLogWriter.enqueue`）：
     * `2026-12-30 13:11:02.345  17141  17152  E AndroidRuntime: FATAL EXCEPTION: main`
     * 续行是四个空格加正文，没有时间/pid。
     */
    private val LINE = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}|\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+(\S)\s+([^:]+):[ ]?(.*)$"""
    )

    /**
     * 统一成带年份的 23 字符时间戳，再参与字符串比较。
     *
     * 这条兼容分支是必须的：liblog 直读路径过去用 `MM-dd` 落盘（`EpochClock` 把年份丢了），
     * 而正则原来只认 `yyyy-MM-dd`——那些行一条都匹配不上，崩溃前因的磁盘兜底等于一直是空的。
     * 磁盘上的旧分片还是无年份格式，不补年份的话 `time >= beforeTime` 的字符串比较也会错位。
     */
    private fun normalizeTime(raw: String): String {
        // 一律过 parseTime 再格式化，不要用「长度 > 18 就直接原样返回」：
        // 无毫秒的 `2026-12-30 15:10:33` 正好 19 字符，会被当成已规范化而跳过，
        // 于是它和 `...33.345` 做字符串比较时「秒内所有行都 ≥ 它」被当更新的一行丢掉。
        val ms = CrashEpisodes.parseTime(raw)
        if (ms <= 0) return raw
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(ms))
    }

    /**
     * @param beforeTime 只要比这个时刻更早的行（崩溃头那一行本身已经在片段里了）
     * @param pid        只取同一个进程；<=0 时不做进程过滤
     * @param limit      最多取几行
     * @param maxBytes   每个分片最多读尾部这么多字节，避免把 32MB 整份读进内存
     */
    fun before(
        dir: File,
        beforeTime: String,
        pid: Int,
        limit: Int = 15,
        maxBytes: Long = 1_500_000L
    ): Tail {
        if (beforeTime.isBlank() || limit <= 0) return Tail(emptyList(), 0)
        // 比较基准也要规范化成本地磁盘行的写法（yyyy-MM-dd HH:mm:ss.SSS）。
        // 崩溃头的时间来自 logcat 行，常常不带年份也不带毫秒（`12-30 15:10:33`），
        // 拿它直接和 23 字符的磁盘时间做字符串比较时，"2026-…" 比 "12-…" 更大，
        // 于是「更早的行」判定成假、一行都取不回来 —— 磁盘前因一直是空的就是这个原因。
        val before = normalizeTime(beforeTime)

        val files = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
        }.getOrDefault(emptyList())
        if (files.isEmpty()) return Tail(emptyList(), 0)

        val out = ArrayList<LogEntry>()   // 倒序收集，最后统一去重排序
        var skippedNoise = 0
        var earliest = ""
        var scanned = 0
        // 去重键：分片之间会重叠（滚动删除前最后写的那批行会同时出现在新旧两份里），
        // 同一个 pid 也可能在一次轮转里被写两遍。不去重就会把前因重复讲两遍，
        // 而且「新分片尾 → 旧分片头」的拼接顺序会让时间戳回跳（先 23.966 再 25.974 的反例）。
        // 所以这里不做「凑够 limit 就停」的早期退出，而是多留余量后统一排序截断。
        val seen = HashSet<String>()
        val want = (limit * 4).coerceAtLeast(limit + 8)

        for (f in files) {
            scanned++
            // 从尾往头扫：越靠后越新，凑够就能停，不必读更旧的分片
            val rows = readTail(f, maxBytes) ?: continue
            // 续行先攒着，遇到它上面那条头行时一起并进去（倒序扫，所以是「上面」）
            val pendingCont = ArrayList<String>()
            for (i in rows.indices.reversed()) {
                val raw = rows[i]
                if (raw.isBlank()) continue
                if (raw.startsWith("    ")) {
                    pendingCont.add(raw.trim())
                    continue
                }
                val m = LINE.find(raw) ?: continue
                val time = normalizeTime(m.groupValues[1])
                val msg = m.groupValues[6]
                val cont = if (pendingCont.isEmpty()) {
                    ""
                } else {
                    pendingCont.asReversed().joinToString("\n")
                }
                pendingCont.clear()

                if (time >= before) continue              // 只要比崩溃头更早的
                val p = m.groupValues[2].toIntOrNull() ?: continue
                if (pid > 0 && p != pid) continue

                val tid = m.groupValues[3].toIntOrNull() ?: 0
                val levelChar = m.groupValues[4].first()
                val tag = m.groupValues[5].trim()
                val full = if (cont.isEmpty()) msg else "$msg\n$cont"
                // 同一份内容可能被两个分片各写一次，键要包含正文才能把真正的重复行合并掉
                if (!seen.add("$time|$p|$tid|$levelChar|$tag|$full")) continue
                // 界面噪声不当前因：input_focus 每切一次前后台就是一对 focus=true/false，
                // 一次崩溃前 12 秒里能有几十条，把 15 行额度吃干净。
                // 真机现场：FGS 崩溃的前因全是 evt/input_focus，崩溃堆栈自己写的
                // 「Last startServiceCommon() call ... was made here」却一条都没进前因。
                if (isUiNoise(tag)) {
                    skippedNoise++
                    continue
                }
                if (earliest.isEmpty() || time < earliest) earliest = time

                out.add(
                    LogEntry(
                        id = -1L,                          // 磁盘行不在内存列表里，没有可回跳的 id
                        time = time,
                        pid = p,
                        tid = tid,
                        level = LogLevel.fromChar(levelChar),
                        tag = tag,
                        message = full
                    )
                )
                if (out.size >= want) break
            }
            if (out.size >= want) break
        }

        // 正序只在最后做一次：跨分片收集时原始顺序天然不单调，早排会被后来的更早行打乱
        out.sortBy { it.time }
        if (out.size > limit) {
            val cut = out.subList(out.size - limit, out.size)
            return Tail(ArrayList(cut), scanned, earliest, skippedNoise)
        }
        return Tail(out, scanned, earliest, skippedNoise)
    }

    /**
     * 界面噪声判定：这些 evt/ 事件频率极高，且与「崩溃前发生了什么」无关。
     *
     * 只按 tag 判，不碰正文——正文里出现 "focus" 的 W/E 行仍然是有效前因。
     * 判断的是 events 缓冲里那些纯 UI 状态同步事件：
     * input_focus（每次切前后台一对）、sysui_multi_action（下拉通知栏/亮屏都刷）、
     * notification_*（通知更新）、am_cpu（周期采样）、sf_*（合成器帧统计）。
     * am_proc_* / am_crash / am_anr / am_kill / wm_* 不在此列。
     */
    private fun isUiNoise(tag: String): Boolean {
        if (!tag.startsWith("evt/")) return false
        val t = tag.removePrefix("evt/")
        return t.startsWith("input_focus") || t.startsWith("sysui_") ||
            t.startsWith("notification_") || t.startsWith("am_cpu") ||
            t.startsWith("sf_") || t.startsWith("wm_on_") || t.startsWith("screen_") ||
            t.startsWith("power_screen")
    }

    /** 读文件尾部最多 [maxBytes] 字节，按行切开。从中间切进去的第一行是残行，丢掉。 */
    private fun readTail(f: File, maxBytes: Long): List<String>? = runCatching {
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            if (len <= 0L) return@use null
            val start = (len - maxBytes).coerceAtLeast(0L)
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            var s = String(buf, Charsets.UTF_8)
            if (start > 0L) s = s.substringAfter('\n', "")
            s.split('\n')
        }
    }.getOrNull()
}
