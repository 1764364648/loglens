package dev.loglens.data

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 没有 `mapping.txt` 时，唯一的出路：**直接把那段代码从对方 APK 的 dex 里读出来**。
 *
 * 为什么这条路对「别人的 App」成立：
 * - 类名和方法名被混淆了（`t4.y1.f`），**但它调用了谁没有混淆**——
 *   `java.lang.String.length`、`android.content.res.Resources.getColor` 这些框架/库名字必须留着，
 *   否则代码跑不起来。崩溃现场调用了什么，一眼就能对上 `Caused by:` 的异常类型。
 * - 它引用的字符串常量也在 dex 里，没有被加密时能直接读（`"price"`、URL、错误模板）。
 *
 * 做不到的：还原真实类名/方法名/行号——那需要对方的 `mapping.txt`，而它只在对方构建机上，
 * 公开发布的 APK 里没有（R8 还会把 `SourceFile` 换成 `r8-map-id-<构建hash>`，连文件名都不给）。
 *
 * 这里只做「读一段方法体」这件事，不反汇编成可读源码：dex 指令按 2 字节对齐滑一遍，
 * 只挑 `invoke-*` 与 `const-string`，并对索引做合法性校验，避免把操作数误当指令。
 */
object DexProbe {

    /** 一段方法体读出来的东西 */
    data class Insight(
        val classDesc: String,
        val method: String,
        val sourceFile: String?,
        /** 它调用了哪些方法，框架/库的名字是真实的，混淆的仍是 `a.b.c` */
        val calls: List<String>,
        /** 方法体里引用到的字符串常量 */
        val strings: List<String>
    ) {
        /** 给界面用的一行为一句话；没有内容时返回 null，由调用方决定不显示 */
        fun summary(): String? {
            if (calls.isEmpty() && strings.isEmpty()) return null
            val sb = StringBuilder()
            val framework = calls.filter { isFrameworkName(it) }
            if (framework.isNotEmpty()) {
                sb.append("调用了 ").append(framework.take(6).joinToString("、"))
                if (framework.size > 6) sb.append(" 等 ").append(framework.size).append(" 处")
            }
            if (strings.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("；")
                sb.append("引用了字符串 ").append(strings.take(4).joinToString("、") { "“$it”" })
            }
            return sb.toString().ifEmpty { null }
        }

        /** 名字没被混淆的那些调用（框架 / 常见开源库）最有信息量，排前面 */
        fun frameworkCalls(): List<String> = calls.filter { isFrameworkName(it) }

        private fun isFrameworkName(name: String): Boolean =
            name.startsWith("android.") || name.startsWith("androidx.") ||
                name.startsWith("java.") || name.startsWith("javax.") ||
                name.startsWith("kotlin.") || name.startsWith("okhttp3.") ||
                name.startsWith("retrofit2.") || name.startsWith("com.google.") ||
                name.startsWith("com.android.") || name.startsWith("org.json.")
    }

    /** 在多个 dex（multidex）里逐个找，命中即返回 */
    fun find(dexes: Sequence<ByteArray>, classDesc: String, method: String): Insight? {
        for (dex in dexes) {
            findInDex(dex, classDesc, method)?.let { return it }
        }
        return null
    }

    /** 单个 dex。任何越界/截断都返回 null，不抛异常——这是分析别人 App，输入不可信 */
    fun findInDex(dex: ByteArray, classDesc: String, method: String): Insight? =
        runCatching { Reader(dex).insight(classDesc, method) }.getOrNull()

    private class Reader(private val b: ByteArray) {
        private val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        private var nStr = 0
        private var strOff = 0
        private var nType = 0
        private var typeOff = 0
        private var nMethod = 0
        private var methodOff = 0
        private var nClass = 0
        private var classOff = 0
        private val strCache = HashMap<Int, String>()

        init {
            require(b.size > 0x70) { "dex 太小" }
            require(b[0] == 'd'.code.toByte() && b[1] == 'e'.code.toByte() && b[2] == 'x'.code.toByte()) {
                "不是 dex"
            }
            nStr = u4(0x38); strOff = u4(0x3C)
            nType = u4(0x40); typeOff = u4(0x44)
            nMethod = u4(0x58); methodOff = u4(0x5C)
            nClass = u4(0x60); classOff = u4(0x64)
        }

        fun insight(classDesc: String, methodName: String): Insight? {
            for (i in 0 until nClass) {
                val def = classOff + i * 32
                if (u4(def) >= nType) continue
                val desc = type(u4(def))
                if (desc != classDesc) continue
                val srcIdx = u4(def + 16)
                val source = if (srcIdx == -1) null else string(srcIdx)
                val dataOff = u4(def + 24)
                if (dataOff == 0) return Insight(classDesc, methodName, source, emptyList(), emptyList())
                val found = methods(dataOff).firstOrNull { it.second == methodName } ?: return null
                val codeOff = found.third
                if (codeOff == 0) return Insight(classDesc, methodName, source, emptyList(), emptyList())
                val (calls, strings) = scan(codeOff)
                return Insight(classDesc, methodName, source, calls, strings)
            }
            return null
        }

        /** class_data_item → (methodIdx, 名字, code_off) */
        private fun methods(dataOff: Int): List<Triple<Int, String, Int>> {
            var p = dataOff
            val staticFields = uleb(p).also { p = it.second }.first
            val instFields = uleb(p).also { p = it.second }.first
            val direct = uleb(p).also { p = it.second }.first
            val virtual = uleb(p).also { p = it.second }.first
            repeat(staticFields + instFields) {
                p = uleb(p).second
                p = uleb(p).second
            }
            val out = ArrayList<Triple<Int, String, Int>>(direct + virtual)
            for (count in intArrayOf(direct, virtual)) {
                var idx = 0
                repeat(count) {
                    val (diff, p1) = uleb(p); p = p1
                    p = uleb(p).second          // access_flags
                    val (code, p2) = uleb(p); p = p2
                    idx += diff
                    if (idx < nMethod) out.add(Triple(idx, methodRef(idx).second, code))
                }
            }
            return out
        }

        /** (类描述符, 方法名)；同时用来校验索引是否合法 */
        private fun methodRef(i: Int): Pair<String, String> {
            val off = methodOff + i * 8
            val cls = u2(off)
            val nameIdx = u4(off + 4)
            return type(cls) to string(nameIdx)
        }

        private fun scan(codeOff: Int): Pair<List<String>, List<String>> {
            val insnsSize = u4(codeOff + 12)
            val base = codeOff + 16
            val end = minOf(base + insnsSize * 2L, b.size.toLong()).toInt()
            val calls = LinkedHashSet<String>()
            val strings = ArrayList<String>()
            var q = base
            while (q + 4 <= end) {
                val op = b[q].toInt() and 0xFF
                when {
                    op == 0x1A -> {           // const-string vAA, string@BBBB
                        val v = u2(q + 2)
                        addString(v, strings)
                        q += 2
                    }
                    op == 0x1B -> {           // const-string/jumbo
                        val v = u4(q + 2)
                        addString(v, strings)
                        q += 3
                    }
                    op in 0x6E..0x72 -> {     // invoke-*，索引紧跟在操作码后面
                        val v = u2(q + 2)
                        if (v < nMethod) {
                            val (cls, name) = methodRef(v)
                            if (cls.startsWith("L") && name.isNotEmpty()) {
                                calls.add(cls.substring(1, cls.length - 1).replace('/', '.') + '.' + name)
                            }
                        }
                        q += 2
                    }
                    else -> q += 2
                }
                if (calls.size > 200) break
            }
            return calls.take(60).toList() to strings.take(25)
        }

        private fun addString(idx: Int, out: MutableList<String>) {
            if (idx < 0 || idx >= nStr || out.size >= 25) return
            val s = string(idx)
            // 太短或纯符号的多半是误读出来的垃圾，只留「看起来是人写的」那种
            if (s.length < 2 || out.contains(s)) return
            if (!s.any { it.isLetter() || it.code > 0x2000 }) return
            if (s.length > 120) return
            out.add(s)
        }

        fun string(i: Int): String {
            strCache[i]?.let { return it }
            var off = u4(strOff + i * 4)
            // 跳过 uleb128 的 utf16 长度
            while (true) {
                val x = b[off].toInt() and 0xFF
                off++
                if (x and 0x80 == 0) break
            }
            var e = off
            while (e < b.size && b[e] != 0.toByte()) e++
            val s = String(b, off, e - off, Charsets.UTF_8)
            strCache[i] = s
            return s
        }

        fun type(i: Int): String {
            if (i < 0 || i >= nType) return ""
            val si = u4(typeOff + i * 4)
            return if (si < nStr) string(si) else ""
        }

        fun u4(off: Int): Int {
            if (off + 4 > b.size || off < 0) return -1
            return buf.getInt(off)
        }

        fun u2(off: Int): Int {
            if (off + 2 > b.size || off < 0) return 0xFFFF
            return buf.getShort(off).toInt() and 0xFFFF
        }

        fun uleb(start: Int): Pair<Int, Int> {
            var p = start
            var r = 0
            var s = 0
            while (p < b.size) {
                val x = b[p].toInt() and 0xFF
                p++
                r = r or ((x and 0x7F) shl s)
                if (x and 0x80 == 0) break
                s += 7
                if (s > 28) break
            }
            return r to p
        }
    }
}
