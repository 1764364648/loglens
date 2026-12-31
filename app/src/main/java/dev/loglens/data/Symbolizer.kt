package dev.loglens.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/**
 * 崩溃堆栈符号化：把 release 包里看不懂的名字还原成人能读的。
 *
 * 两条独立的线：
 * 1. **R8 / ProGuard 混淆**：导入构建产物 `mapping.txt`，`at a.b.c.d(E:12)` → `at com.foo.Bar.run(Bar.kt:34)`；
 * 2. **native 阱栈**：导入未剥离的 `.so` 或 `native-debug-symbols.zip`，
 *    `#00 pc 0000000000014560  base.apk!libfoo.so` → 补上符号名。
 *
 * 两者都只在导入文件之后生效；没导入时 [symbolize] 原样返回，不影响任何现有流程。
 * 解析器写成纯函数（[RetraceMap]、[ElfSymbols]），单测直接喂文本/字节，不依赖设备。
 */
object Symbolizer {

    private const val DIR = "symbols"
    private const val MAPPING = "mapping.txt"

    /** 构建时打进 assets 的本应用 mapping：分析 LogLens 自己的崩溃时零导入 */
    private const val BUNDLED = "mapping.txt"

    @Volatile
    private var mapping: RetraceMap? = null

    @Volatile
    private var natives: Map<String, ElfSymbols> = emptyMap()

    /** 已加载文件的总字节数 + 修改时间，变了就重新解析；避免每次启动都读大文件 */
    @Volatile
    private var stamp: String = ""

    /** 内置 mapping 只解析一次；解析失败也记下来，不再重复尝试 */
    @Volatile
    private var bundledTried = false

    @Volatile
    private var bundled: RetraceMap? = null

    @Volatile
    private var globalCtx: Context? = null

    /** 由 Application 调用；没调用时 [symbolize] 就是原样返回 */
    fun init(context: Context) {
        globalCtx = context.applicationContext
    }

    /** 全局入口：数据层（如崩溃段构建）用这个，不依赖 Activity 上下文 */
    fun symbolize(text: String): String = symbolize(globalCtx, text)
    /** 用全局上下文判断「这段堆栈该不该用内置 mapping 反混淆」，见 [skipNote] */
    fun note(text: String, atMillis: Long): String? = skipNote(globalCtx, text, atMillis)
    fun symbolize(text: String, atMillis: Long): String = symbolize(globalCtx, text, atMillis)

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { if (!exists()) mkdirs() }

    fun mappingFile(ctx: Context): File = File(dir(ctx), MAPPING)

    fun nativeFiles(ctx: Context): List<File> =
        dir(ctx).listFiles()?.filter { it.name.endsWith(".so") }?.sortedBy { it.name } ?: emptyList()

    fun hasAny(ctx: Context): Boolean = mappingFile(ctx).exists() || nativeFiles(ctx).isNotEmpty()

    /** APK 里是否带了本应用自己的 mapping（构建时注入） */
    fun hasBundled(ctx: Context): Boolean = runCatching {
        ctx.assets.open(BUNDLED).close()
        true
    }.getOrDefault(false)

    /**
     * 内置 mapping：构建时打进 assets 的那一份，覆盖本应用自己的类。
     *
     * 为什么按需加载：这份表有几 MB，解析要几百毫秒——绝大多数会话根本不会崩，
     * 不该为它付启动成本。只有真的拿到一段堆栈时（崩溃段构建时）才解析，且只解析一次。
     *
     * 不能拿包名当门禁：release 包里堆栈写的全是混淆名 `a.b.c`，原文里根本没有
     * `dev.loglens` 这个字符串，按包名判断会让内置表永远打不开。
     */
    private fun bundledMapping(ctx: Context): RetraceMap? {
        bundled?.let { return it }
        if (bundledTried) return null
        synchronized(this) {
            bundled?.let { return it }
            if (bundledTried) return null
            bundledTried = true
            bundled = runCatching {
                val raw = ctx.assets.open(BUNDLED).bufferedReader().use { it.readText() }
                RetraceMap.parse(raw)
            }.getOrNull()
        }
        return bundled
    }

    /** 一段文本里有没有 JVM 堆栈帧；没有就不必惊动内置表 */
    private fun looksLikeStack(text: String): Boolean =
        text.contains("FATAL EXCEPTION") || STACKY.containsMatchIn(text)

    private val STACKY = Regex("(?m)^\\s*at [\\w$.]+\\(|(?:^|\\n)Caused by: |(?:^|\\n)Suppressed: ")

    fun status(ctx: Context): String {
        val m = when {
            mappingFile(ctx).exists() -> "已导入 mapping.txt ${size(mappingFile(ctx))}"
            hasBundled(ctx) -> "本应用已内置，不用导入"
            else -> "未导入（可选）"
        }
        val n = nativeFiles(ctx).size
        // native 一条都没有时不再挂一串「0 个」，别让它看着像个永远修不好的故障
        return if (n > 0) "$m · native 符号 $n 个" else m
    }

    private fun size(f: File): String {
        val kb = f.length() / 1024
        return if (kb > 1024) "${kb / 1024} MB" else "$kb KB"
    }

    /** 懒加载：目录里文件有变化才重新解析 */
    private fun ensure(ctx: Context) {
        val files = buildList {
            mappingFile(ctx).takeIf { it.exists() }?.let { add(it) }
            addAll(nativeFiles(ctx))
        }
        val now = files.joinToString("|") { "${it.name}:${it.length()}:${it.lastModified()}" }
        if (now == stamp) return
        synchronized(this) {
            if (now == stamp) return
            val map = mappingFile(ctx).takeIf { it.exists() }?.let { f ->
                runCatching { RetraceMap.parse(f.readText()) }.getOrNull()
            }
            val elf = LinkedHashMap<String, ElfSymbols>()
            for (f in nativeFiles(ctx)) {
                runCatching {
                    elf[f.name] = ElfSymbols.parse(f.readBytes())
                }
            }
            mapping = map
            natives = elf
            stamp = now
        }
    }

    /**
     * 把一段崩溃文本里的混淆名与 native 偏移还原。
     * 没导入任何符号文件、或解析失败时返回原文——符号化永远是增益，不能让主流程因为档案损坏而报错。
     */
    fun symbolize(ctx: Context?, text: String, atMillis: Long = 0L): String {
        if (ctx == null || text.isEmpty()) return text
        // 外部导入优先，且不受「像不像堆栈」限制（保持原有行为）
        val external = hasAny(ctx)
        // 没导入时，用构建时打进 APK 的本应用 mapping 兜底；只有真拿到一段堆栈才去解析它。
        // 但兜底必须过「同一次安装」这道门：内置 mapping 只对应**当前**这个 APK 的 R8 结果，
        // 拿它去反混淆升级前那版留下的堆栈，会把混淆名换成同名但完全不同语义的真实类，
        // 产出「McpTools.listApps → AppGraph.N」这类根本不存在的调用链——比不反混淆更坑。
        val fallback = if (external || !looksLikeStack(text)) null
        else if (!sameInstallAs(ctx, atMillis)) null else bundledMapping(ctx)
        if (!external && fallback == null) return text
        return runCatching {
            if (external) ensure(ctx)
            var out = mapping?.retrace(text) ?: fallback?.retrace(text) ?: text
            if (natives.isNotEmpty()) out = retraceNative(out, natives)
            out
        }.getOrDefault(text)
    }

    /**
     * 这段堆栈是不是「本次安装」的产物？
     *
     * 判断依据是崩溃时刻与应用最近一次安装/更新的时刻：崩溃发生在更新之前，
     * 那它就是上一版代码打出来的，内置 mapping（本次构建）与它对不上。
     * 时刻不明、或查不到安装时间时一律认为对不上——宁可不反混淆，也不给出假名字。
     */
    private fun sameInstallAs(ctx: Context, atMillis: Long): Boolean {
        if (atMillis <= 0L) return false
        val installed = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        }.getOrNull() ?: return false
        return atMillis >= installed
    }

    /**
     * 该说的话：本该反混淆却因为版本对不上而跳过了，要把原因讲出来，
     * 否则用户看到 `at a.b.c.run` 只会以为符号化坏了。
     * 返回 null 表示没什么可说的（不是本应用的堆栈 / 时间对得上 / 根本没带 mapping）。
     */
    fun skipNote(ctx: Context?, text: String, atMillis: Long): String? {
        if (ctx == null || text.isEmpty() || !looksLikeStack(text)) return null
        if (hasAny(ctx)) return null                       // 用户自己导了 mapping，责任在他
        if (!hasBundled(ctx)) return null
        if (sameInstallAs(ctx, atMillis)) return null
        val proc = Regex("Process: ([A-Za-z0-9_.]+)").find(text)?.groupValues?.get(1)
        if (proc != null && proc != ctx.packageName) {
            return "这段堆栈来自 $proc，不是本应用，内置 mapping 不适用，已按原文显示。"
        }
        val installed = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        }.getOrNull() ?: 0L
        if (atMillis <= 0L || installed <= 0L) {
            return "这段堆栈的时间不明，无法确认与内置 mapping 是否同一版本，已按原文显示。" +
                "要还原请导入该版本构建出的 mapping.txt。"
        }
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
        return "这段堆栈发生在 ${fmt.format(java.util.Date(atMillis))}，" +
            "早于本版安装时间 ${fmt.format(java.util.Date(installed))}，" +
            "内置 mapping 与它不同版本，反混淆会张冠李戴，已按原文显示。" +
            "要还原请导入那一版构建出的 mapping.txt。"
    }

    /** 导入 mapping.txt（覆盖旧的一份） */
    fun importMapping(ctx: Context, uri: Uri): Result<Unit> = runCatching {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("读不到所选文件")
        val text = bytes.toString(Charsets.UTF_8)
        require(text.contains(" -> ")) { "这不像 R8/ProGuard 的 mapping.txt" }
        mappingFile(ctx).writeBytes(bytes)
        // 解析一次做校验：纯垃圾文本直接回滚，别留下一个坏文件
        RetraceMap.parse(text)
        stamp = ""
        Unit
    }

    /** 导入 native 符号：单个 .so 或 symbols.zip（zip 里的 .so 全部展开） */
    fun importNative(ctx: Context, uri: Uri): Result<Int> = runCatching {
        val dir = dir(ctx)
        val name = uri.lastPathSegment?.substringAfterLast('/')?.lowercase() ?: ""
        var count = 0
        if (name.endsWith(".zip")) {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (!entry.name.endsWith(".so")) continue
                        val target = File(dir, entry.name.substringAfterLast('/'))
                        // 先读到临时文件再校验 ELF 头，避免留下半截文件
                        val tmp = File(dir, "${target.name}.part")
                        tmp.outputStream().use { zip.copyTo(it) }
                        if (isElf(tmp)) {
                            tmp.renameTo(target)
                            count++
                        } else {
                            tmp.delete()
                        }
                    }
                }
            } ?: error("读不到所选文件")
        } else {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("读不到所选文件")
            require(isElfBytes(bytes)) { "这不是 ELF 格式的 .so" }
            File(dir, name.ifBlank { "lib.so" }).writeBytes(bytes)
            count = 1
        }
        require(count > 0) { "没有从文件里找到 .so" }
        stamp = ""
        count
    }

    fun clear(ctx: Context) {
        dir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
        mapping = null
        natives = emptyMap()
        stamp = ""
    }

    private fun isElf(f: File): Boolean = f.length() >= 4 && runCatching {
        f.inputStream().use { s -> val b = ByteArray(4); s.read(b); isElfBytes(b) }
    }.getOrDefault(false)

    private fun isElfBytes(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() &&
            b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
}

/**
 * R8 / ProGuard mapping.txt 的解析与反查（retrace）。
 *
 * 只认三种行：
 * ```
 * com.foo.Bar -> a.b.c:                   类映射
 *     java.lang.String name -> a          字段映射
 *     12:34:void run(int):56:56 -> a      方法映射（左端原行区间，右端混淆行区间）
 *     12:34:void run(int) -> a            同一行的老格式（没有右端区间）
 *         12:12 -> 4:4                     方法内行号区间（原行 -> 混淆行）
 * ```
 * 行号是反查的关键：日志里只有混淆后的行号（`a.b.c:56`），要靠区间反推回原文件第 12 行。
 * R8 现在的输出把右端区间直接写在方法行尾（`:56:56`），老版本才用 8 空格子块。
 */
class RetraceMap private constructor(
    private val classes: Map<String, ClassInfo>
) {

    class ClassInfo(
        val original: String,
        val members: Map<String, String>,
        /** 混淆行区间 → 原行区间，反查时按偏移换算 */
        val lines: List<IntArray>,
        /** 混淆方法名 → [原起始行, 原结束行, 最小混淆行] */
        val origLines: Map<String, IntArray> = emptyMap()
    )

    companion object {
        private val CLASS_LINE = Regex("^(\\S+) -> (\\S+):\\s*$")
        private val MEMBER_LINE = Regex(
            "^ {4}(?! {4})" +
                "(?:(\\d+):(\\d+):)?" +                      // 原行区间
                "(?:[\\w$.\\[\\]<>]+ )?" +                   // 返回类型/字段类型（可省）
                "([\\w$<>\\[\\]]+)" +                        // 原方法名 / 字段名
                "(?:\\([^)]*\\))?" +                         // 参数表
                "(?::(\\d+):(\\d+))?" +                      // 混淆行区间（新格式直接写行尾）
                " -> (\\S+)\\s*$"
        )
        private val LINE_SUB = Regex("^ {8}(\\d+):(\\d+) -> (\\d+):(\\d+)\\s*$")
        private val STACK_LINE = Regex("at\\s+([\\w$]+(?:\\.[\\w$]+)+)\\.([\\w$<>]+)\\(([^)]*)\\)")
        private val CAUSE_LINE = Regex("((?:Caused by|Suppressed):\\s*)([\\w$]+(?:\\.[\\w$]+)+):")
    
        /**
         * 解析。非 mapping 文本会得到空表而不是抛错——导入入口已经校验过一次，
         * 这里容错是为了别让一份半截文件把已解析好的表清干净。
         */
        fun parse(text: String): RetraceMap {
            val out = HashMap<String, MutableClass>()
            var current: MutableClass? = null
            for (raw in text.lineSequence()) {
                val line = raw.trimEnd()
                if (line.isEmpty() || line.startsWith("#")) continue

                val cls = CLASS_LINE.find(line)
                if (cls != null) {
                    val original = cls.groupValues[1]
                    val obf = cls.groupValues[2]
                    val c = MutableClass(original)
                    out[obf] = c
                    current = c
                    continue
                }
                val c = current ?: continue

                val sub = LINE_SUB.find(line)
                if (sub != null) {
                    // 原行 oStart..oEnd ↔ 混淆行 bStart..bEnd
                    val (oStart, oEnd, bStart, bEnd) = sub.destructured
                    c.lines.add(
                        intArrayOf(
                            bStart.toInt(), bEnd.toInt(), oStart.toInt(), oEnd.toInt()
                        )
                    )
                    continue
                }
                val m = MEMBER_LINE.find(line)
                if (m != null) {
                    val origName = m.groupValues[3]
                    val obfName = m.groupValues[6]
                    if (origName != obfName) c.members[obfName] = origName
                    val oLo = m.groupValues[1].toIntOrNull()
                    val oHi = m.groupValues[2].toIntOrNull()
                    val bLo = m.groupValues[4].toIntOrNull()
                    val bHi = m.groupValues[5].toIntOrNull()
                    if (oLo != null && oHi != null) {
                        // 新格式：方法行自带「原行区间 ↔ 混淆行区间」，和 8 空格子块同构，直接当区间表用
                        if (bLo != null && bHi != null) {
                            c.lines.add(intArrayOf(bLo, bHi, oLo, oHi))
                        } else {
                            // 老格式没有右端区间：单行方法 min==max 时就靠这一条
                            c.origLines[obfName] = intArrayOf(oLo, oHi, oLo)
                        }
                    }
                    continue
                }
            }
            return RetraceMap(out.mapValues { (_, v) ->
                ClassInfo(
                    original = v.original,
                    members = v.members,
                    lines = v.lines,
                    origLines = v.origLines
                )
            })
        }
    }

    private class MutableClass(val original: String) {
        val members = HashMap<String, String>()
        val lines = ArrayList<IntArray>()

        /** 混淆方法名 → 原行号区间（成员行里带的 min:max，内联时以其子块为准） */
        val origLines = HashMap<String, IntArray>()
    }

    /** 类名还原：给定混淆类名，返回原类名与 simple name（做文件名用） */
    fun classOf(obf: String): ClassInfo? = classes[obf]

    /**
     * 把整段堆栈文本里的混淆名换回原名。
     *
     * 处理三种写法：
     * - `at a.b.c.d(SourceFile:12)` / `at a.b.c.d(Unknown Source:12)`
     * - `Caused by: a.b.c: message`
     * - `Suppressed: a.b.c: message`
     */
    fun retrace(text: String): String {
        if (classes.isEmpty()) return text
        var out = STACK_LINE.replace(text) { m ->
            val obfClass = m.groupValues[1]
            val obfMethod = m.groupValues[2]
            val fileLine = m.groupValues[3]
            val info = classes[obfClass] ?: return@replace m.value
            val original = info.original
            val method = info.members[obfMethod] ?: obfMethod
            val simple = simpleName(original)
            val obfLine = lineOf(fileLine)
            val lineNo = obfLine?.let { mapLine(info, obfMethod, it) } ?: obfLine
            if (lineNo != null) "at $original.$method($simple.kt:$lineNo)"
            else "at $original.$method($simple.kt)"
        }
        out = CAUSE_LINE.replace(out) { m ->
            val prefix = m.groupValues[1]
            val obf = m.groupValues[2]
            val info = classes[obf] ?: return@replace m.value
            "$prefix${info.original}:"
        }
        return out
    }

    private fun mapLine(info: ClassInfo, obfMethod: String, obf: Int): Int {
        // 区间命中取原行区间起点 + 偏移；都不命中就保留混淆行号（比抹成 0 有用）
        for (r in info.lines) {
            if (obf >= r[0] && obf <= r[1]) {
                val span = r[1] - r[0]
                val offset = if (span == 0) 0 else (obf - r[0]).coerceAtMost(r[3] - r[2])
                return r[2] + offset
            }
        }
        // 没有内联子块时，成员行自带的 min:max 就是唯一线索（单行方法 min==max 可直取）
        val own = info.origLines[obfMethod]
        if (own != null && own[0] == own[1]) return own[0]
        return obf
    }

    private fun lineOf(fileLine: String): Int? =
        fileLine.substringAfterLast(':', "").toIntOrNull()

    private fun simpleName(original: String): String {
        // 内部类 `Outer$Inner` 在堆栈里文件名仍是 Outer.kt
        val simple = original.substringAfterLast('.').substringBefore('\$')
        return simple.ifBlank { "Source" }
    }
}

/**
 * ELF 里的函数符号表，用来把 tombstone 的 `pc` 变成函数名。
 *
 * 只需要 `.symtab` / `.dynsym`（strip 过的包往往还有 dynsym），不读 DWARF：
 * 手机端给到「哪个函数 + 偏移」已经比 `libfoo.so+0x14560` 强一大截，
 * 文件和行号那种精度留给桌面工具。
 */
class ElfSymbols private constructor(private val symbols: List<Sym>) {

    private class Sym(val addr: Long, val size: Long, val name: String)

    fun lookup(offset: Long): String? {
        // 二分找 addr <= offset 的最后一个符号
        var lo = 0
        var hi = symbols.size - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (symbols[mid].addr <= offset) {
                hit = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (hit < 0) return null
        val s = symbols[hit]
        if (s.size > 0 && offset >= s.addr + s.size) return null
        return s.name
    }

    companion object {
        /** 单测用：直接给 (地址, 大小, 名字) 三元组，不必造一个真 ELF */
        internal fun forTest(items: List<Triple<Long, Long, String>>): ElfSymbols =
            ElfSymbols(items.map { Sym(it.first, it.second, it.third) }.sortedBy { it.addr })

        private const val SHT_SYMTAB = 2
        private const val SHT_DYNSYM = 11
        private const val STT_FUNC = 2
        private const val STT_NOTYPE = 0

        fun parse(bytes: ByteArray): ElfSymbols {
            if (bytes.size < 64) return ElfSymbols(emptyList())
            val is64 = bytes[4].toInt() == 2
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val shoff = if (is64) buf.getLong(0x28) else buf.getInt(0x20).toLong() and 0xFFFFFFFFL
            val shentsize = (if (is64) buf.getShort(0x3A) else buf.getShort(0x2E)).toInt() and 0xFFFF
            val shnum = (if (is64) buf.getShort(0x3C) else buf.getShort(0x30)).toInt() and 0xFFFF
            if (shoff <= 0 || shnum <= 0) return ElfSymbols(emptyList())

            data class Sec(val type: Int, val offset: Long, val size: Long, val link: Int, val entsize: Long)

            val secs = ArrayList<Sec>(shnum)
            for (i in 0 until shnum) {
                val base = (shoff + i.toLong() * shentsize).toInt()
                if (base + shentsize > bytes.size) break
                val type = buf.getInt(base + 4)
                val offset = if (is64) buf.getLong(base + 24) else buf.getInt(base + 16).toLong() and 0xFFFFFFFFL
                val size = if (is64) buf.getLong(base + 32) else buf.getInt(base + 20).toLong() and 0xFFFFFFFFL
                val link = buf.getInt(if (is64) base + 40 else base + 24)
                val entsize = if (is64) buf.getLong(base + 56) else buf.getInt(base + 36).toLong() and 0xFFFFFFFFL
                secs.add(Sec(type, offset, size, link, entsize))
            }

            val out = ArrayList<Sym>()
            for (s in secs) {
                if (s.type != SHT_SYMTAB && s.type != SHT_DYNSYM) continue
                val strSec = secs.getOrNull(s.link) ?: continue
                val ent = if (s.entsize > 0) s.entsize.toInt() else if (is64) 24 else 16
                var p = s.offset.toInt()
                val end = (s.offset + s.size).toInt().coerceAtMost(bytes.size)
                while (p + ent <= end) {
                    val nameOff = buf.getInt(p)
                    val info = buf.get(p + (if (is64) 4 else 12)).toInt() and 0xFF
                    val type = info and 0xF
                    val value = if (is64) buf.getLong(p + 8) else buf.getInt(p + 4).toLong() and 0xFFFFFFFFL
                    val sz = if (is64) buf.getLong(p + 16) else buf.getInt(p + 8).toLong() and 0xFFFFFFFFL
                    if (nameOff > 0 && (type == STT_FUNC || type == STT_NOTYPE) && value != 0L) {
                        val name = readString(bytes, strSec.offset.toInt() + nameOff)
                        if (name.isNotEmpty()) {
                            out.add(Sym(value, sz, name))
                        }
                    }
                    p += ent
                }
            }
            out.sortBy { it.addr }
            return ElfSymbols(out)
        }

        private fun readString(bytes: ByteArray, start: Int): String {
            if (start < 0 || start >= bytes.size) return ""
            var end = start
            while (end < bytes.size && bytes[end] != 0.toByte()) end++
            return String(bytes, start, end - start, Charsets.UTF_8)
        }
    }
}

/** tombstone 里的帧：`#00 pc 0000000000014560  base.apk!libfoo.so (Foo::Draw()+96)` */
private val NATIVE_FRAME = Regex("#(\\d+)\\s+pc\\s+([0-9a-fA-F]{2,16})\\s+(\\S+)")

/**
 * native 帧还原：按模块名找已导入的 .so，用 pc 偏移查符号表，在行尾补 `→ 函数名`。
 * 行里已经有符号（`(Foo::Draw()+96)`）的不动，只在「只有模块名和偏移」时补。
 */
fun retraceNative(text: String, symbols: Map<String, ElfSymbols>): String {
    if (symbols.isEmpty()) return text
    // 按行处理：tombstone 里已经有符号的帧写成 `libfoo.so (Foo::Draw()+16)`，
    // 只看正则命中片段判断不出来，必须看整行有没有括号
    return text.lineSequence().joinToString("\n") { line ->
        if (line.contains("(") || !line.contains(" pc ")) return@joinToString line
        val m = NATIVE_FRAME.find(line) ?: return@joinToString line
        val pc = m.groupValues[2].toLongOrNull(16) ?: return@joinToString line
        val module = m.groupValues[3].substringAfterLast('!').substringAfterLast('/')
        val elf = symbols[module] ?: return@joinToString line
        val name = elf.lookup(pc) ?: return@joinToString line
        line.replace(m.value, m.value + "  → " + name)
    }
}
