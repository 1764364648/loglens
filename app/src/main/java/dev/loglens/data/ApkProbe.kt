package dev.loglens.data

import android.content.Context
import dev.loglens.shizuku.ShellRunner
import java.io.File
import java.util.zip.ZipFile

/**
 * 对「别人的 App」做崩溃可读化：不要用户导入任何东西，直接从对方装在手机上的 APK 里读。
 *
 * 步骤：
 * 1. `pm path <包名>` 拿到 base.apk 路径（走 root / 自授权 / Shizuku 的 shell）；
 * 2. 复制到本应用外部目录（`/sdcard/Android/data/...`，shell 有写权限），解析完立刻删，不长期占空间；
 * 3. 打开 zip，逐个读 `classes*.dex`，用 [DexProbe] 把崩溃帧对应的方法体读出来。
 *
 * 拿不到 APK（没有 shell 通道、包被卸载、split 结构特殊）时返回空，界面据此不显示这一块。
 */
object ApkProbe {

    private const val TIMEOUT = 60_000L

    /** 堆栈里的一帧：`at t4.y1.f(SourceFile:58)` */
    data class Frame(val clazz: String, val method: String, val file: String)

    /** 一段帧的解读结果 */
    data class Reading(val frame: Frame, val insight: DexProbe.Insight?)

    private val STACK_FRAME = Regex("at\\s+([\\w$]+(?:\\.[\\w$]+)+)\\.([\\w$<>]+)\\(([^)]*)\\)")

    fun framesOf(trace: String): List<Frame> = STACK_FRAME.findAll(trace)
        .map { Frame(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
        .distinctBy { it.clazz to it.method }
        .toList()

    /**
     * 解析一段崩溃文本里能读到的帧。
     * 返回空列表表示「这条路走不通」（没通道/没 APK/不是 dex），调用方不该报错。
     */
    fun read(ctx: Context, packageName: String?, trace: String): List<Reading> {
        if (packageName.isNullOrBlank() || trace.isBlank()) return emptyList()
        val frames = framesOf(trace).take(10)
        if (frames.isEmpty()) return emptyList()

        val apk = ensureApk(ctx, packageName) ?: return emptyList()
        return try {
            val pending = frames.associateBy { "L" + it.clazz.replace('.', '/') + ";" }.toMutableMap()
            val done = HashMap<String, DexProbe.Insight>()

            ZipFile(apk).use { zip ->
                val dexEntries = zip.entries().toList()
                    .filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                    .sortedBy { it.name.length }        // classes.dex 先看，通常就命中
                for (entry in dexEntries) {
                    if (pending.isEmpty()) break
                    // 单个 dex 读进内存：几十 MB 的包也只有一个 dex 在内存里
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    val it = pending.entries.iterator()
                    while (it.hasNext()) {
                        val (desc, frame) = it.next()
                        // 逐帧尝试，命中就记下：同一个 dex 只读一次，不为了不同帧重复解压
                        DexProbe.findInDex(bytes, desc, frame.method)?.let { found -> done[desc] = found }
                        it.remove()
                    }
                }
            }
            frames.map { f ->
                Reading(f, done["L" + f.clazz.replace('.', '/') + ";"])
            }.filter { it.insight != null }
        } catch (t: Throwable) {
            emptyList()
        } finally {
            runCatching { apk.delete() }
        }
    }

    /**
     * 把目标包的 base.apk 弄到本应用外部目录里。
     * 用外部目录而不是 `filesDir`：shell 身份没有写应用私有目录的权限。
     */
    private fun ensureApk(ctx: Context, pkg: String): File? = runCatching {
        val pm = ShellRunner.exec("pm path $pkg", 10_000L)
        val apkPath = pm.stdout.lineSequence()
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")?.trim()
            ?: return@runCatching null
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "apkprobe").apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }   // 只留当前这一份
        val dest = File(dir, "base.apk")
        val cp = ShellRunner.exec("cp \"$apkPath\" \"${dest.absolutePath}\"", TIMEOUT)
        if (cp.code != 0 || !dest.exists() || dest.length() < 4096) {
            runCatching { dest.delete() }
            return@runCatching null
        }
        dest
    }.getOrNull()
}
