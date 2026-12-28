package dev.loglens.data

/**
 * 送给 AI 的一段日志。
 *
 * 发送单位是「片段」不是「流」：把 logcat 持续推给模型，等于每秒几千 token，
 * 用户自付成本撑不住，模型输出速度也永远追不上。所以只在这里做一次性裁剪，
 * 三条触发路径（手动选 / 崩溃自动 / 复现片段）都走这一个入口。
 */
data class PreparedSegment(
    /** 每行已带 `L12 | ` 前缀：AI 的结论要能指回具体行，用户才核对得动 */
    val lines: List<String>,
    val text: String,
    val rawChars: Int,
    val redacted: Boolean,
    /** 与 [lines] 一一对应，用于从结论回跳列表 */
    val ids: List<Long>
) {
    /** 粗估：中英混排按 3 字符 ≈ 1 token，只用于给用户一个量级 */
    val estTokens: Int get() = text.length / 3 + 1
}

object LogSegment {

    // 保守脱敏：只替换一眼能确认是敏感值的形态，不擅自改写日志语义
    private val KV = Regex(
        """(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|passwd|pwd|authorization)\s*[:=]\s*)["']?[A-Za-z0-9\-._~+/]{8,}["']?"""
    )
    private val BEARER = Regex("""(?i)(bearer\s+)[A-Za-z0-9\-._~+/]{8,}""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val PHONE = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val LONG_HEX = Regex("""(?<![0-9a-fA-F])[0-9a-fA-F]{16,}(?![0-9a-fA-F])""")

    fun redact(line: String): String {
        var s = line
        s = KV.replace(s) { it.groupValues[1] + "<已脱敏>" }
        s = BEARER.replace(s) { it.groupValues[1] + "<已脱敏>" }
        s = EMAIL.replace(s, "<邮箱>")
        s = PHONE.replace(s, "<手机号>")
        s = LONG_HEX.replace(s, "<长串>")
        return s
    }

    /**
     * 按选中行裁出片段。[lines] 必须已经按时间正序排好（调用方负责翻正）。
     * @param context 选中范围外再扩几行上下文（崩溃场景用它，手动选默认 0）
     */
    fun build(
        lines: List<LogEntry>,
        picked: Set<Long>,
        context: Int = 0,
        redactOn: Boolean = true
    ): PreparedSegment {
        if (lines.isEmpty() || picked.isEmpty()) {
            return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        }
        val hit = lines.indices.filter { lines[it].id in picked }
        if (hit.isEmpty()) {
            return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        }
        val from = (hit.first() - context).coerceAtLeast(0)
        val to = (hit.last() + context).coerceAtMost(lines.lastIndex)
        val slice = lines.subList(from, to + 1)

        val ids = ArrayList<Long>(slice.size)
        val out = ArrayList<String>(slice.size)
        slice.forEachIndexed { i, e ->
            ids.add(e.id)
            val body = format(e)
            out.add("L${i + 1} | " + if (redactOn) redact(body) else body)
        }
        val text = out.joinToString("\n")
        return PreparedSegment(out, text, out.sumOf { it.length }, redactOn, ids)
    }

    private fun format(e: LogEntry): String = buildString {
        if (e.time.isNotEmpty()) append(e.time).append(' ')
        append(e.level.letter).append('/').append(e.tag)
        if (e.pid > 0) append('(').append(e.pid).append(')')
        append(": ").append(e.message)
    }
}
