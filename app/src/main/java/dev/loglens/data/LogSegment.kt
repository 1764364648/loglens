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
    val crashKinds: Int = 0,
    /**
     * 带 `>>` 标记的行数——崩溃头。
     *
     * 为什么要标记：一段 60 行的 logcat 里可能只有 1 行是崩溃头，其余是堆栈和噪声。
     * 不给标记，模型得自己在几十行里找入口，容易抓错行；给了标记它才知道
     * 「症状是从这一行开始被记录的」，也才理解得了「这一行不等于根因」。
     */
    val crashHeads: Int = 0,
    /** 来自磁盘回读的更早历史行数（H 前缀），0 表示整个片段都在内存窗口内 */
    val historyLines: Int = 0,
    /**
     * 符号化被跳过时的说明（版本对不上等）。
     *
     * 空串表示没什么可说的。有值时必须原样带给用户：让他看到 `at a.b.c.run` 却不说
     * 「这段是上一版的堆栈，mapping 对不上」，他只会以为符号化坏了。
     */
    val symbolNote: String = ""
) {
    /** 粗估：中英混排按 3 字符 ≈ 1 token，只用于给用户一个量级 */
    val estTokens: Int get() = text.length / 3 + 1

    /**
     * 把磁盘回读的前因插到片段最前面。
     *
     * 编号用 `H` 前缀，和正文的 `L` 分开：混在一套编号里，模型引「（L5）」时
     * 可能指的是插进来的历史行而不是正文第 5 行，用户对着看就对不上。
     * 这些行的 id 填 -1——它们在当前内存列表里不存在，点结论也跳不过去。
     */
    fun withHistory(entries: List<LogEntry>): PreparedSegment {
        if (entries.isEmpty()) return this
        val rows = entries.mapIndexed { i, e -> "H${i + 1} | " + fmtRow(e) }
        val merged = rows + lines
        val text = merged.joinToString("\n")
        val at = earliestMillis(merged)
        return copy(
            lines = merged,
            text = Symbolizer.symbolize(text, at),
            rawChars = merged.sumOf { it.length },
            ids = List(rows.size) { -1L } + ids,
            historyLines = rows.size,
            symbolNote = Symbolizer.note(text, at) ?: ""
        )
    }

    private fun fmtRow(e: LogEntry): String = buildString {
        if (e.time.isNotEmpty()) append(e.time).append(' ')
        append(e.level.letter).append('/').append(e.tag)
        if (e.pid > 0) append('(').append(e.pid).append(')')
        append(": ").append(e.message)
    }
}

object LogSegment {

    /** 脱敏实现挪到 [Redact]（那里按上下文词 / 形态白名单 / 熵 / 类型+指纹处理），这里只保留入口 */
    fun redact(line: String): String = Redact.redact(line)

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
        dedupe: Boolean = true,
        /**
         * 补前因用的更完整列表（通常是未筛选的全量内存窗口）。
         *
         * 为什么要这个：用户搜 `is:crash` 时视图里只剩崩溃行和堆栈，
         * [ep] 的 `from` 往前找 15 行全是空的，崩溃前因（触发它的那几条 W/I）
         * 已经被筛掉了。拿崩溃头 id 回全量里重定位，前因才补得回来。
         *
         * 传 null 或与 [lines] 是同一份时按原样出片段。
         */
        contextPool: List<LogEntry>? = null
    ): PreparedSegment {
        if (lines.isEmpty()) return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        val w = widen(lines, ep, contextPool)
        if (w.slice.isEmpty()) return PreparedSegment(emptyList(), "", 0, redactOn, emptyList())
        return render(w.slice, redactOn, dedupe, headId = w.headId)
    }

    /**
     * 把事件映射回更完整的列表：用崩溃头 id 在 pool 里重定位，
     * 往前取 [HEAD_CONTEXT] 行前因，本体长度 (to-headIdx) 保持不变。
     * 定位不到就沿用原列表和原下标，不做任何猜测。
     */
    private data class Widen(
        val slice: List<LogEntry>,
        val headId: Long?
    )

    private const val HEAD_CONTEXT = 15

    /**
     * 前因最多回溯多久。
     *
     * 60 秒太宽了：实测「12-29 10:00:58 的 FATAL EXCEPTION」把 23 秒前**另一场崩溃**
     * （10:00:35）的堆栈尾部当成前因挂了上去，读起来就像这场崩溃是从那段 at 里抛出来的。
     * 真正的触发日志一般在崩溃前一瞬，卡 12 秒既够用也切得开相邻两次崩溃。
     */
    private const val CONTEXT_WINDOW_MS = 12_000L

    /** 前因里最多放几条别的进程的行（同 pid 够多时只用它们补位） */
    private const val OTHER_CONTEXT = 3

    /** 为找前因最多往回扫多少行：整机模式行密度高，纯按行数倒回会拉进整屏刷屏 */
    private const val OTHER_SCAN = 400

    /** 取本体时向后最多跨多久：稀疏池里崩溃头后面紧接的可能已是下一场崩溃 */
    private const val BODY_GAP_MS = 2_000L

    private fun widen(lines: List<LogEntry>, ep: CrashEpisode, pool: List<LogEntry>?): Widen {
        val same = pool == null || pool === lines
        val headFromLines = if (same) null else lines.getOrNull(ep.headIdx)
        val headId = headFromLines?.id
        if (headId != null) {
            // 方向必须统一。`analysisPool()` / `snapshot()` 都是「新→旧」，而 `crashKept()` 是「旧→新」。
            // 原来直接拿 pool 当下标空间用「往前取前因、往后取本体」，在倒序池里就全反了：
            // 实测「12-30 22:24 的 SIGABRT」下面挂着「12-29 10:00 的 r8 堆栈」——那不是前因，
            // 是往「更旧」方向取出来的本体尾巴，时间、pid 全对不上，AI 拿它只会得出错误结论。
            // 按 id 判方向（id 单调递增 = 时间递增），统一转成旧→新再算。
            val asc = pool!!.size < 2 || pool.first().id < pool.last().id
            val p: List<LogEntry> = if (asc) pool else pool.asReversed()
            val idx = p.indexOfFirst { it.id == headId }
            if (idx >= 0) {
                val headMs = CrashEpisodes.parseTime(p[idx].time)
                val headPid = p[idx].pid

                // 前因：优先同 pid。
                //
                // 整机模式下 5000 行窗口只覆盖不到一秒，崩溃头周边十几行往往是
                // AdbDebuggingManager / wificond / SWAP_BufferProc 这类别的进程的刷屏，
                // 实测一段 5 行本体的 SIGSEGV，前因 15 行里 13 行跟崩溃毫无关系。
                // 那种前因看着「有内容」，实际只会把模型注意力带偏。
                // 所以往回扫的时候按 pid 分账：同 pid 最多 HEAD_CONTEXT 行，
                // 别的 pid 只在同 pid 不足时补一点（补位上限 OTHER_CONTEXT），
                // 让「谁杀了我」「谁在报错」这类系统事件还有机会进来。
                val wanted = ArrayList<LogEntry>()
                val own = ArrayList<LogEntry>()
                val other = ArrayList<LogEntry>()
                var i = idx - 1
                var scanned = 0
                while (i >= 0 && scanned < OTHER_SCAN) {
                    val prev = p[i]
                    val prevMs = CrashEpisodes.parseTime(prev.time)
                    // 时间解析不出来时按原来的行为放行，靠行数上限兜住
                    if (headMs > 0 && prevMs > 0 && headMs - prevMs > CONTEXT_WINDOW_MS) break
                    // 撞上另一场崩溃的崩溃头就停：再往前全是上一场崩溃的堆栈，
                    // 挂到这一场下面只会让模型把两件事串成一件。
                    if (prev.isCrash && headPid > 0 && prev.pid > 0 && prev.pid != headPid) break
                    if (headPid <= 0 || prev.pid <= 0 || prev.pid == headPid) {
                        if (own.size < HEAD_CONTEXT) own.add(prev)
                    } else if (other.size < OTHER_CONTEXT) {
                        other.add(prev)
                    }
                    if (own.size >= HEAD_CONTEXT && other.size >= OTHER_CONTEXT) break
                    i--
                    scanned++
                }
                // 同 pid 一条都没有时（崩溃头是 standalone 的一行），别的进程就是唯一线索，
                // 这时候放宽补位额度；同 pid 已经有了，就只补少量
                val otherTake = if (own.isEmpty()) HEAD_CONTEXT else (HEAD_CONTEXT - own.size).coerceIn(0, OTHER_CONTEXT)
                wanted.addAll(own)
                wanted.addAll(other.take(otherTake))

                // 本体：从崩溃头往后取 tail 行，卡时间窗。
                // 不按 pid 卡——tombstone 的 `pid:` / `Build fingerprint` 行 pid 对不上，
                // 卡 pid 反而会把同一块重新撕开。
                val tail = ep.to - ep.headIdx
                val body = ArrayList<LogEntry>(tail + 1)
                body.add(p[idx])
                var k = idx + 1
                var fwd = 0
                while (k <= p.lastIndex && fwd < tail) {
                    val nextMs = CrashEpisodes.parseTime(p[k].time)
                    if (headMs > 0 && nextMs > 0 && nextMs - headMs > BODY_GAP_MS) break
                    body.add(p[k])
                    k++
                    fwd++
                }

                // 前因按时间正序排在前面
                val slice = ArrayList<LogEntry>(wanted.size + body.size)
                slice.addAll(wanted.sortedBy { it.id })
                slice.addAll(body)
                return Widen(slice, headId)
            }
        }
        val fallback = lines.subList(ep.from.coerceIn(0, lines.lastIndex), (ep.to + 1).coerceAtMost(lines.size))
        return Widen(fallback, lines.getOrNull(ep.headIdx)?.id)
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
        limit: Int = 5,
        /** 同 [buildEpisode]：用全量列表补每段的前因 */
        contextPool: List<LogEntry>? = null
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
        val widened = keep.map { widen(lines, it, contextPool) }

        val ids = ArrayList<Long>()
        val out = ArrayList<String>()
        var collapsed = 0
        var heads = 0

        fun line(id: Long, body: String) {
            ids.add(id)
            out.add((if (id > 0) "L$id | " else "") + if (redactOn) redact(body) else body)
        }

        line(
            -1L,
            "\u27ea本次共 ${keep.size} 种崩溃" +
                if (droppedKinds > 0) "（另有 $droppedKinds 种更早的未列出）" else "" +
                "，按发生时间排列\u27eb"
        )

        keep.forEachIndexed { k, ep ->
            val w = widened[k]
            line(
                -1L,
                "\u27ea崩溃 ${k + 1}/${keep.size}：${ep.title} · pid ${ep.pid}" +
                    " · 本体 ${ep.bodyLines} 行 · 同签名共 ${ep.repeats} 次\u27eb"
            )
            if (w.slice.isEmpty()) return@forEachIndexed
            val seg = render(w.slice, redactOn, dedupe, headId = w.headId)
            ids.addAll(seg.ids)
            out.addAll(seg.lines)
            collapsed += seg.collapsedLines
            heads += seg.crashHeads
        }

        // 崩溃段统一走符号化：导入了 mapping.txt / .so 才有实际动作，没导入就是原样。
        // 内置 mapping 只在「这段堆栈出自本次安装」时才用（见 Symbolizer.sameInstallAs），
        // 否则会把上一版的混淆名换成同名但语义完全不同的真实类，产出不存在的调用链。
        val rawText = out.joinToString("\n")
        val at = earliestMillis(out)
        val text = Symbolizer.symbolize(rawText, at)
        val symNote = Symbolizer.note(rawText, at) ?: ""
        return PreparedSegment(
            out, text, out.sumOf { it.length }, redactOn, ids, collapsed, keep.size, heads,
            symbolNote = symNote
        )
    }

    /** 裁好的行 → 折叠 → 编号 → 脱敏。所有入口最后都走这里 */
    private fun render(
        slice: List<LogEntry>,
        redactOn: Boolean,
        dedupe: Boolean,
        @Suppress("UNUSED_PARAMETER") baseNo: Int = 1,
        /**
         * 崩溃头那行的 id，命中就标 `>>`。
         *
         * 光靠 [LogEntry.isCrash] 不够：崩溃头（`Abort message`、tombstone 的 `*** ***`）
         * 未必带 isCrash 位，实测整段出来一个 `>>` 都没有，AI 只能自己在几十行里猜入口。
         * 按 id 比对还顺带免疫折叠——折叠会把区间下标重排，id 不会。
         */
        headId: Long? = null
    ): PreparedSegment {
        // logcat 的 tombstone 块里那些空行会被解析成独立条目（tag 空、消息空），
        // 实测一段 native 崩溃 6 行里有 3 行是空的——占一半篇幅、零信息，
        // 还把 L 编号撑开、把前因挤到后面去。直接丢掉。
        val body = if (slice.any { it.isBlankRow() }) slice.filterNot { it.isBlankRow() } else slice
        val chunks = if (dedupe) {
            collapse(body)
        } else {
            body.mapIndexed { i, e -> Chunk(i + 1, i + 1, listOf(e)) }
        }

        val ids = ArrayList<Long>(chunks.size)
        val out = ArrayList<String>(chunks.size)
        var collapsed = 0
        var heads = 0

        // 行前缀一律用**全局行 id**，不再在片段内部重新编号。
        //
        // 原来这里是 `L${baseNo + idx - 1}`：片段里第 1~n 行被编成 L1..Ln，
        // 和手机列表里那行的 L 号毫无关系。实测 get_crash 输出的 `L4` 指的是
        // 片段第 4 行（12-31 00:03 的 HnTaskRepositoryHelper），而用户在界面上
        // 看到的 L4 是 12-29 10:00 那条 FATAL —— 同一个编号两个内容，
        // 「按同一个编号找到那一行」这句话直接失效，模型引的证据也指不回原文。
        // 改成真实 id 之后，MCP 和界面看到的是同一个坐标，get_context({id}) 也对得上。
        fun idxLabel(i: Int): String = body.getOrNull(i - 1)?.let { "L${it.id}" } ?: "L?"

        fun emit(id: Long, bodyText: String, head: Boolean = false) {
            val mark = head || (headId != null && id == headId)
            ids.add(id)
            if (mark) heads++
            out.add(
                // id < 0 是「⟪…⟫」这类说明行，本来就不是日志条目，不该占一个 L 号
                (if (id > 0) "L$id | " else "") +
                    (if (mark) ">> " else "") +
                    (if (redactOn) redact(bodyText) else bodyText)
            )
        }

        for (c in chunks) {
            if (c.isAlias) {
                collapsed += c.lastIdx - c.startIdx + 1
                emit(
                    c.aliasId,
                    "\u27ea同一崩溃第 ${c.kth} 次：${c.sig.removePrefix("c|")}" +
                        "（${idxLabel(c.startIdx)}–${idxLabel(c.lastIdx)} 共 ${c.lastIdx - c.startIdx + 1} 行，" +
                        "与 ${idxLabel(c.expandedIdx)} 那次完全相同，已折叠）\u27eb"
                )
            } else {
                c.entries.forEachIndexed { _, e -> emit(e.id, format(e), e.isCrash) }
                if (c.repeat > 1) {
                    collapsed += (c.repeat - 1) * c.entries.size
                    emit(
                        c.entries.last().id,
                        "\u27ea与上方完全相同的内容又连续出现 ${c.repeat - 1} 次" +
                            "（这段区间 ${idxLabel(c.startIdx)}–${idxLabel(c.lastIdx)} 共 ${c.lastIdx - c.startIdx + 1} 行，已折叠）\u27eb"
                    )
                }
            }
        }

        val crashKinds = chunks.mapNotNull { c ->
            if (c.sig.startsWith("c|")) c.sig else null
        }.distinct().size

        // 崩溃段统一走符号化：导入了 mapping.txt / .so 才有实际动作，没导入就是原样。
        // 内置 mapping 只在「这段堆栈出自本次安装」时才用（见 Symbolizer.sameInstallAs），
        // 否则会把上一版的混淆名换成同名但语义完全不同的真实类，产出不存在的调用链。
        val rawText = out.joinToString("\n")
        val at = earliestMillis(out)
        val text = Symbolizer.symbolize(rawText, at)
        val symNote = Symbolizer.note(rawText, at) ?: ""
        return PreparedSegment(
            out, text, out.sumOf { it.length }, redactOn, ids, collapsed, crashKinds, heads,
            symbolNote = symNote
        )
    }

    /** 空行条目：tag 与消息都空，只剩时间戳——logcat 里纯排版用 */
    private fun LogEntry.isBlankRow(): Boolean = message.isBlank() && tag.isBlank()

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

/**
 * 这段渲染行里最早的时间戳（毫秒）；没有任何可解析时间时返回 0。
 *
 * 崩溃段的「发生时刻」取最早一行：崩溃头那条自己的时间也在里面，前因行只会更早，
 * 所以用最小值判断「是不是本次安装之后产生的」最保守。
 * 直接从已经排好序的文本行上取，不必再维护一条 LogEntry 通道。
 */
private val SEG_TIME = Regex("^(?:L\\d+ \\| |H\\d+ \\| )?(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})")

private fun earliestMillis(rows: List<String>): Long {
    var best = 0L
    for (r in rows) {
        val m = SEG_TIME.find(r) ?: continue
        val ms = dev.loglens.data.CrashEpisodes.parseTime(m.groupValues[1])
        if (ms > 0 && (best == 0L || ms < best)) best = ms
    }
    return best
}
