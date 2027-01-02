package dev.loglens.data

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃现场快照的文件口径：命名、正文、保留份数。
 *
 * 从 CaptureSession 里抽出来是为了能测——原来的写法把「读 200 行、拼正文、裁剪旧文件」
 * 全塞在一个需要 `Context` 的私有方法里，只能靠真机崩一次才知道写出来的是不是空的。
 * 现在这层是纯 Kotlin：JVM 单测直接往临时目录写，能断言内容、顺序和留存份数。
 */
object CrashSnapshotFiles {

    /** 最多留几份，超出按最后修改时间删最旧的 */
    const val KEEP = 5

    fun stampAt(nowMs: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))

    fun fileName(stamp: String): String = "crash_$stamp.log"

    /** 只留最近 keep 份；返回被删掉的那些 */
    fun prune(dir: File, keep: Int = KEEP): List<File> {
        val old = dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(keep)
            ?: return emptyList()
        old.forEach { runCatching { it.delete() } }
        return old
    }

    fun render(stamp: String, target: String, crashLine: String, recent: List<LogEntry>): String =
        buildString {
            append("===== 崩溃现场快照 ").append(stamp).append(" =====").append('\n')
            append("目标应用：").append(target).append('\n')
            append("崩溃行：").append(crashLine).append('\n')
            append("—— 崩溃前最近 ").append(recent.size).append(" 行 ——").append('\n')
            recent.forEach { e ->
                if (e.isContinuation) {
                    append("    ").append(e.message)
                } else {
                    append(e.time).append("  ").append(e.pid).append("  ").append(e.tid)
                        .append("  ").append(e.level.letter).append(' ').append(e.tag)
                        .append(": ").append(e.message)
                }
                append('\n')
            }
        }

    /** 写一份快照，顺带裁剪旧份。返回写出的文件。 */
    fun write(dir: File, stamp: String, target: String, crashLine: String, recent: List<LogEntry>): File {
        dir.mkdirs()
        prune(dir)
        val f = File(dir, fileName(stamp))
        f.writeText(render(stamp, target, crashLine, recent))
        return f
    }
}
