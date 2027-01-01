package dev.loglens.data

/**
 * Android Studio 风格的 key-value 查询语法。
 *
 * 支持：
 *   tag:  message:  line:  package:  process:  pid:  tid:
 *   tag~: （正则）  tag=: （整字段相等）  level:  is:  age:
 *   -前缀取反   &  |  括号   "带空格的短语"
 *
 * 之所以自己写解析器而不是套一层正则：这类查询会被逐行调用几万次，
 * 解析一次成树，之后每行只走布尔运算，代价可控。
 */
object QuerySyntax {

    /**
     * `is:` 认的全部取值。写在这里是为了让 parse 阶段就能拒绝未知取值——
     * 原来未知取值落到逐行 `else -> false`，于是「不支持这个取值」和
     * 「本来一条都没有」长得一模一样。
     */
    /**
     * 「看起来像过滤项」的前缀。这些 key 一旦出现在查询里而本工具没实现，
     * 必须报错，不能当普通文本搜——否则 0 命中会被读成「确实没有这样的行」。
     * `http` / `https` 这类常见文本前缀刻意不列进来。
     */
    private val LOOKS_LIKE_KEY = setOf(
        "time", "tid", "thread", "uid", "msg", "file", "before", "after",
        "since", "until", "proc", "process", "code", "query", "keyword", "text"
    )

    val IS_VALUES: List<String> = listOf(
        "crash", "fatal", "native", "java", "anr", "stacktrace", "stack",
        "firebase", "raw", "v", "d", "i", "w", "e", "verbose", "debug", "info", "warn", "error"
    )


    class ParseException(message: String) : Exception(message)

    /** 求值环境。进程名表可能为空（未授权/ps 失败），此时 package:/process: 退化成匹配不到。 */
    class Env(
        val procNames: Map<Int, String> = emptyMap(),
        val nowMs: Long = System.currentTimeMillis(),
        /**
         * uid→包名 反查表。自授权通道下 ps 看不见别人的进程（procNames 里几乎没有目标），
         * 但日志行自带 uid，于是 `package:` 可以按 uid 命中。只在查询里点名的包名上现查。
         */
        val uidToPkg: Map<Int, String> = emptyMap(),
        /**
         * 是否区分大小写。默认 false（和 Android Studio 的查询一致）；
         * 界面上的「区分大小写」开关会把它传进来，字面量匹配才真的区分大小写。
         */
        val caseSensitive: Boolean = false
    ) {
        /** 换成另一套大小写策略，进程表/时钟不变 */
        fun withCase(sensitive: Boolean): Env =
            if (sensitive == caseSensitive) this
            else Env(procNames = procNames, uidToPkg = uidToPkg, caseSensitive = sensitive)
    }

    fun interface Node {
        fun eval(entry: LogEntry, env: Env): Boolean
    }

    /** 解析结果：语法树 + 需要高亮的字面量 */
    class Program(
        val root: Node,
        val highlightTerms: List<String>,
        val usesAge: Boolean = false
    ) {
        fun eval(entry: LogEntry, env: Env): Boolean = root.eval(entry, env)
    }

    fun parse(raw: String): Program? {
        val tokens = tokenize(raw) ?: return null
        if (tokens.isEmpty()) return null
        val parser = Parser(tokens)
        val root = runCatching { parser.parseExpr() }.getOrNull() ?: return null
        if (!parser.atEnd()) return null
        return Program(root, parser.highlights.distinct().filter { it.isNotBlank() }, parser.sawAge)
    }

    /**
     * 和 [parse] 同义，但把「为什么解析不了」用 [ParseException] 抛出来。
     *
     * [parse] 为了界面上的容错把异常吞成 null，MCP 侧却必须把原因说清：
     * `regex:abc.*def` 被悄悄当普通文本查、回一句「没有命中」，和「真的没有数据」
     * 长得一模一样，调用方分不清是语法不对还是没日志。
     */
    fun parseOrThrow(raw: String): Program {
        val tokens = tokenize(raw) ?: throw ParseException("引号没有配对：$raw")
        if (tokens.isEmpty()) throw ParseException("查询是空的")
        val parser = Parser(tokens)
        val root = parser.parseExpr()
        if (!parser.atEnd()) {
            throw ParseException("`$raw` 末尾多了括号或运算符，括号要成对")
        }
        return Program(root, parser.highlights.distinct().filter { it.isNotBlank() }, parser.sawAge)
    }

    // ── 词法 ──────────────────────────────────────────────
    private sealed interface Tok {
        data class Word(val text: String) : Tok
        data object And : Tok
        data object Or : Tok
        data object LParen : Tok
        data object RParen : Tok
        data object Not : Tok
    }

    private fun tokenize(raw: String): List<Tok>? {
        val out = ArrayList<Tok>(8)
        val sb = StringBuilder()
        var i = 0
        var quoted = false
        var rgxDepth = 0

        fun flush() {
            if (sb.isNotEmpty()) {
                out.add(Tok.Word(sb.toString()))
                sb.setLength(0)
            }
            rgxDepth = 0
        }

        while (i < raw.length) {
            val c = raw[i]
            // 正则字段（tag~: / message~: / line~:）的值里括号、| 都是正则自己的语法。
            // 原来一律按分组符切，真机实测 `tag~:wm_(x|y)` 的结果与 `tag~:wm_` 一模一样
            // （括号里的内容被当成独立分组丢掉），`tag~:(?i)wm_` 直接报「后面缺少值」。
            val w = sb.toString()
            val inRegexField = rgxDepth > 0 ||
                w.startsWith("tag~:") || w.startsWith("message~:") || w.startsWith("line~:")
            if (!quoted && inRegexField && (c == '(' || c == ')' || c == '&' || c == '|')) {
                when (c) {
                    '(' -> {
                        sb.append('(')
                        rgxDepth++
                    }
                    ')' -> if (rgxDepth > 0) {
                        sb.append(')')
                        rgxDepth--
                    } else {
                        flush(); out.add(Tok.RParen)
                    }
                    '&' -> if (rgxDepth > 0) sb.append('&') else {
                        flush(); out.add(Tok.And)
                    }
                    else -> if (rgxDepth > 0) sb.append('|') else {
                        flush(); out.add(Tok.Or)
                    }
                }
                i++
                continue
            }
            when {
                c == '"' -> {
                    quoted = !quoted
                    i++
                }
                quoted -> {
                    sb.append(c)
                    i++
                }
                c.isWhitespace() -> {
                    flush()
                    i++
                }
                c == '&' -> {
                    flush(); out.add(Tok.And); i++
                }
                c == '|' -> {
                    flush(); out.add(Tok.Or); i++
                }
                c == '(' -> {
                    flush(); out.add(Tok.LParen); i++
                }
                c == ')' -> {
                    flush(); out.add(Tok.RParen); i++
                }
                // 词首的 - 视作取反；词中的 - 属于内容（如 tag:xxx-yyy）
                c == '-' && sb.isEmpty() -> {
                    out.add(Tok.Not); i++
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        if (quoted) return null
        flush()
        return out
    }

    // ── 语法 ──────────────────────────────────────────────
    private class Parser(private val tokens: List<Tok>) {
        private var pos = 0
        val highlights = ArrayList<String>(4)
        var sawAge = false
            private set

        fun atEnd(): Boolean = pos >= tokens.size

        fun parseExpr(): Node = parseOr()

        private fun parseOr(): Node {
            var left = parseAnd()
            while (true) {
                val t = tokens.getOrNull(pos)
                if (t is Tok.Or) {
                    pos++
                    val right = parseAnd()
                    val l = left
                    left = Node { e, env -> l.eval(e, env) || right.eval(e, env) }
                } else {
                    return left
                }
            }
        }

        private fun parseAnd(): Node {
            var left = parseUnary()
            while (true) {
                val t = tokens.getOrNull(pos)
                if (t is Tok.And) {
                    pos++
                    val right = parseUnary()
                    val l = left
                    left = Node { e, env -> l.eval(e, env) && right.eval(e, env) }
                } else if (t is Tok.Word || t is Tok.LParen || t is Tok.Not) {
                    // 相邻词默认按 AND 处理，和 Android Studio 一致
                    val right = parseUnary()
                    val l = left
                    left = Node { e, env -> l.eval(e, env) && right.eval(e, env) }
                } else {
                    return left
                }
            }
        }

        /** 上一个 token 的原文，用来把「表达式不完整」说成具体停在哪 */
        private fun prevText(): String = tokens.getOrNull(pos - 1)?.let { describe(it) } ?: "开头"

        private fun describe(t: Tok): String = when (t) {
            is Tok.Word -> "`${t.text}`"
            is Tok.Not -> "`-`"
            is Tok.LParen -> "`(`"
            is Tok.RParen -> "`)`"
            is Tok.And -> "`&`"
            is Tok.Or -> "`|`"
        }

        private fun parseUnary(): Node {
            val t = tokens.getOrNull(pos)
                ?: throw ParseException("表达式不完整：结尾停在「${prevText()}」，这里还缺一个条件（例如在 & 后面补上 tag:xxx 或 level:e）")
            return when (t) {
                is Tok.Not -> {
                    pos++
                    val inner = parseUnary()
                    Node { e, env -> !inner.eval(e, env) }
                }
                is Tok.LParen -> {
                    pos++
                    val inner = parseOr()
                    if (tokens.getOrNull(pos) !is Tok.RParen) {
                        val at = tokens.getOrNull(pos)?.let { describe(it) } ?: "末尾"
                        throw ParseException("括号未闭合：左括号后面已经读到 $at，但再往下找不到配对的 )")
                    }
                    pos++
                    inner
                }
                is Tok.Word -> {
                    pos++
                    atom(t.text)
                }
                else -> throw ParseException("意外的符号：${describe(t)} 不能出现在这里")
            }
        }

        private fun atom(word: String): Node {
            val idx = word.indexOf(':')
            if (idx <= 0) {
                // 裸词：全文（消息 / tag / 时间）子串匹配
                highlights.add(word)
                return Node { e, env ->
                    val ic = !env.caseSensitive
                    e.message.contains(word, ic) ||
                        e.tag.contains(word, ic) ||
                        e.time.contains(word, ic)
                }
            }
            var key = word.substring(0, idx).lowercase()
            val value = word.substring(idx + 1)
            if (value.isEmpty()) throw ParseException("「$key:」后面缺少值，例如 ${key}:xxx")

            var mode = Mode.CONTAINS
            if (key.endsWith("~")) {
                mode = Mode.REGEX
                key = key.dropLast(1)
            } else if (key.endsWith("=")) {
                mode = Mode.EQUALS
                key = key.dropLast(1)
            }

            when (key) {
                "tag" -> {
                    if (mode == Mode.CONTAINS) highlights.add(value)
                    val re = if (mode == Mode.REGEX) compileOrThrow(value) else null
                    return Node { e, env -> matchField(e.tag, value, mode, re, env.caseSensitive) }
                }
                "message", "msg" -> {
                    if (mode == Mode.CONTAINS) highlights.add(value)
                    val re = if (mode == Mode.REGEX) compileOrThrow(value) else null
                    return Node { e, env -> matchField(e.message, value, mode, re, env.caseSensitive) }
                }
                "line" -> {
                    val re = compileOrThrow(value)
                    return Node { e, _ -> re.containsMatchIn(e.message) }
                }
                "package", "pkg", "app" -> {
                    // 正则必须在解析期编译：放进 eval 会逐行编译，且非法正则会以未捕获异常
                    // 从过滤循环里抛到 Compose，直接崩界面
                    val re = if (mode == Mode.REGEX) compileOrThrow(value) else null
                    return Node { e, env ->
                        // 先按 pid 查进程表；查不到（自授权通道下别人一律查不到）再按行自带 uid 反查。
                        // 两处都查不到才是真的没法判断，不能直接判 false —— 那就是假否定。
                        val name = env.procNames[e.pid]
                            ?: (if (e.uid > 0) env.uidToPkg[e.uid] else null)
                            ?: return@Node false
                        matchField(name, value, mode, re, env.caseSensitive)
                    }
                }
                "process", "proc" -> {
                    val re = if (mode == Mode.REGEX) compileOrThrow(value) else null
                    return Node { e, env ->
                        val name = env.procNames[e.pid] ?: return@Node false
                        matchField(name, value, mode, re, env.caseSensitive)
                    }
                }
                "pid" -> {
                    val set = splitInts(value)
                        ?: throw ParseException("pid 需要数字：收到 `$value`（多个用逗号，例如 pid:123,456）")
                    return Node { e, _ -> e.pid in set }
                }
                "tid" -> {
                    val set = splitInts(value)
                        ?: throw ParseException("tid 需要数字：收到 `$value`（多个用逗号，例如 tid:123,456）")
                    return Node { e, _ -> e.tid in set }
                }
                "level", "lvl" -> {
                    val p = levelPriority(value)
                        ?: throw ParseException("未知级别：收到 `$value`。可用 v/d/i/w/e，或 verbose/debug/info/warn/error")
                    // RAW 的 priority 是 -1，用 >= 会恒真；raw 必须按等值匹配
                    if (value.equals("raw", true)) {
                        return Node { e, _ -> e.level == LogLevel.RAW }
                    }
                    return Node { e, _ -> e.level.priority >= p }
                }
                "is" -> {
                    val v = value.lowercase()
                    // `is:` 的取值必须先在**解析期**校验。
                    // 实测 is:banana / is:native / is:anr 全部返回「没有命中」——
                    // 原因是判定分支里只有 crash / stacktrace / firebase / raw，
                    // 其它值一律落到 `else -> false`，于是「不支持这个取值」和
                    // 「本来一条都没有」长得一模一样。native / anr 是真崩溃也答成 0，属于假否定。
                    if (v !in IS_VALUES) {
                        throw ParseException(
                            "is: 不支持「$v」。可选：${IS_VALUES.joinToString(" / ")}。"
                        )
                    }
                    val lvl = levelPriority(v)
                    return Node { e, _ ->
                        when (v) {
                            "crash", "fatal" -> e.isCrash || e.level == LogLevel.FATAL
                            // isContinuation 的判据是「RAW 续行」，而 logcat 里大量 RAW 行
                            // 是 `·/tag: ` 这种**空消息**（thermal-service 一路都是）。
                            // 只按 isContinuation 算，is:stacktrace 实测命中 638 行、打开全是空行，
                            // 等于把「没有堆栈」答成「有 638 行堆栈」。空消息一律不算堆栈。
                            "stacktrace", "stack" -> e.message.isNotBlank() && (
                                e.message.startsWith("at ") ||
                                    e.message.startsWith("Caused by") ||
                                    e.message.startsWith("... ") ||
                                    (e.isContinuation &&
                                        (e.message.startsWith("\t") || e.message.startsWith("    ")))
                                )
                            // native 崩溃的行在 logcat 里没有统一 tag：F/libc 是
                            // 「Fatal signal N」，F/DEBUG 是「*** *** ***」和「signal N (SIGxxx)」，
                            // tombstone 里还有 backtrace 帧与 Abort message。只认这几类形态。
                            "native" -> {
                                val m = e.message
                                (e.tag == "libc" && m.contains("Fatal signal")) ||
                                    m.startsWith("*** *** ***") ||
                                    m.contains("signal 11 (SIG") || m.contains("signal 6 (SIG") ||
                                    m.contains("signal 4 (SIG") || m.contains("signal 7 (SIG") ||
                                    m.contains("signal 8 (SIG") || m.contains("signal 5 (SIG") ||
                                    m.startsWith("#") && m.contains(" pc ") ||
                                    m.contains("backtrace:") || m.contains("Abort message")
                            }
                            "java" -> e.tag == "AndroidRuntime" &&
                                (e.message.startsWith("FATAL EXCEPTION") ||
                                    e.message.startsWith("Process:") ||
                                    e.message.startsWith("android.") ||
                                    e.message.startsWith("java.") ||
                                    e.message.startsWith("Caused by"))
                            "anr" -> e.message.contains("ANR in") || e.message.contains("am_anr") ||
                                e.isCrash && e.message.contains("ANR")
                            "firebase" -> e.tag.startsWith("Firebase")
                            "raw" -> e.level == LogLevel.RAW
                            else -> if (lvl != null) e.level.priority >= lvl else false
                        }
                    }
                }
                "age" -> {
                    val ms = parseAge(value)
                        ?: throw ParseException("age 需要形如 30s/5m/2h/1d：收到 `$value`")
                    sawAge = true
                    return Node { e, env ->
                        val t = LogTime.millisOf(e.time) ?: return@Node false
                        env.nowMs - t <= ms
                    }
                }
                "name" -> return Node { _, _ -> true } // 预设名由 UI 层处理，这里不拦
                else -> {
                    // `regex:` / `pattern:` 这类前缀是别的工具的写法，这里既没有实现
                    // 也没有那么多 key 可认。原来一律当普通文本查，于是 `regex:abc.*def`
                    // 得到的是「没有命中」——和「本来就一条都没有」长得一模一样，
                    // 调用方分不清是没数据还是语法不对。宁可报错。
                    val lower = word.lowercase()
                    // 只在「冒号前是一段 ASCII 标识符」时才可能被当成 key，`
                    // http://host` 这类普通文本不受影响（http 不在名单里）。
                    val key = if (lower.contains(':')) lower.substringBefore(':') else ""
                    if (lower.startsWith("regex:") || lower.startsWith("pattern:") ||
                        lower.startsWith("re:")
                    ) {
                        throw ParseException(
                            "不支持 $word —— 本工具的查询没有正则前缀。" +
                                "tag~:xxx 可以按正则匹配 tag；要匹配消息内容请用 message: 或直接写关键词。"
                        )
                    }
                    // 认得出是 key、但本工具没实现的（time: / tid: / uid: / since: …），
                    // 原来当普通文本查，于是在 message/tag 里找「time:08:09」这个字面串，
                    // 稳定 0 命中——调用方读到的却是「这个条件一条都不成立」，
                    // 完全看不出是自己写了个不存在的过滤项。宁可报错。
                    if (key in LOOKS_LIKE_KEY) {
                        // 这里只给短句，不给完整支持列表。
                        // 实测 MCP 输出是这样的两段：
                        //   ① 不支持 `time:` 这个过滤项。本工具认的是：tag: / tag~: …（20 个 is: 值）
                        //   ② 支持的写法：tag: / tag~: …（同样 20 个 is: 值）
                        // 同一个列表出现两遍，一百多字里有八成是重复，真正的信息量只有一句。
                        // 完整写法由 McpTools 的 catch 尾巴统一给一次。
                        throw ParseException(
                            "不支持 `$key:` 这个过滤项。要按时间筛请用 get_context 或 list_crashes。"
                        )
                    }
                    // 不认识的 key 当普通文本查，避免用户写习惯性前缀就整页空白
                    highlights.add(word)
                    return Node { e, env ->
                        e.message.contains(word, !env.caseSensitive) ||
                            e.tag.contains(word, !env.caseSensitive)
                    }
                }
            }
        }

        private fun compileOrThrow(src: String): Regex =
            runCatching { Regex(src, RegexOption.IGNORE_CASE) }
                .getOrElse { throw ParseException("正则写法有误：$src") }
    }

    private enum class Mode { CONTAINS, EQUALS, REGEX }

    private fun matchField(field: String, value: String, mode: Mode, re: Regex?, caseSensitive: Boolean): Boolean =
        when (mode) {
            Mode.CONTAINS -> field.contains(value, ignoreCase = !caseSensitive)
            Mode.EQUALS -> field.equals(value, ignoreCase = !caseSensitive)
            Mode.REGEX -> re?.containsMatchIn(field) == true
        }

    private fun splitInts(raw: String): Set<Int>? {
        val parts = raw.split(',', '，', '|', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val out = HashSet<Int>(parts.size)
        for (p in parts) out.add(p.toIntOrNull() ?: return null)
        return out
    }

    fun levelPriority(raw: String): Int? = when (raw.lowercase()) {
        "v", "verbose" -> LogLevel.VERBOSE.priority
        "d", "debug" -> LogLevel.DEBUG.priority
        "i", "info" -> LogLevel.INFO.priority
        "w", "warn", "warning" -> LogLevel.WARN.priority
        "e", "error" -> LogLevel.ERROR.priority
        "f", "fatal", "a", "assert" -> LogLevel.FATAL.priority
        "raw" -> LogLevel.RAW.priority
        else -> null
    }

    private fun parseAge(raw: String): Long? {
        val v = raw.trim().lowercase()
        if (v.isEmpty()) return null
        val unit = v.last()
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

/**
 * logcat 的时间只有「月-日 时:分:秒.毫秒」，没有年份，也没有时区。
 * 这里按本机当前年份补全，够用：没人会拿它做跨年日志的时间轴。
 */
object LogTime {

    // 年份可选：本 App 给 logcat 行补过年份（跨年日志会带 yyyy-），手工整理的日志也可能带；
    // 不解析年份会把去年 12 月的日志当成今年 12 月（age: 会把未来时间判成「刚刚」）
    private val full = Regex("""(?:(\d{4})-)?(\d{2})-(\d{2})\s+(\d{2}):(\d{2}):(\d{2})\.(\d{1,3})""")
    private val short = Regex("""(\d{2}):(\d{2}):(\d{2})\.(\d{1,3})""")

    fun millisOf(time: String): Long? {
        if (time.isBlank()) return null
        full.find(time)?.let { m ->
            val year = m.groupValues[1].toIntOrNull() ?: java.util.Calendar.getInstance()
                .get(java.util.Calendar.YEAR)
            val month = m.groupValues[2].toIntOrNull() ?: return null
            val day = m.groupValues[3].toIntOrNull() ?: return null
            val cal = java.util.Calendar.getInstance().apply { clear() }
            cal.set(
                year,
                month - 1,
                day,
                m.groupValues[4].toInt(),
                m.groupValues[5].toInt(),
                m.groupValues[6].toInt()
            )
            cal.set(java.util.Calendar.MILLISECOND, m.groupValues[7].padEnd(3, '0').toInt())
            return cal.timeInMillis
        }
        short.find(time)?.let { m ->
            val cal = java.util.Calendar.getInstance()
            cal.set(java.util.Calendar.HOUR_OF_DAY, m.groupValues[1].toInt())
            cal.set(java.util.Calendar.MINUTE, m.groupValues[2].toInt())
            cal.set(java.util.Calendar.SECOND, m.groupValues[3].toInt())
            cal.set(java.util.Calendar.MILLISECOND, m.groupValues[4].padEnd(3, '0').toInt())
            // 只有时分秒（没有日期）的行，Calendar 取的是「今天」。跨过零点以后，
            // 昨天的 23:24:39 会被算成今天 23:24:39（未来 20 多个小时），
            // age: 这类过滤器于是把它当「刚刚」——loglens_status 里出现缺日期的
            // window_oldest_time 就是这么来的。超前 10 分钟以上就退回前一天。
            val ms = cal.timeInMillis
            return if (ms > System.currentTimeMillis() + 600_000L) ms - 86_400_000L else ms
        }
        return null
    }
}

