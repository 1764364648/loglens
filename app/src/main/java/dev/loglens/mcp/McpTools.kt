package dev.loglens.mcp

import dev.loglens.capture.CaptureController
import dev.loglens.data.AppGraph
import dev.loglens.data.CrashEpisode
import dev.loglens.data.CrashEpisodes
import dev.loglens.data.LogEntry
import dev.loglens.data.LogSegment
import dev.loglens.data.LogTime
import dev.loglens.data.QuerySyntax
import dev.loglens.data.Redact
import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 工具层：把 App 里已有的数据层能力映射成对 AI 可用的 5 个工具。
 *
 * 设计取向：**不给 AI 新口径，只给它界面上已经有的那套口径**。
 * - 行编号沿用 `L12 | ` 前缀，和用户手机屏幕上看到的一致，AI 说「L12」用户能直接找到那一行
 * - 崩溃按签名分组，和「崩溃统计」面板同一套 [CrashEpisodes.signatureOf]
 * - 搜索直接跑用户天天用的 [QuerySyntax]，`is:crash`、`tag:`、`age:` 一个字都不用改
 * - 脱敏走同一个 [Redact]，AI 看到的和发到公网模型里的是同一份
 *
 * 反过来，这里刻意**不提供**的东西：清空缓冲、改设置、启停采集、读别的应用私有文件。
 * 接入的 AI 只应是一个「看日志的读者」，动状态会毁掉用户手上的现场。
 */
object McpTools {

    /** 单次返回的硬上限：MCP 响应过大会把客户端整段丢弃，不如自己截断并明说 */
    private const val MAX_LINES_PER_CALL = 500
    private const val MAX_LINE_CHARS = 2000
    private const val MAX_TOTAL_CHARS = 900_000

    data class ToolDef(
        val name: String,
        val title: String,
        val description: String,
        val schema: JSONObject
    )

    // ── 工具清单 ─────────────────────────────────────────────

    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val obj = JSONObject()
        obj.put("type", "object")
        val p = JSONObject()
        props.forEach { (k, v) -> p.put(k, v) }
        obj.put("properties", p)
        if (required.isNotEmpty()) obj.put("required", JSONArray(required))
        obj.put("additionalProperties", false)
        return obj
    }

    private fun str(desc: String, default: String? = null): JSONObject = JSONObject().apply {
        put("type", "string")
        put("description", desc)
        if (default != null) put("default", default)
    }

    private fun int(desc: String, min: Int, max: Int, default: Int): JSONObject = JSONObject().apply {
        put("type", "integer")
        put("description", desc)
        put("minimum", min)
        put("maximum", max)
        put("default", default)
    }

    private fun bool(desc: String, default: Boolean): JSONObject = JSONObject().apply {
        put("type", "boolean")
        put("description", desc)
        put("default", default)
    }

    val tools: List<ToolDef> = listOf(
        ToolDef(
            name = "loglens_status",
            title = "采集状态",
            description = "查看 LogLens 当前是否在采集、抓的是哪个应用、内存窗口里有多少行、" +
                "会话内崩溃几次。任何分析开始前先调这个，确认手上有没有数据、数据属于哪个进程。",
            schema = schema()
        ),
        ToolDef(
            name = "list_crashes",
            title = "崩溃清单",
            description = "列出内存里保留的崩溃，按签名（异常类名）分组，最近发生的在前。" +
                "返回每组的序号、签名、发生次数、最近时间、pid 和行数。" +
                "拿到序号后可以用 get_crash 取完整堆栈与前因。",
            schema = schema(
                "limit" to int("最多返回几组，默认 20", 1, 50, 20),
                "since" to str("只看最近这段时间内发生的，形如 30s / 10m / 2h / 1d，不填表示不限")
            )
        ),
        ToolDef(
            name = "get_crash",
            title = "崩溃详情",
            description = "取一次或多次崩溃的完整证据：崩溃头、完整堆栈、崩溃前 15 行前因、" +
                "崩溃后系统侧的收尸与 ANR 记录，已按 `Lnn |` 编号并标 `>>` 在崩溃头那一行。" +
                "参数二选一：signature 精确指定签名，或 index 用 list_crashes 里的序号。",
            schema = schema(
                "signature" to str("崩溃签名，例如 java.lang.IllegalStateException；与 index 二选一"),
                "index" to int("list_crashes 返回的序号，0 表示最近那次", 0, 49, 0)
            )
        ),
        ToolDef(
            name = "search_logs",
            title = "搜索日志",
            description = "用 Android Studio 风格的查询语法搜内存窗口里的日志，支持 " +
                "`tag:` `message:` `level:` `pid:` `package:` `is:crash` `age:10m` `-` 取反、`&` `|` 括号。" +
                "返回带 `Lnn |` 编号的行，编号与 App 界面上一致，可直接引用。",
            schema = schema(
                "query" to str("查询表达式，例如 `is:crash` 或 `tag:AndroidRuntime level:e`"),
                "limit" to int("最多返回几行，默认 100", 1, MAX_LINES_PER_CALL, 100),
                "offset" to int("跳过前几行，用于翻页，默认 0", 0, 100_000, 0),
                "redact" to bool("是否脱敏（token、手机号、路径等），默认开", true),
                required = listOf("query")
            )
        ),
        ToolDef(
            name = "get_context",
            title = "某行上下文",
            description = "给一个行 id（search_logs / get_crash 返回的 L 编号对应的 id），" +
                "返回它前后若干行，命中行前标 `>>`。用来追问「这一行之前发生了什么」。",
            schema = schema(
                "id" to int("目标行的 id（不是 L 编号前缀，是每行 `L` 后面那个数字）", 1, Int.MAX_VALUE, 0),
                "before" to int("往前取几行，默认 30", 0, 200, 30),
                "after" to int("往后取几行，默认 30", 0, 200, 30),
                "redact" to bool("是否脱敏，默认开", true),
                required = listOf("id")
            )
        )
    )

    fun definitionJson(): JSONArray = JSONArray().apply {
        tools.forEach { t ->
            put(JSONObject().apply {
                put("name", t.name)
                put("title", t.title)
                put("description", t.description)
                put("inputSchema", t.schema)
                // 只读工具：客户端据此决定要不要向用户征求确认，减少无谓弹窗
                put("annotations", JSONObject().apply {
                    put("readOnlyHint", true)
                    put("destructiveHint", false)
                    put("idempotentHint", true)
                    put("openWorldHint", false)
                })
            })
        }
    }

    fun has(name: String): Boolean = tools.any { it.name == name }

    // ── 调用分发 ─────────────────────────────────────────────

    fun call(name: String, args: JSONObject?): String {
        val a = args ?: JSONObject()
        return when (name) {
            "loglens_status" -> status()
            "list_crashes" -> listCrashes(a)
            "get_crash" -> getCrash(a)
            "search_logs" -> searchLogs(a)
            "get_context" -> getContext(a)
            else -> throw IllegalArgumentException("未知工具：$name")
        }
    }

    // ── loglens_status ───────────────────────────────────────

    private fun status(): String {
        val logs = AppGraph.logs
        val st = logs.statsSnapshot()
        val snap = logs.snapshot()
        val crashKept = logs.crashKept()
        val pool = logs.analysisPool()
        val episodes = CrashEpisodes.scan(crashKept)
        val sigs = episodes.map { it.sig }.distinct().size
        val state = CaptureController.state.value

        val o = JSONObject()
        o.put("capturing", state is CaptureController.State.Capturing)
        when (state) {
            is CaptureController.State.Capturing -> {
                o.put("target_package", state.target.packageName)
                o.put("target_label", state.target.label)
                o.put("target_uid", state.target.uid)
                o.put("mode", state.mode)
                o.put("paused", CaptureController.isPaused())
                o.put("elapsed_sec", (System.currentTimeMillis() - state.startedAt) / 1000)
            }
            is CaptureController.State.Preparing -> o.put("phase", "preparing")
            is CaptureController.State.Failed -> o.put("phase", "failed")
            else -> o.put("phase", "idle")
        }
        o.put("total_lines_read", st.total)
        o.put("session_crashes", st.crashes)
        o.put("memory_window_lines", snap.size)
        o.put("crash_rows_kept", crashKept.size)
        o.put("analysis_pool_lines", pool.size)
        o.put("distinct_crash_signatures", sigs)
        if (snap.isNotEmpty()) {
            o.put("window_oldest_time", snap.last().time)
            o.put("window_newest_time", snap.first().time)
        }
        o.put("redact_default", true)
        return o.toString(2)
    }

    // ── list_crashes ─────────────────────────────────────────

    private fun episodesNewestFirst(): List<CrashEpisode> =
        CrashEpisodes.scan(AppGraph.logs.crashKept()).sortedByDescending { it.from }

    private fun listCrashes(a: JSONObject): String {
        val limit = (a.optInt("limit", 20)).coerceIn(1, 50)
        val sinceMs = a.optString("since", "").trim().takeIf { it.isNotEmpty() }
            ?.let { parseAge(it) }
        val all = episodesNewestFirst()
        val filtered = if (sinceMs == null) all else all.filter { ep ->
            val t = LogTime.millisOf(ep.time) ?: return@filter true
            System.currentTimeMillis() - t <= sinceMs
        }
        if (filtered.isEmpty()) {
            return if (all.isEmpty()) {
                "内存里没有崩溃段。\n" +
                    "可能原因：① 还没开始采集；② 这个应用这次没崩；③ 崩溃发生在采集之前（历史日志不算会话崩溃）。\n" +
                    "建议：先调 loglens_status 确认 capturing 和 memory_window_lines。"
            } else {
                "最近没有符合 since=$sinceMs 的崩溃，但内存里共有 ${all.size} 组。去掉 since 再看。"
            }
        }
        val keep = filtered.take(limit)
        val sb = StringBuilder(256)
        sb.append("内存里共 ").append(all.size).append(" 组崩溃")
        if (filtered.size != all.size) sb.append("，其中最近匹配 ").append(filtered.size).append(" 组")
        if (keep.size < filtered.size) sb.append("，下面只列最近 ").append(keep.size).append(" 组")
        sb.append("：\n")
        keep.forEachIndexed { i, ep ->
            val sig = ep.sig.removePrefix("c|")
            sb.append("\n[").append(i).append("] ").append(sig)
                .append("  ×").append(ep.repeats)
                .append("  ·  ").append(ep.time)
                .append("  ·  pid ").append(ep.pid)
                .append("  ·  ").append(ep.kind).append("  ·  本体 ").append(ep.bodyLines).append(" 行\n")
            sb.append("    ").append(ep.title.take(300)).append('\n')
        }
        sb.append("\n用 get_crash({index:N}) 或 get_crash({signature:\"...\"}) 取完整堆栈与前因。")
        return sb.toString()
    }

    // ── get_crash ────────────────────────────────────────────

    private fun getCrash(a: JSONObject): String {
        val episodes = episodesNewestFirst()
        if (episodes.isEmpty()) return "内存里没有崩溃段，先看 loglens_status 确认是否在采集。"

        val sigArg = a.optString("signature", "").trim().takeIf { it.isNotEmpty() }
        val picked: CrashEpisode? = if (sigArg != null) {
            val norm = if (sigArg.startsWith("c|")) sigArg else "c|$sigArg"
            episodes.firstOrNull { it.sig == norm }
                ?: episodes.firstOrNull { it.sig.removePrefix("c|").equals(sigArg, ignoreCase = true) }
        } else {
            val idx = a.optInt("index", 0).coerceIn(0, episodes.lastIndex)
            episodes.getOrNull(idx)
        }
        if (picked == null) {
            val avail = episodes.map { it.sig.removePrefix("c|") }.distinct().take(15)
            return "找不到签名 `$sigArg`。内存里现有的签名：\n" + avail.joinToString("\n") { " - $it" }
        }

        // 用未被筛选过的完整证据池补前因：只扫崩溃行的话，崩溃前那几条 W/I 早就被筛没了
        val pool = AppGraph.logs.analysisPool().ifEmpty { AppGraph.logs.crashKept() }
        val seg = LogSegment.buildEpisodes(
            lines = pool,
            eps = listOf(picked),
            redactOn = true,
            dedupe = true,
            limit = 1,
            contextPool = pool
        )
        if (seg.lines.isEmpty()) return "这段崩溃在内存里已经没有可用行了，可能已被环形缓冲淘汰。"

        val sb = StringBuilder(seg.text.length + 256)
        sb.append("崩溃：").append(picked.sig.removePrefix("c|")).append('\n')
        sb.append("时间：").append(picked.time).append("  ·  pid ").append(picked.pid)
            .append("  ·  ").append(picked.kind).append("  ·  同签名共 ").append(picked.repeats).append(" 次\n")
        sb.append("说明：每行前面是 `Lnn` 编号，`>>` 标在崩溃头那一行；已脱敏。\n")
        sb.append("─".repeat(40)).append('\n')
        sb.append(seg.text)
        return sb.toString()
    }

    // ── search_logs ──────────────────────────────────────────

    private fun searchLogs(a: JSONObject): String {
        val raw = a.optString("query", "").trim()
        if (raw.isEmpty()) return "query 不能为空。用 `is:crash`、`tag:AndroidRuntime`、`level:e` 这类表达式。"

        val prog = QuerySyntax.parse(raw)
            ?: return "查询语法解析失败：`$raw`\n" +
                "支持的写法：tag: / message: / level: / pid: / package: / is:crash / age:10m，" +
                "取反用 - 前缀，与用 & 、或用 | 、可用括号。"

        val limit = a.optInt("limit", 100).coerceIn(1, MAX_LINES_PER_CALL)
        val offset = a.optInt("offset", 0).coerceAtLeast(0)
        val redactOn = a.optBoolean("redact", true)

        val env = QuerySyntax.Env(
            procNames = runCatching { AppGraph.procs.snapshot() }.getOrDefault(emptyMap()),
            nowMs = System.currentTimeMillis(),
            caseSensitive = false
        )
        // snapshot 是新→旧；过滤按时间正序更符合「从头往后看」的直觉
        val all = AppGraph.logs.snapshot().asReversed()
        if (all.isEmpty()) return "内存窗口是空的：还没开始采集，或者刚清空过缓冲。先调 loglens_status。"

        val hits = ArrayList<LogEntry>()
        for (e in all) {
            if (prog.eval(e, env)) hits.add(e)
        }
        if (hits.isEmpty()) {
            return "窗口内 ${all.size} 行里没有命中 `$raw`。\n" +
                "如果是刚崩溃完找不到，试试去掉限定词只留 `is:crash`，或先调 list_crashes 看崩溃段保留区。"
        }

        val page = hits.drop(offset).take(limit)
        if (page.isEmpty()) return "命中 ${hits.size} 行，但 offset=$offset 已经越过末尾。"

        val sb = StringBuilder(1024)
        sb.append("窗口内 ").append(all.size).append(" 行，命中 ").append(hits.size).append(" 行")
        sb.append("；本次返回第 ").append(offset + 1).append("–").append(offset + page.size).append(" 条")
        if (offset + page.size < hits.size) {
            sb.append("（未完，用 offset=").append(offset + page.size).append(" 继续）")
        }
        sb.append("：\n")

        var total = 0
        var cut = false
        for (e in page) {
            val line = if (redactOn) Redact.redact(format(e)) else format(e)
            val trimmed = if (line.length > MAX_LINE_CHARS) line.take(MAX_LINE_CHARS) + " …[截断]" else line
            sb.append("L").append(e.id).append(" | ").append(trimmed).append('\n')
            total += trimmed.length
            if (total > MAX_TOTAL_CHARS) {
                cut = true
                break
            }
        }
        if (cut) sb.append("…[本次输出已达体积上限，请缩小 limit 或加更严格的过滤条件]")
        sb.append("\n每行开头的 Lnn 是行 id，可直接用于 get_context({id:nn})。")
        return sb.toString()
    }

    // ── get_context ──────────────────────────────────────────

    private fun getContext(a: JSONObject): String {
        val id = a.optLong("id", 0L)
        if (id <= 0L) return "id 必须是 search_logs / get_crash 返回里某行的 id（Lnn 里的 nn）。"
        val before = a.optInt("before", 30).coerceIn(0, 200)
        val after = a.optInt("after", 30).coerceIn(0, 200)
        val redactOn = a.optBoolean("redact", true)

        val all = AppGraph.logs.snapshot().asReversed()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) {
            return "窗口里没有 id=$id 这一行。它可能已被环形缓冲挤掉（窗口只保留最近 ${all.size} 行）。\n" +
                "崩溃本体不会丢——它们单独留了一份，先用 list_crashes 看。"
        }
        val from = (idx - before).coerceAtLeast(0)
        val to = (idx + after).coerceAtMost(all.lastIndex)
        val sb = StringBuilder(512)
        sb.append("窗口内第 ").append(idx + 1).append("/").append(all.size).append(" 行，")
            .append("下面是 ").append(all[from].time).append(" → ").append(all[to].time)
            .append(" 的 ").append(to - from + 1).append(" 行，命中行前标 `>>`：\n")
        for (i in from..to) {
            val e = all[i]
            var line = if (redactOn) Redact.redact(format(e)) else format(e)
            if (line.length > MAX_LINE_CHARS) line = line.take(MAX_LINE_CHARS) + " …[截断]"
            sb.append(if (i == idx) ">> L" else "   L").append(e.id).append(" | ").append(line).append('\n')
        }
        return sb.toString()
    }

    // ── 工具函数 ─────────────────────────────────────────────

    /** 与界面列表、AI 弹窗完全相同的行格式，用户能用同一串文本在两处对着看 */
    private fun format(e: LogEntry): String = buildString {
        if (e.time.isNotEmpty()) append(e.time).append(' ')
        append(e.level.letter).append('/').append(e.tag)
        if (e.pid > 0) append('(').append(e.pid).append(')')
        append(": ").append(e.message)
    }

    private fun parseAge(raw: String): Long? {
        val v = raw.trim().lowercase()
        val unit = v.lastOrNull() ?: return null
        val num = v.dropLast(1).toDoubleOrNull() ?: return null
        val factor = when (unit) {
            's' -> 1_000L
            'm' -> 60_000L
            'h' -> 3_600_000L
            'd' -> 86_400_000L
            else -> return null
        }
        return (num * factor).toLong()
    }
}
