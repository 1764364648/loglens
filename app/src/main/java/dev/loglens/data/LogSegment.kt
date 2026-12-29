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
    val ids: List<Long>,
    /** 被折叠掉的行数（重复刷屏 + 重复崩溃），用于界面回显「这一段省了多少」 */
    val collapsedLines: Int = 0,
    /** 选中的范围内一共识别出几种不同的崩溃签名，0 表示没有崩溃 */
    val crashKinds: Int = 0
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
     * 没检测到崩溃时的自动挑选：发哪几行由工具决定，不让用户自己勾。
     *
     * 顺序：最近的 ERROR/ASSERT（真报错）→ 没有就最近的 WARN → 再没有才退回最近若干行原文。
     * 入参按「新 → 旧」排（日志页 visible 就是这个顺序），take 出来的就是最近的那几条。
     */
    data class AutoPick(val ids: Set<Long>, val label: String, val total: Int)

    fun autoPick(lines: List<LogEntry>, limit: Int = 60): AutoPick {
        if (lines.isEmpty()) return AutoPick(emptySet(), "没东西", 0)
        val severe = lines.filter { it.level.priority >= LogLevel.ERROR.priority }
        if (severe.isNotEmpty()) {
            return AutoPick(
                severe.take(limit).mapTo(HashSet()) { it.id },
                "最近的 ERROR / ASSERT 行",
                severe.size
            )
        }
        val warn = lines.filter { it.level.priority >= LogLevel.WARN.priority }
        if (warn.isNotEmpty()) {
            return AutoPick(
                warn.take(limit).mapTo(HashSet()) { it.id },
                "最近的 WARN 行",
                warn.size
            )
        }
        return AutoPick(
            lines.take(limit).mapTo(HashSet()) { it.id },
            "最近 ${minOf(limit, lines.size)} 行原文",
            lines.size
        )
    }

    /**
     * 按选中行裁出片段。[lines] 必须已经按时间正序排好（调用方负责翻正）。
     *
     * @param context 选中范围外再扩几行上下文（崩溃场景用它，手动选默认 0）
     * @param dedupe  折叠重复：连续刷屏合并成一条、同一崩溃出现第二次只留引用。
     *                不折叠的话「一个异常刷 200 行」会原样发 200 行，token 全花在重复上，
     *                模型也容易把注意力放在重复次数而不是不同错误上。
     */
    fun build(
        lines: List<LogEntry>,
        picked: Set<Long>,
        context: Int = 0,
        redactOn: Boolean = true,
        dedupe: Boolean = true
    ): PreparedSegment {
        if (lines.isEmpty() || picked.isEmpty()) {
            return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        }
        val hit = lines.indices.filter { lines[it].id in picked }
        if (hit.isEmpty()) {
            return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        }
        var from = hit.first() - context
        var to = hit.last() + context
        // 命中范围只要碰到一个崩溃事件，就扩成整个事件：用户不需要知道哪几行是崩溃，
        // 手动点中堆栈中间那两行，也要拿到「崩溃前因 + 完整堆栈」
        for (ep in CrashEpisodes.scan(lines)) {
            if (hit.first() <= ep.to && hit.last() >= ep.from) {
                from = minOf(from, ep.from)
                to = maxOf(to, ep.to)
            }
        }
        from = from.coerceAtLeast(0)
        to = to.coerceAtMost(lines.lastIndex)
        return render(lines.subList(from, to + 1), redactOn, dedupe)
    }

    /** 直接按一个已经切好的崩溃事件出片段（界面上的「分析这个崩溃」走这条路） */
    fun buildEpisode(
        lines: List<LogEntry>,
        ep: CrashEpisode,
        redactOn: Boolean = true,
        dedupe: Boolean = true
    ): PreparedSegment {
        if (lines.isEmpty()) return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        val from = ep.from.coerceIn(0, lines.lastIndex)
        val to = ep.to.coerceIn(0, lines.lastIndex)
        if (from > to) return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        return render(lines.subList(from, to + 1), redactOn, dedupe)
    }

    /**
     * 一次分析多个崩溃事件：不同签名各取最新一次，按时间顺序拼起来，段与段之间插标题行。
     *
     * 用户要的往往是「这次崩了几种、分别是什么」，只看最新一条会漏掉别的。
     * 同一签名只保留最新那一次（标题里会写共出现几次），避免同一件事发多遍。
     *
     * @param limit 最多带几个事件，超出只取最近的几个，防止 token 失控
     */
    fun buildEpisodes(
        lines: List<LogEntry>,
        eps: List<CrashEpisode>,
        redactOn: Boolean = true,
        dedupe: Boolean = true,
        limit: Int = 5
    ): PreparedSegment {
        if (lines.isEmpty() || eps.isEmpty()) {
            return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        }
        // 同签名只留最新一次
        val latestBySig = LinkedHashMap<String, CrashEpisode>()
        eps.forEach { latestBySig[it.sig] = it }
        val all = latestBySig.values.sortedBy { it.from }
        val keep = if (all.size <= limit) all else all.takeLast(limit)
        val droppedKinds = all.size - keep.size

        val ids = ArrayList<Long>()
        val out = ArrayList<String>()
        var no = 1
        var collapsed = 0

        fun line(id: Long, body: String) {
            ids.add(id)
            out.add("L$no | " + if (redactOn) redact(body) else body)
            no++
        }

        line(
            lines[keep.first().headIdx].id,
            "\u27ea本次共 ${keep.size} 种崩溃" +
                if (droppedKinds > 0) "（另有 $droppedKinds 种更早的未列出）" else "" +
                "，按发生时间排列\u27eb"
        )

        keep.forEachIndexed { k, ep ->
            line(
                lines[ep.headIdx].id,
                "\u27ea崩溃 ${k + 1}/${keep.size}：${ep.title} · pid ${ep.pid}" +
                    " · 本体 ${ep.bodyLines} 行 · 同签名共 ${ep.repeats} 次\u27eb"
            )
            val from = ep.from.coerceIn(0, lines.lastIndex)
            val to = ep.to.coerceIn(0, lines.lastIndex)
            if (from > to) return@forEachIndexed
            val seg = render(lines.subList(from, to + 1), redactOn, dedupe, no)
            ids.addAll(seg.ids)
            out.addAll(seg.lines)
            no += seg.lines.size
            collapsed += seg.collapsedLines
        }

        // 崩溃段统一走符号化：导入了 mapping.txt / .so 才有实际动作，没导入就是原样
        val text = Symbolizer.symbolize(out.joinToString("\n"))
        return PreparedSegment(out, text, out.sumOf { it.length }, redactOn, ids, collapsed, keep.size)
    }

    /** 裁好的行 → 折叠 → 编号 → 脱敏。所有入口最后都走这里 */
    private fun render(
        slice: List<LogEntry>,
        redactOn: Boolean,
        dedupe: Boolean,
        baseNo: Int = 1
    ): PreparedSegment {
        val chunks = if (dedupe) {
            collapse(slice)
        } else {
            slice.mapIndexed { i, e -> Chunk(i + 1, i + 1, listOf(e)) }
        }

        val ids = ArrayList<Long>(chunks.size)
        val out = ArrayList<String>(chunks.size)
        var collapsed = 0

        fun emit(idx: Int, id: Long, body: String) {
            ids.add(id)
            out.add("L${baseNo + idx - 1} | " + if (redactOn) redact(body) else body)
        }

        for (c in chunks) {
            if (c.isAlias) {
                collapsed += c.lastIdx - c.startIdx + 1
                emit(
                    c.startIdx,
                    c.aliasId,
                    "\u27ea同一崩溃第 ${c.kth} 次：${c.sig.removePrefix("c|")}" +
                        "（L${c.startIdx}–L${c.lastIdx} 共 ${c.lastIdx - c.startIdx + 1} 行，" +
                        "与 L${c.expandedIdx} 那次完全相同，已折叠）\u27eb"
                )
            } else {
                c.entries.forEachIndexed { i, e -> emit(c.startIdx + i, e.id, format(e)) }
                if (c.repeat > 1) {
                    collapsed += (c.repeat - 1) * c.entries.size
                    emit(
                        c.lastIdx,
                        c.entries.last().id,
                        "\u27ea与上方完全相同的内容又连续出现 ${c.repeat - 1} 次" +
                            "（这段区间 L${c.startIdx}–L${c.lastIdx} 共 ${c.lastIdx - c.startIdx + 1} 行，已折叠）\u27eb"
                    )
                }
            }
        }

        val crashKinds = chunks.mapNotNull { c ->
            if (c.sig.startsWith("c|")) c.sig else null
        }.distinct().size

        // 崩溃段统一走符号化：导入了 mapping.txt / .so 才有实际动作，没导入就是原样
        val text = Symbolizer.symbolize(out.joinToString("\n"))
        return PreparedSegment(out, text, out.sumOf { it.length }, redactOn, ids, collapsed, crashKinds)
    }

    private fun format(e: LogEntry): String = buildString {
        if (e.time.isNotEmpty()) append(e.time).append(' ')
        append(e.level.letter).append('/').append(e.tag)
        if (e.pid > 0) append('(').append(e.pid).append(')')
        append(": ").append(e.message)
    }

    // ── 折叠 ─────────────────────────────────────────────────

    /**
     * 折叠后的一段，三种形态共用这一个结构（多态在 when 里拿不到 smart cast，
     * 直接用一个可变字段集合更省事）：
     * - 普通块：entries 非空，repeat = 1
     * - 连续重复：entries 非空，repeat > 1，只保留第一段的完整内容
     * - 跨段重复的崩溃：entries 为空，用 kth / expandedIdx / aliasId 指向首处
     */
    private data class Chunk(
        /** 在原切片里的 1-based 起始序号，就是 `Lnn` 那个 nn */
        val startIdx: Int,
        val lastIdx: Int,
        val entries: List<LogEntry> = emptyList(),
        val repeat: Int = 1,
        /** 归一化签名：`c|异常类名` 或 `l|级别|tag|原文` */
        val sig: String = "",
        /** 崩溃的第几次出现（仅 alias 有效） */
        val kth: Int = 0,
        /** 首次展开的位置（仅 alias 有效） */
        val expandedIdx: Int = 0,
        /** alias 行回跳用的 id（= 首处首行 id） */
        val aliasId: Long = 0L
    ) {
        val isAlias: Boolean get() = entries.isEmpty()
    }

    private fun sigOf(block: List<LogEntry>): String {
        // 崩溃按事件签名归并（和「崩溃统计」面板、崩溃事件切分同一套口径）
        if (block.any { it.isCrash }) return "c|" + CrashEpisodes.signatureOf(block)
        val head = block[0]
        return "l|" + head.level.letter + "|" + head.tag + "|" + head.message
    }

    private fun collapse(slice: List<LogEntry>): List<Chunk> {
        // 切块：非续行开新块，续行归上一块；切片首行若是续行就自己成块
        val blocks = ArrayList<Chunk>()
        var cur: ArrayList<LogEntry>? = null
        var start = 0
        slice.forEachIndexed { i, e ->
            var c = cur
            if (c == null || !e.isContinuation) {
                c?.let { blocks.add(Chunk(start, start + it.size - 1, it, sig = sigOf(it))) }
                c = ArrayList()
                start = i + 1
            }
            c.add(e)
            cur = c
        }
        cur?.let { blocks.add(Chunk(start, start + it.size - 1, it, sig = sigOf(it))) }

        val out = ArrayList<Chunk>(blocks.size)
        val firstCrash = HashMap<String, Pair<Int, Long>>()
        val crashCount = HashMap<String, Int>()
        for (b in blocks) {
            val prev = out.lastOrNull()

            // 1) 紧挨着的同签名 → 并进上一条，累加次数
            if (prev != null && !prev.isAlias && prev.sig == b.sig) {
                out[out.lastIndex] = prev.copy(repeat = prev.repeat + 1, lastIdx = b.lastIdx)
                continue
            }

            // 2) 崩溃且同签名之前展开过 → 只留一行引用，指向第一次展开的位置
            if (b.sig.startsWith("c|")) {
                val first = firstCrash[b.sig]
                if (first != null) {
                    val kth = (crashCount[b.sig] ?: 1) + 1
                    crashCount[b.sig] = kth
                    out.add(
                        Chunk(
                            startIdx = b.startIdx,
                            lastIdx = b.lastIdx,
                            sig = b.sig,
                            kth = kth,
                            expandedIdx = first.first,
                            aliasId = first.second
                        )
                    )
                    continue
                }
                firstCrash[b.sig] = b.startIdx to b.entries[0].id
                crashCount[b.sig] = 1
            }

            out.add(b)
        }
        return out
    }
}
