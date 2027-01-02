package dev.loglens.mcp

import android.content.Context
import dev.loglens.BuildConfig
import dev.loglens.capture.CaptureController
import dev.loglens.data.AppGraph
import dev.loglens.data.AppRepository
import dev.loglens.data.CrashEpisode
import dev.loglens.data.CrashEpisodes
import dev.loglens.data.LogBuffer
import dev.loglens.data.LogEntry
import dev.loglens.data.LogHistory
import dev.loglens.data.LogSegment
import dev.loglens.data.LogTime
import dev.loglens.data.QuerySyntax
import dev.loglens.data.Redact
import dev.loglens.diag.DiagRepo
import dev.loglens.diag.ResourceRepo
import dev.loglens.diag.SelfLog
import dev.loglens.logcat.LogcatEngine
import dev.loglens.service.CaptureService
import dev.loglens.shizuku.ShellRunner
import dev.loglens.data.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * MCP 工具层：把 App 里已有的能力映射成对 AI 可用的工具，分两组。
 *
 * **读（只读，随便调）**：状态、崩溃清单、崩溃详情、搜日志、取上下文、应用档案、
 * 137 时间轴、binder 聚类、资源分析。这些不改任何状态，最坏情况是「日志被看」。
 *
 * **控（写，会被客户端要求确认）**：列应用、开始采集、暂停/继续、停止、重新检测通道。
 * 之所以给 AI 这个权力，是因为它连上来最常见的一句话是「没在采集，你先开一下」——
 * 只能读的接入在这种情况下等于哑巴。每条都标了 `destructiveHint`，客户端会自己弹确认。
 *
 * 刻意**仍然不给**的三件：清空缓冲、换 token、改端口。前一个不可逆、直接丢证据；
 * 后两个会把 AI 自己的连接掐断，属于自己拆自己台。要做这些只能人在手机上点。
 *
 * 口径统一：**不给 AI 新口径，只给它界面上已经有的那套**。
 * - 行编号沿用 `L12 | ` 前缀，和用户手机屏幕上看到的一致，AI 说「L12」用户能直接找到那一行
 * - 崩溃按签名分组，和「崩溃统计」面板同一套 [CrashEpisodes.signatureOf]
 * - 搜索直接跑用户天天用的 [QuerySyntax]，`is:crash`、`tag:`、`age:` 一个字都不用改
 * - 脱敏走同一个 [Redact]，AI 看到的和发到公网模型里的是同一份
 * - 诊断类直接调 [DiagRepo] / [ResourceRepo]，和「深度诊断」「资源分析」页面同一份输出
 */
object McpTools {

    /** 参数不合法：这类错误走 JSON-RPC -32602，不走 isError（规范 Tools §Error Handling） */
    class BadArgs(message: String) : IllegalArgumentException(message)

    /** 单次返回的硬上限：MCP 响应过大会把客户端整段丢弃，不如自己截断并明说 */
    private const val MAX_LINES_PER_CALL = 200
    private const val MAX_LINE_CHARS = 2000
    private const val MAX_TOTAL_CHARS = 900_000

    /**
     * 诊断类工具要跑 dumpsys / pm，单条几十毫秒到几秒。
     *
     * 两道闸：① 全局单飞锁，同时只允许一个诊断在跑（多个 dumpsys 并发会把 shell 通道拖死，
     * 也会让手机真的变卡）；② 拿不到锁立刻返回「忙」，而不是把连接线程挂在这儿等。
     */
    private val diagLock = ReentrantLock()

    /** 由 [McpServer.start] 注入。控制类与诊断类工具都要它；纯读工具不需要 */
    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        // pid → 包名表至少要有本应用这一条：自授权通道下 ps 只列得出自己，
        // 表空着会让 `package:` / `process:` 恒为 false（实测 package:dev.loglens 0 命中，
        // 而同一时刻 pid:20994 有 4 行）。
        runCatching {
            AppGraph.procs.bindSelf(android.os.Process.myPid(), context.packageName)
        }
    }

    private fun ctx(): Context = appContext
        ?: throw IllegalStateException("MCP 服务未绑定 Context，无法执行控制类操作")

    data class ToolDef(
        val name: String,
        val title: String,
        val description: String,
        val schema: JSONObject,
        /** 分组，UI 上按这个分栏：读日志 / 诊断 / 控制 */
        val group: String = "读日志",
        /** 只读：客户端据此决定不用向用户征求确认 */
        val readOnly: Boolean = true,
        /** 会破坏现场（停止采集、开始新会话覆盖当前窗口） */
        val destructive: Boolean = false,
        val idempotent: Boolean = true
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
                "since" to str("只看这段时间内发生的：相对时长 30s / 10m / 2h / 1d，或绝对时间 2026-12-31 00:00:00；不填表示不限")
            )
        ),
        ToolDef(
            name = "get_crash",
            title = "崩溃详情",
            description = "取一次或多次崩溃的完整证据：崩溃头、完整堆栈、崩溃前 15 行前因、" +
                "崩溃后系统侧的收尸与 ANR 记录，已按 `Lnn |` 编号并标 `>>` 在崩溃头那一行。" +
                "参数二选一：signature 精确指定签名，或 index 用 list_crashes 里的序号。",
            schema = schema(
                "signature" to str("崩溃签名，例如 java.lang.IllegalStateException；与 index/time 三选一"),
                "time" to str("崩溃发生时间，直接抄 list_crashes 里那行的时间戳，可以只给到秒（如 12-30 15:10:33）"),
                "index" to int("list_crashes 返回的序号，0 表示最近那次；注意序号会随新崩溃滚入而变化，跨调用优先用 time", 0, 49, 0)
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
                "limit" to int("最多返回几行，默认 50", 1, MAX_LINES_PER_CALL, 50),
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
        ),

        // ── 控制组：写操作，客户端会向用户征求确认 ─────────────

        ToolDef(
            name = "list_apps",
            title = "列已安装应用",
            description = "列出手机上的应用（包名 / 名称 / uid），用来给 start_capture 挑目标包。" +
                "包名不确定时先搜它，别凭猜测拼包名——拼错了 start_capture 会直接报找不到。",
            schema = schema(
                "query" to str("按包名或应用名过滤，不区分大小写，例如 快手 / kuaishou；不填则列全部"),
                "limit" to int("最多返回几个，默认 40", 1, 200, 40),
                "include_system" to bool("是否把系统应用也算进来，默认不含", false)
            ),
            // 纯查询，不改任何东西；放在控制流程里只是因为它是 start_capture 的前置步骤
            group = "读日志"
        ),
        ToolDef(
            name = "start_capture",
            title = "开始采集",
            description = "对指定包开始一次新的 logcat 采集。会新开一个会话：当前内存窗口被替换，" +
                "上一个应用还没导出的日志就没了，所以调用前先 loglens_status + list_crashes 确认现有数据不需要了。" +
                "不填的可选项沿用用户在 App 设置里的值。返回实际生效的参数。",
            schema = schema(
                "package" to str("目标应用包名，例如 com.smile.gifmaker；先用 list_apps 查准"),
                "global_mode" to bool("整机模式：不按 uid/pid 过滤，连系统层一起抓，用来分辨问题在应用层还是系统层；不传则沿用 App 里的设置", false),
                "save_to_file" to bool("是否同时追加落盘到本地 .log；不传则沿用 App 里的设置", false),
                "buffers" to str("缓冲区，逗号分隔，可选 main,system,crash,events,kernel,radio；默认 main,system,crash"),
                required = listOf("package")
            ),
            group = "控制",
            readOnly = false,
            destructive = true,
            idempotent = false
        ),
        ToolDef(
            name = "control_capture",
            title = "暂停 / 继续 / 停止",
            description = "控制正在进行的采集。pause 只是停止喂新行、不清窗口，resume 接着抓；" +
                "stop 结束会话并撤掉通知，之后就只剩内存里已有的行可以读。" +
                "已经处于目标状态时直接返回当前状态，不报错。",
            schema = schema(
                "action" to str("pause / resume / stop 三选一"),
                required = listOf("action")
            ),
            group = "控制",
            readOnly = false,
            destructive = true,
            idempotent = true
        ),
        ToolDef(
            name = "recheck_channel",
            title = "重新检测通道",
            description = "清掉通道探测缓存后重新探一遍 Shizuku / root / 自授权状态。" +
                "用于用户在面具里刚点了「允许」之后——不重启 App 也能立刻知道采集走哪条通道。" +
                "只清探测缓存，不清日志、不改设置、不启停采集。",
            schema = schema(),
            group = "控制",
            // 只丢探测缓存、不改变任何用户可见状态，按 MCP 语义属于只读；
            // 标成非只读会让客户端每次都弹确认框，等于把「查一下通道」变成一次授权动作。
            readOnly = true
        ),

        // ── 诊断组：读 dumpsys，耗时长，全局单飞 ────────────────

        ToolDef(
            name = "app_profile",
            title = "应用档案",
            description = "一个包的家底：版本、安装时间、codePath、dataDir、是否 debuggable、targetSdk、uid，" +
                "当前活着的进程与启动时间，以及最近的进程退出记录（含 137 强杀）。" +
                "判断「是不是被系统杀了」「装的是哪个版本」先看这个。这一步要跑 pm / dumpsys，秒级。",
            schema = schema(
                "package" to str("目标包名；不填则用当前正在采集的那个应用"),
                "exit_limit" to int("返回最近几条退出记录，默认 15", 1, 60, 15)
            ),
            group = "诊断"
        ),
        ToolDef(
            name = "timeline",
            title = "137 时间轴",
            description = "把 events 日志里这个包的启动、终止、异常退出按时间排成一条轴，" +
                "每条带时间、事件标签和原文。用来回答「它几点被杀的」「崩溃前后进程动过几次」。",
            schema = schema(
                "package" to str("目标包名；不填则用当前正在采集的那个应用"),
                "limit" to int("最多返回几条，默认 60", 1, 300, 60)
            ),
            group = "诊断"
        ),
        ToolDef(
            name = "binder_stats",
            title = "binder 聚类",
            description = "把 dumpsys 里的 binder 调用按 tag 聚成计数排行，看谁在狂刷 IPC。" +
                "ANR、卡顿、TransactionTooLarge 一类问题常在这里露头。耗时较长，秒级到十几秒。",
            schema = schema(
                "limit" to int("最多返回几组，默认 20", 1, 50, 20)
            ),
            group = "诊断"
        ),
        ToolDef(
            name = "resource_report",
            title = "资源分析",
            description = "日志里看不出来的耗电与占内存：唤醒锁、Alarm、内存、电池、Doze 白名单，" +
                "每一项只在命中目标包名/uid 时才下结论，拿不到就直说拿不到。" +
                "全部走 dumpsys，shell 身份就够，不需要 root。这是最慢的一个，可能十几秒。",
            schema = schema(
                "package" to str("目标包名；不填则用当前正在采集的那个应用")
            ),
            group = "诊断"
        )
    )

    fun definitionJson(): JSONArray = JSONArray().apply {
        tools.forEach { t ->
            put(JSONObject().apply {
                put("name", t.name)
                put("title", t.title)
                put("description", t.description)
                put("inputSchema", t.schema)
                // 注解要按工具各自的实际性质写：全标只读会让客户端对「停止采集」也不弹确认，
                // 全标可破坏又会让每次查日志都多一次无谓确认
                put("annotations", JSONObject().apply {
                    put("readOnlyHint", t.readOnly)
                    put("destructiveHint", t.destructive)
                    put("idempotentHint", t.idempotent)
                    put("openWorldHint", false)
                })
            })
        }
    }

    fun has(name: String): Boolean = tools.any { it.name == name }

    // ── 调用分发 ─────────────────────────────────────────────

    fun call(name: String, args: JSONObject?): String {
        val a = args ?: JSONObject()
        val def = tools.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("未知工具：$name")
        // schema 里写了 additionalProperties=false，但服务端从来不校验：调用方把
        // `limit` 写成 `limt`、把 `package` 写成 `packge` 时，参数被静默丢掉，
        // 工具照默认值跑完还回一段像模像样的结果——比报错坏得多。
        // 必填参数按 schema 的 required 逐个核对。
        // 原来只在工具内部各自取参数：search_logs 不给 query 会当成空查询扫一遍全量，
        // 回一段像模像样的结果——规范把「参数不合法」列为必须由服务端挡住的输入，
        // 静默跑默认值是这里最坏的一种处理。
        requireArgs(def, a)
        val argNote = argNoteOf(def, a)
        // 界面上要看得见 AI 在干什么：先把这一步挂到看板上再干活。
        // 包名取参数里的 package，没传就落到当前采集目标——和工具本身的语义一致。
        val uiPkg = runCatching {
            strArg(a, "package", "").trim().ifBlank { currentTarget()?.packageName.orEmpty() }
        }.getOrDefault("")
        val uiArgs = argsDigest(a)
        AiActivity.begin(name, uiPkg, uiArgs)
        val out = try {
            when (name) {
                "loglens_status" -> status()
                "list_crashes" -> listCrashes(a)
                "get_crash" -> getCrash(a)
                "search_logs" -> searchLogs(a)
                "get_context" -> getContext(a)
                "list_apps" -> listApps(a)
                "start_capture" -> startCapture(a)
                "control_capture" -> controlCapture(a)
                "recheck_channel" -> recheckChannel()
                "app_profile" -> appProfile(a)
                "timeline" -> timeline(a)
                "binder_stats" -> binderStats(a)
                "resource_report" -> resourceReport(a)
                else -> throw IllegalArgumentException("未知工具：$name")
            }
        } catch (e: BadArgs) {
            throw e
        } catch (e: Throwable) {
            AiActivity.fail(name, uiPkg, uiArgs, e.message ?: e.javaClass.simpleName)
            throw e
        }
        AiActivity.end(name, uiPkg, uiArgs, out)
        return if (argNote.isEmpty()) out else argNote + out
    }

    /**
     * 看板上的参数摘要：只列前 5 个键，值截到 24 字。
     * 目的是让人一眼认出「这次 AI 传了什么」，不是把整个 JSON 铺在手机上。
     */
    private fun argsDigest(a: JSONObject): String {
        if (a.length() == 0) return "无参数"
        val parts = ArrayList<String>(4)
        for (k in a.keys()) {
            if (k.startsWith("_")) continue
            val v = a.opt(k)?.toString().orEmpty().replace("\n", " ")
            parts.add(k + "=" + if (v.length > 24) v.take(24) + "…" else v)
            if (parts.size >= 5) break
        }
        if (parts.isEmpty()) return "无参数"
        val more = (a.length() - parts.size).let { if (it > 0) " 等 " + a.length() + " 个" else "" }
        return parts.joinToString(", ") + more
    }

    /**
     * 参数名对不上时先说一句。
     *
     * 不直接抛错：MCP 客户端偶尔会自己塞 `_meta` 之类的键，为它整条调用失败不值当。
     * 但**必须**说出来——静默忽略拼错的参数，等于让调用方拿着默认值的结果当自己点的那个。
     */
    /** 必填参数缺失就抛给上层（上层按 -32602 回） */
    private fun requireArgs(def: ToolDef, a: JSONObject) {
        val required = def.schema.optJSONArray("required") ?: return
        val missing = ArrayList<String>(2)
        for (i in 0 until required.length()) {
            val k = required.optString(i, "")
            if (k.isEmpty()) continue
            if (!a.has(k) || a.isNull(k) || (a.opt(k) is String && (a.opt(k) as String).isBlank())) missing.add(k)
        }
        if (missing.isEmpty()) return
        val props = def.schema.optJSONObject("properties")
        val hint = missing.joinToString("、") { k ->
            val d = props?.optJSONObject(k)?.optString("description", "").orEmpty()
            if (d.isEmpty()) k else "$k（$d）"
        }
        throw BadArgs("${def.name} 缺少必填参数：$hint")
    }

    private fun argNoteOf(def: ToolDef, a: JSONObject): String {
        if (a.length() == 0) return ""
        val props = def.schema.optJSONObject("properties")
            ?: return ""
        val accepted = ArrayList<String>(props.length())
        props.keys().forEach { accepted.add(it) }
        val unknown = a.keys().asSequence().filter { k ->
            !k.startsWith("_") && !props.has(k)
        }.toList()
        if (unknown.isEmpty()) return ""
        return "注意：${def.name} 不认识这些参数：" + unknown.joinToString("、") +
            "，已按没有它们处理。它接受的是：" + accepted.joinToString("、") + "。\n"
    }

    /**
     * 整数参数：类型不对就报错，不要静默变 0。
     *
     * 原来一律 `optInt(key, default)`：传 `limit:"5"`（字符串）拿到的是 0，
     * 再被下限夹成 1，回包还写「limit=0 不是正数」——调用方明明写的是 5。
     * 传对象/数组同理。这种「参数不是我以为的那个数」必须当场说，不能靠输出猜。
     */
    private fun intArg(a: JSONObject, key: String, def: Int): Int {
        if (!a.has(key) || a.isNull(key)) return def
        return when (val v = a.opt(key)) {
            is Int -> v
            is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt()
            else throw IllegalArgumentException("$key 超出 int 范围：收到 $v。")
            is Double -> if (v % 1.0 == 0.0 && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt()
            else throw IllegalArgumentException("$key 必须是整数：收到小数 $v。")
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
                ?: throw IllegalArgumentException("$key 必须是整数：收到的是字符串 `$v`。写数字，别加引号。")
            else -> throw IllegalArgumentException(
                "$key 必须是整数：收到的是 ${v.javaClass.simpleName}。"
            )
        }
    }

    /**
     * 布尔参数：`"false"` / `"true"` 这类字符串按字面认，认不出就报错。
     *
     * optBoolean 对非 boolean 一律回默认值，于是 `redact:"false"`（字符串）实际是
     * **开着脱敏**跑完的，回包还写着「redact=false 未脱敏」的相反结论。
     */
    private fun boolArg(a: JSONObject, key: String, def: Boolean): Boolean {
        if (!a.has(key) || a.isNull(key)) return def
        return when (val v = a.opt(key)) {
            is Boolean -> v
            is String -> when (v.trim().lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> throw IllegalArgumentException(
                    "$key 必须是布尔值：收到字符串 `$v`。写 true 或 false（不加引号）。"
                )
            }
            is Int -> v != 0
            else -> throw IllegalArgumentException(
                "$key 必须是布尔值：收到的是 ${v.javaClass.simpleName}。写 true 或 false。"
            )
        }
    }

    /**
     * 行 id 参数。schema 里声明的是整数，调用方（包括 MCP 客户端）自然会直接传数字，
     * 而实现里原来是 strArg，传数字直接回「id 必须是字符串」——工具自己声明整数、
     * 自己拒绝整数，真机实测就是这么被挡住的。数字与 `L123` 两种写法都收。
     */
    private fun idArg(a: JSONObject, key: String): String {
        if (!a.has(key) || a.isNull(key)) return ""
        return when (val v = a.opt(key)) {
            is String -> v.trim()
            is Number -> v.toLong().toString()
            else -> throw IllegalArgumentException(
                "$key 必须是行号：数字或 `L123` 这样的字符串，收到的是 ${v.javaClass.simpleName}。"
            )
        }
    }

    /** 字符串参数：传成对象/数组时报错，别再被 optString 转成一段 JSON 文本拿去匹配 */
    private fun strArg(a: JSONObject, key: String, def: String): String {
        if (!a.has(key) || a.isNull(key)) return def
        val v = a.opt(key)
        if (v is String) return v
        throw IllegalArgumentException(
            "$key 必须是字符串：收到的是 ${v.javaClass.simpleName}。"
        )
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
        // 「手机上到底装的是哪一版」必须能直接从 MCP 问出来。
        // 上一轮就是照着最新代码推理了半天，手机里装的还是上一版，结论全跑偏——
        // 版本号放进 status，第一轮就能核对，不用靠问人。
        runCatching {
            o.put("app_version", BuildConfig.VERSION_NAME)
            o.put("version_code", BuildConfig.VERSION_CODE)
        }
        // 暂停时 state 仍是 Capturing，于是 capturing=true 和 phase="paused"、paused=true
        // 同时出现在一份 status 里——实测调用方读到「正在采集」就不会去看 paused 了。
        // capturing 的语义定死为「现在正在往窗口里收新行」，引擎是否活着另给 engine_running。
        val engineRunning = state is CaptureController.State.Capturing ||
            state is CaptureController.State.Preparing
        o.put("capturing", state is CaptureController.State.Capturing && !CaptureController.isPaused())
        o.put("engine_running", engineRunning)
        when (state) {
            is CaptureController.State.Capturing -> {
                // 原来只有非采集态才写 phase，采集态只写 capturing=true。
                // 同一份 status，空闲时读 phase、采集时读 capturing，字段集随状态变，
                // 调用方每次都得猜这次该看哪个键。phase 一律给。
                o.put("phase", if (CaptureController.isPaused()) "paused" else "capturing")
                o.put("target_package", state.target.packageName)
                o.put("target_label", state.target.label)
                o.put("target_uid", state.target.uid)
                o.put("mode", state.mode)
                o.put("paused", CaptureController.isPaused())
                o.put("elapsed_sec", (System.currentTimeMillis() - state.startedAt) / 1000)
            }
            is CaptureController.State.Preparing -> o.put("phase", "preparing")
            // 失败不给原因，等于让调用方瞎猜（实测里它只回了一个 phase=failed，
            // 而真实原因是「没有任何可用通道」）。Failed 自带 message，直接带上。
            is CaptureController.State.Failed -> {
                o.put("phase", "failed")
                o.put("reason", state.message)
            }
            else -> o.put("phase", "idle")
        }
        o.put("total_lines_read", st.total)
        // 读端取证：区分「读到了被过滤」和「压根没读到」，见 LogcatEngine.Diag
        runCatching { o.put("read_diag", LogcatEngine.Diag.line()) }
        runCatching { o.put("uid_diag", LogcatEngine.Diag.uidDiag) }
        // 帧头长度直方图：uid 在头里的偏移随 ROM 变（20/24/28 三种），过滤判据要靠它定位
        runCatching { o.put("hdr_diag", dev.loglens.logcat.LiblogReader.hdrHist()) }
        // 目标与模式必须无条件给：原来只在 Capturing 分支里写 target_package / mode，
        // 实测 preparing 与 idle 时整段消失，调用方没法核对「到底在采谁、是不是整机」。
        // 会话参数还在（暂停/准备中）就照实报，连 paused 一起给。
        CaptureController.currentArgs()?.let { args ->
            o.put("target_package", args.app.packageName)
            o.put("target_label", args.app.label)
            o.put("target_uid", args.app.uid)
            o.put("mode", if (args.globalMode) "global" else "package")
            o.put("mode_note", if (args.globalMode) "整机：不按 uid 过滤，连系统层一起抓"
            else "单应用：只留 uid ${args.app.uid} 的行")
            o.put("buffers", LogBuffer.encode(args.buffers))
            // 用户点 kernel/radio 时，engine 之前会静默退回 main/system/crash，
            // 回包却照抄用户点的那几个 —— 调用方会以为 kernel 在采、只是没数据。
            // 这里把 engine 真正传给 logd/logcat 的 -b 列表也一并给出。
            val readBufs = LogcatEngine.Diag.readBuffers
            if (readBufs.isNotEmpty()) {
                o.put("read_buffers", readBufs)
                val asked = LogBuffer.encode(args.buffers).split(",").filter { it.isNotBlank() }
                val actual = readBufs.split(",").filter { it.isNotBlank() }
                val missing = asked.filter { it != "events" && it !in actual }
                if (missing.isNotEmpty()) {
                    o.put(
                        "read_buffers_note",
                        "注意：" + missing.joinToString("、") + " 没有真的在读——" +
                            "引擎实际读的是 $readBufs。不是这几个缓冲里没数据，是根本没打开。"
                    )
                }
            }
            // events 是唯一走 logcat 子进程的缓冲（liblog 直读解不了 events 的二进制载荷），
            // 子进程起不来时窗口里一条 evt 都没有，原来既不在 status 里，也不在任何提示里，
            // 看起来就像「events 缓冲本来就是空的」。这里把读线程状态、读到多少行、为什么停
            // 一并报出来；timeline 退回实时 dump 也不是假的，只是不是这条会话采的。
            val askedEvents = args.buffers.contains(LogBuffer.EVENTS)
            if (askedEvents) o.put("events_diag", LogcatEngine.Diag.eventsLine())
            if (askedEvents) {
                val evState = LogcatEngine.Diag.eventsState
                if (evState != "running") {
                    o.put(
                        "events_note",
                        "注意：events 缓冲没在读（" +
                            LogcatEngine.Diag.eventsWhy.ifBlank { "读线程没起来，也没留下原因" } +
                            "）。这期间窗口里不会有 evt/ 行，`tag:evt/...` 查不到不是被挤出去了；" +
                            "timeline 会退回实时 dump events 尾部，那份数据是真的，只是不属于本次采集窗口。"
                    )
                } else if (LogcatEngine.Diag.eventsRaw > 0 && LogcatEngine.Diag.eventsKept == 0L) {
                    o.put(
                        "events_note",
                        "注意：events 读线程在跑，读了 " + LogcatEngine.Diag.eventsRaw +
                            " 行 events，但一行都没进窗口——这些事件要么不属于 " + args.app.packageName +
                            "，要么不在 am_/wm_/audit 白名单里。不是 events 没有数据。"
                    )
                }
            }
            o.put("save_to_file", args.saveToFile)
            o.put("paused", CaptureController.isPaused())
            // 单应用模式下窗口按目标进程 pid 过滤；目标没在运行就没有 pid，窗口必然是空的。
            // 真机实测：target=com.adguard.android（未运行）时窗口 5000 行全是别人的日志，
            // 修掉过滤漏洞后窗口会变空——这时必须说清是「应用没跑」，不是「采集失败」。
            if (!args.globalMode && LogcatEngine.Diag.pidCount == 0) {
                // ps 看不到别的应用的进程是自授权通道的限制。这时要说清过滤到底怎么做的：
                // 交给 logcat 的 --uid 过滤时窗口照样有行（实测 7 秒 26533 行），
                // 只有在本地 pid 名单过滤时窗口才会真的空——原来一律说「会是空的」，
                // 与真机数据直接矛盾。
                val uidSeen = LogcatEngine.Diag.targetUidSeen
                val filterNote = when {
                    // liblog 直读：过滤在本地按条目 uid 做。pid 名单为空不影响判定。
                    // 关键是把「一条都没读到目标 uid」和「读到了但被筛掉」分开说。
                    LogcatEngine.Diag.channel == "NATIVE" && uidSeen ->
                        "直读通道按条目 uid=" + args.app.uid + " 在本地筛，本次已经读到过该 uid 的行，" +
                            "过滤是通的；窗口此刻没内容就是它这段时间没写 main 缓冲。"
                    LogcatEngine.Diag.channel == "NATIVE" ->
                        "本次采集一条 uid=" + args.app.uid + " 的条目都没读到（uid_diag 里没有它）：" +
                            "说明这个应用此刻没在写 main 缓冲——最常见的原因是没有进程在跑（没打开 / 被系统冻结），" +
                            "不是过滤判据错了。用 app_profile({package:\"" + args.app.packageName + "\"}) 看它有没有活进程。"
                    else ->
                        "目标应用当前没有进程（pids=0），且这条通道没有可用的 uid 过滤，窗口会是空的——" +
                            "不是采集失败，它一启动就会自动锁定并开始输出。要连系统层一起抓，显式传 global_mode:true。"
                }
                o.put("filter_note", filterNote)
            }
        } ?: o.put("target_note", "当前没有会话（已停止或从未开始）")
        // preparing 超过 8 秒就说明「引擎拉起来了但一行都没来」——单应用目标这段时间不打日志时
        // 就是这个样子，实测卡了 33 秒还报 preparing + capturing=false，读起来像采集失败。
        // 引擎进程活着就不该谎报「还在准备」。
        if (state is CaptureController.State.Preparing) {
            CaptureController.currentArgs()?.let {
                // 原来是 phase="capturing" + capturing=true 把 preparing 掩盖掉，
                // 但那一刻窗口里可能一行都还没有，报「正在采集」与事实不符。
                // 现在 capturing 的语义是「确实有新行进来」，preparing 就如实报 preparing，
                // 用 engine_running=true 表达「引擎活着」，用 phase_note 说清为什么还没行。
                o.put("phase", "preparing")
                o.put("capturing", false)
                o.put(
                    "phase_note",
                    "引擎已拉起（engine_running=true），但目标这段时间没有新日志（单应用目标常这样）。" +
                        "不是采集失败；memory_window_lines 不涨就是目标没打日志。"
                )
            }
        }
        // `session_crashes` 原来是 CrashStats 的**行级**计数（崩溃头行数），跟 crash_episodes
        // 的**组级**口径对不上：实测同一份缓冲里 session_crashes=12、crash_episodes=6，
        // 调用方看到两个数只会认为其中一个是假的。改成同口径——只算本次采集启动后的组数，
        // 采集之前就读进缓冲的历史崩溃不算「本次会话崩溃」。
        val startedAt = (state as? CaptureController.State.Capturing)?.startedAt ?: 0L
        val live = if (startedAt <= 0) 0 else episodes.count { ep ->
            (CrashEpisodes.parseTime(ep.time) ?: 0L) >= startedAt
        }
        o.put("session_crashes", live)
        o.put("crash_rows_kept", crashKept.size)
        o.put("analysis_pool_lines", pool.size)
        o.put("crash_episodes", episodes.size)
        o.put("crash_episodes_note", "含采集启动前就读进缓冲的历史崩溃；session_crashes 只算本次采集之后")
        o.put("distinct_crash_signatures", sigs)
        o.put("memory_window_lines", snap.size)
        // 「目标自己有没有写过一行」是单应用模式唯一能拿实证的判据：
        // 以前只有 filter_note 一句「窗口为空说明它这一刻没打日志」，把举证责任推给调用方，
        // 而真机上最常见的原因其实是目标根本没在跑（实测京东 app_profile 显示 0 个活进程）。
        o.put("target_uid_seen", LogcatEngine.Diag.targetUidSeen)
        o.put("historical_rows_skipped", LogcatEngine.Diag.historicalRows)
        if (LogcatEngine.Diag.timeJunk > 0L) {
            o.put(
                "time_junk_dropped",
                LogcatEngine.Diag.timeJunk
            )
            o.put(
                "time_junk_note",
                "有 " + LogcatEngine.Diag.timeJunk + " 条日志的时间戳落在不可能区间（2020 年之前或比现在还晚一天以上），" +
                    "已丢弃、不进窗口——这类行会把 window_oldest/newest/lag 算成 1970 / 2031 那种值。丢的是坏行，不是丢采集。"
            )
        }
        if (LogcatEngine.Diag.historicalRows > 0L) {
            o.put(
                "historical_note",
                "本次采集在 logd 缓冲里回读到 " + LogcatEngine.Diag.historicalRows +
                    " 行「开始采集之前」的历史，已跳过、不进主窗口（它们仍在前因环与落盘里）。" +
                    "所以窗口最新一行接近现在才是正常的；窗口里出现过小时前的旧行就是这条没生效。"
            )
        }
        // 窗口里到底都是些什么级别的行 —— 真机实测窗口 49 行，level:e 和 level:f 一条都筛不出来，
        // 而模拟器上 E 级的 avc: denied 是满屏刷的。要么 E/F 没被读进来，要么级别被解成了别的。
        // 这两种在 search_logs 的返回里长得一模一样，必须把级别分布直接摆出来。
        runCatching {
            val hist = snap.groupingBy { it.level.letter }.eachCount()
            o.put("window_levels", hist.entries.sortedBy { it.key }
                .joinToString(" ") { "${it.key}=${it.value}" })
            o.put("window_sample", snap.take(5)
                .joinToString(" | ") { "${it.level.letter}/${it.tag}" })
        }
        // 会话为什么结束、现在是不是在省电档扔行 —— 这两个问题以前只能靠猜。
        // 真机实测有过 engine_running=true、total_lines_read 涨、窗口却一行不涨的情况，
        // 那就是「熄屏/后台只落盘」这一档在扔行；调用方看到 memory_window_lines 不动时，
        // 必须先能分辨「引擎没读」和「读了但按省电策略没进窗口」。
        runCatching {
            val n = CaptureController.notice.value
            o.put("session_notice", n?.ifBlank { "（空）" } ?: "（没有会话结束提示）")
        }
        runCatching {
            val q = dev.loglens.data.UiPresence.quiet(ctx())
            o.put("quiet_now", q)
            if (q) {
                // 1.6.103 之前这里是假的：说「新行只落盘、不进内存窗口」，而 1.6.103 真机上
                // 熄屏采集 85 秒 scanned 涨了 1.2 万行、窗口最新一行却停在 22:03（滞后 1344 秒）。
                // 现在内存窗口无条件喂（MCP 全靠它），省电档只省界面刷新。
                o.put(
                    "quiet_note",
                    "现在处于熄屏/后台（省电档只影响界面刷新）：日志照常读、照常进内存窗口、照常落盘，" +
                        "MCP 的 search_logs / get_context 不受影响。" +
                        "如果 memory_window_lines 不涨，看 read_diag 的 scanned 是否在涨，再按 target_uid_seen 判断。"
                )
            }
        }
        if (snap.isNotEmpty()) {
            // 首尾行不等于最早/最晚行：events 流会把目标应用在缓冲里存放的几天历史一次性回放，
            // 与实时 main 行混在一份 5000 行窗口里。真机实测 oldest=02:31:13 反而比
            // newest=02:27:04 更晚，lag 报 283 秒而实际最新行已落后 4 分多钟。
            // 所以按整个窗口的真实最小/最大时间算，并说明窗口时间不连续。
            var minMs = Long.MAX_VALUE
            var maxMs = 0L
            var minT = ""
            var maxT = ""
            for (e in snap) {
                val ms = CrashEpisodes.parseTime(e.time)
                if (ms <= 0L) continue
                if (ms < minMs) { minMs = ms; minT = e.time }
                if (ms > maxMs) { maxMs = ms; maxT = e.time }
            }
            val mixed = minMs != Long.MAX_VALUE && CrashEpisodes.parseTime(snap.first().time) != maxMs
            // 会话起点之前的行不该出现在窗口里（那是「历史回放闸门」的职责）。
            // 以前这个失败只能从 window_span_sec≈32000 这种数字里猜；
            // 现在给一个布尔加一句结论：看到 true，先核对 app_version 是不是这一版。
            val startedAtMs = (state as? CaptureController.State.Capturing)?.startedAt ?: 0L
            if (minMs != Long.MAX_VALUE && startedAtMs > 0L) {
                o.put("window_oldest_age_sec", (System.currentTimeMillis() - minMs) / 1000L)
                if (minMs < startedAtMs - 120_000L) {
                    o.put("window_history_leak", true)
                    o.put(
                        "window_history_leak_note",
                        "窗口里最早一行比本次采集启动还早 " + ((startedAtMs - minMs) / 1000L) +
                            " 秒——历史回放没有被拦住。先核对 app_version/version_code 是不是最新版，" +
                            "再谈采集或过滤的问题。"
                    )
                } else {
                    o.put("window_history_leak", false)
                }
            }
            o.put("window_oldest_time", if (minT.isNotEmpty()) minT else snap.last().time)
            o.put("window_newest_time", if (maxT.isNotEmpty()) maxT else snap.first().time)
            // 实测：刚 start_capture 6 秒时，窗口最新一行是 8 分钟前的——采集正在补
            // 「采集启动之前」那段历史，窗口会一直往前追，追平后才滚到实时。
            // 不写这一条，调用方看到窗口时间和现在差 8 分钟，只会认为数据丢了/卡住了。
            val newestMs = if (maxMs > 0L) maxMs else CrashEpisodes.parseTime(snap.first().time)
            if (mixed) {
                o.put(
                    "window_order_note",
                    "窗口里历史回填和实时行混在一起，时间不连续（events 流会把目标应用在缓冲里的旧事件一起读进来）。" +
                        "oldest/newest 给的是窗口内真实的最早/最晚时间；要查某一段时间用 search_logs 的 age:10m 收窄。"
                )
            }
            if (newestMs > 0L) {
                // 永远不会是负数：1.6.106 起时间戳落在不可能区间的行在入口就被丢了，
                // 之前实测整机模式窗口里混进 1970 / 2031 的行，lag 被算成 -154644635。
                val lagSec = ((System.currentTimeMillis() - newestMs) / 1000).coerceAtLeast(0L)
                o.put("window_lag_sec", lagSec)
                if (state is CaptureController.State.Capturing && lagSec > 5) {
                    o.put("window_note", "窗口最新一行比现在早 ${lagSec} 秒：采集还在补启动前的历史，" +
                        "追平后才会滚到实时。这不是数据丢了。")
                }
            } else {
                // 解析不出来就说解析不出来，别拿 0 顶上——0 读起来是「和现在同步」
                o.put("window_note", "窗口最新一行的时间戳解析不出，算不了落后多少秒（这不是 0，是算不出）")
            }
            // 这个数决定「拿到 id 之后有多少时间可以换 get_context」：
            // 整机模式下 5000 行往往只覆盖一两秒，是使用者最容易踩的一脚。
            spanSecondsOf(snap)?.let {
                o.put("window_span_sec", String.format(java.util.Locale.US, "%.1f", it))
                // 这个数在混了 events 回放历史时是「窗口内最早与最晚的时间差」，
                // 不是「连续覆盖了这么久」。不标出来会被读成后者（72 小时那种）。
                if (mixed) {
                    o.put(
                        "window_span_note",
                        "window_span_sec 是窗口里最早与最晚两行的**时间差**，因为混了历史回填，" +
                            "它不等于「连续覆盖了这么久」——中间大段是空的。"
                    )
                }
            }
        } else {
            o.put(
                "window_note",
                "窗口是空的：要么还没开始采集，要么刚被新会话替换/清空过。此时没有任何行可供 search_logs / get_context 查询。"
            )
        }
        // 真机实测（HONOR AAP-AN00）：单应用模式按 uid 过滤，目标没打日志时窗口里
        // 只剩本应用自己写的十几行诊断，看起来和「通道被系统丢弃」一模一样。
        // 这里把两种情况的说法分开，别让十几行自家诊断被读成「日志通道坏了」。
        val selfOnly = snap.isNotEmpty() && snap.none { it.tag != "LogLens" }
        if (selfOnly) {
            // 以前不管什么模式都写「单应用模式按 uid 过滤」。
            // 真机实测整机模式（mode=global）下窗口只有 9 行自家诊断，回的却是「单应用模式」，
            // 照着这句话去排查等于走错方向。
            val globalNow = runCatching { CaptureController.currentArgs()?.globalMode }.getOrNull() == true
            o.put(
                "window_note",
                if (globalNow) {
                    "窗口里现在只有本应用自己写的诊断行（${snap.size} 行）。当前是整机模式、不按 uid 过滤，" +
                        "所以这不是过滤造成的：是 logd 这段时间几乎没往 main/system/crash 里写" +
                        "（熄屏、或被系统限流时就是这样）。先看 read_diag 的 scanned 有没有涨、" +
                        "log_channel_blocked 是否为 true，再判断通道是不是被丢日志。"
                } else {
                    "窗口里现在只有本应用自己写的诊断行（${snap.size} 行）：单应用模式按 uid 过滤，" +
                        "目标这段时间没打日志时就是这样。要判断日志通道是否被系统丢弃，看 log_channel_blocked / " +
                        "recheck_channel，不要拿这十几行当证据。"
                }
            )
        }
        // 通道被封的结论必须出现在 status 里。
        // 实测现场：MagicOS 的「AP 日志」开关被关掉，logcat 只吐本应用自己写的 10 行诊断，
        // 而 status 照报 capturing=true +「采集还在补启动前的历史，这不是数据丢了」——
        // 三句话全是错的，调用方会一直等一个永远不来的数据。
        val blockHint = AppGraph.logChannelBlockHint
        o.put("log_channel_blocked", blockHint != null)
        blockHint?.let { hint ->
            o.put("log_channel_blocked", true)
            o.put("log_channel_note", hint)
            o.put(
                "log_channel_effect",
                "系统正在丢弃或加密日志输出：窗口里几乎只有本应用自己写的诊断行。" +
                    "此时 search_logs / list_crashes / timeline 的 0 命中，都不代表目标没打日志、没崩溃。"
            )
            // 覆盖掉「还在补历史」那句：那里默认通道是通的，这里通道本身不通。
            o.put(
                "window_note",
                "窗口几乎没有新行进来（当前 ${snap.size} 行），不是采集卡住、也不是在补历史，是没有日志被下发。"
            )
        }
        o.put("redact_default", true)
        return o.toString(2)
    }

    // ── list_crashes ─────────────────────────────────────────

    /**
     * 崩溃段按发生顺序（最近的在前）。
     *
     * 允许传入已经取好的那一次快照：`CrashEpisode.from/to/headIdx` 都是**崩溃保留区的下标**，
     * 而保留区是活的。原来 get_crash 先 `episodesNewestFirst()` 取一次、再自己
     * `crashKept()` 取第二次，两次之间只要滚进新行，下标就整体错位，
     * 切出来的「本体」就不是调用方点名的那一组——序号是对的，内容是别人的。
     */
    private fun episodesNewestFirst(rows: List<LogEntry> = AppGraph.logs.crashKept()): List<CrashEpisode> =
        CrashEpisodes.scan(rows).sortedByDescending { it.from }

    private fun listCrashes(a: JSONObject): String {
        val rawLimit = intArg(a, "limit", 20)
        val limit = rawLimit.coerceIn(1, 50)
        // limit=0 原来静默给 1 组：调用方传 0 想「不列详情」，拿到 1 组还以为筛过。
        val limitNote = limitNoteOf(rawLimit, 1, 50, limit)
        val sinceRaw = strArg(a, "since", "").trim()
        // since 原来只收「相对时长」。但 get_crash 的 time 收的是绝对时间点，
        // 两个工具口径不一样，实测写 get_crash 里那套 `2026-12-31 00:00:00` 过来必然被拒，
        // 而报错只教了 30s/10m/2h/1d——等于让调用方自己把两种时间写法记住。
        // 现在两种都收：绝对时间点换算成「距今多久」，语义仍然是「最近这段时间内」。
        val sinceAbsMs = if (sinceRaw.isEmpty()) null else absTimeOf(sinceRaw)
        val sinceMs = when {
            sinceRaw.isEmpty() -> null
            sinceAbsMs != null -> (System.currentTimeMillis() - sinceAbsMs).coerceAtLeast(0L)
            else -> parseAge(sinceRaw)
        }
        val sinceIsAbs = sinceAbsMs != null
        // 未来时间点当 since：逻辑上一定筛不出任何崩溃，但回包只说「没有崩溃段」，
        // 调用方会以为这个应用真的没崩。真机实测 since=2030-01-01 就是这么被误读的。
        if (sinceAbsMs != null && sinceAbsMs > System.currentTimeMillis() + 60_000L) {
            return limitNote + "since 给的是未来时间（`" + sinceRaw + "`），比现在晚，" +
                "按 `" + sinceRaw + "` 之后筛一定一组都命不中——不是「这个应用没崩」。\n" +
                "要查最近一段就用相对时长（30s / 10m / 2h / 1d），或改成过去的时间点。"
        }
        if (sinceRaw.isNotEmpty() && sinceMs == null) {
            // 静默忽略一个没解析出来的参数，等于把「最近 10 分钟」当成「全部」——
            // 调用方会以为筛过了。宁可回一句格式错。
            return "since 解析不出来：收到 `$sinceRaw`。\n" + limitNote +
                "since 收两种写法：① 相对时长 30s / 10m / 2h / 1d；② 绝对时间 2026-12-31 00:00:00 或 2026-12-31。\n" +
                "两种情况都是「只看这段时间内发生的」。要精确取某一组崩溃，用 get_crash({time:\"…\"})。"
        }
        val keptRowsAll = AppGraph.logs.crashKept()
        val all = episodesNewestFirst(keptRowsAll)
        // 时间解析必须和别的工具用同一个（CrashEpisodes.parseTime 会补年份、
        // 也认纯时间）。原来这里用 LogTime.millisOf，对不带毫秒/不带年份的写法
        // 直接回 null，而 null 被 `return@filter true` 当成「命中」——
        // 于是一组几天前的崩溃照样出现在「最近 10 分钟」里，还不留任何痕迹。
        var unknownTime = 0
        val filtered = if (sinceMs == null) all else all.filter { ep ->
            val t = CrashEpisodes.parseTime(ep.time)
            if (t <= 0L) {
                unknownTime++
                return@filter true
            }
            System.currentTimeMillis() - t <= sinceMs
        }
        if (filtered.isEmpty()) {
            // limitNote 原来只在有崩溃时输出；实测这个分支（保留区为空）恰恰是最需要说
            // 「你传的 limit=0 被改成了 1」的地方，否则调用方以为拿到了 0 组是筛出来的。
            if (all.isEmpty()) {
                val blockedNote = if (AppGraph.logChannelBlockHint != null) {
                    "注意：当前日志通道被系统限制（系统正在丢弃日志），" +
                        "保留区为空也可能只是没有日志进来，不代表目标没崩溃。\n"
                } else ""
                return limitNote + blockedNote + "崩溃保留区里没有崩溃段。\n" +
                    "可能原因：① 还没开始采集；② 这个应用这次没崩；③ 崩溃发生在采集之前（历史日志不算会话崩溃）。\n" +
                    "建议：先调 loglens_status 确认 capturing 和 memory_window_lines。"
            } else {
                // 原来把 sinceMs 原样吐出来，实测显示成 since=600000 ——
                // 用户输入的是 10m，读到一个毫秒数只会以为哪里算错了。
                val what = if (sinceIsAbs) "since=`$sinceRaw` 之后" else "最近 $sinceRaw 内"
                return limitNote + "$what 没有崩溃，但崩溃保留区里共有 ${all.size} 组。去掉 since 再看，" +
                    "或把 since 往前推（30s / 10m / 2h / 1d，或 2026-12-01 00:00:00 这种绝对时间）。"
            }
        }
        val keep = filtered.take(limit)
        val sb = StringBuilder(256)
        sb.append(limitNote)
        if (unknownTime > 0) {
            sb.append("注意：有 ").append(unknownTime)
                .append(" 组崩溃的时间戳解析不出来，没法判断在不在 since 范围内，已一律留着（不是筛出来的命中）。\n")
        }
        // 「内存里」不准确：这里的 all 来自崩溃保留区（crashKept），里面既有本次采集的崩溃，
        // 也有采集启动前就从 logcat 环形缓冲读进来的历史崩溃，甚至包括磁盘存档回落的那部分。
        sb.append("崩溃保留区里共 ").append(all.size).append(" 组崩溃")
        if (filtered.size != all.size) sb.append("，其中最近匹配 ").append(filtered.size).append(" 组")
        if (keep.size < filtered.size) sb.append("，下面只列最近 ").append(keep.size).append(" 组")
        sb.append("：\n")
        val keptRows = keptRowsAll
        keep.forEach { ep ->
            // 序号必须是 get_crash({index:N}) 认的那个全局序号。
            // 原来用的是 keep 列表里的下标：带 since 过滤时 [0] 其实是全量第 3 组，
            // 照着抄进 get_crash 拿到的是另一组——序号错位比不给序号更坏。
            val i = all.indexOf(ep)
            val sig = ep.sig.removePrefix("c|")
            val proc = procNameOf(ep.pid, keptRows)
            sb.append("\n[").append(i).append("] ").append(sig)
                .append("  ×").append(ep.repeats)
                .append("  ·  ").append(ep.time)
                // 进程名读不到时要说清是「读不到」而不是留空：自授权通道下
                // 别的应用的进程表是拿不到的，空着读起来像数据缺失/解析失败。
                .append("  ·  ")
                .append(proc ?: "进程名读不到（pid ${ep.pid}，自授权通道看不到别的应用的进程表）")
                .append(if (proc != null) " (pid ${ep.pid})" else "")
                .append("  ·  ").append(ep.kind).append("  ·  本体 ").append(ep.bodyLines).append(" 行\n")
            sb.append("    ").append(ep.title.take(300)).append('\n')
        }
        // 示例必须是真的能查到的：原来写死 `12-31 00:02:31`，实测照抄进去回的是
        // 「找不到时间 … 对应的崩溃」——给一个查不到的示例，比不给示例更坏。
        sb.append("\n用 get_crash({time:\"").append(keep.first().time)
            .append("\"}) 取完整堆栈与前因——按时间定位最稳；" +
                "也可以用 index:N 或 signature:\"...\"，但序号会随新崩溃滚入而变。")
        return sb.toString()
    }

    // ── get_crash ────────────────────────────────────────────

    private fun getCrash(a: JSONObject): String {
        // 参数校验排在校验「有没有崩溃」之前。
        // 实测：崩溃保留区为空时，index=-1 / index=99 / 不传任何选择器
        // 全都只回「崩溃保留区里没有崩溃段」——非法参数一次都没被指出来。
        // 这和 start_capture 里修过的是同一类错误：数据状态把参数错误盖住了。
        for (k in listOf("signature", "time", "index")) {
            if (a.has(k) && a.optString(k).isNullOrBlank()) {
                throw IllegalArgumentException("$k 传了空值。要么给个真的值，要么整个字段别传（不传就按 index=0 取最近一组）。")
            }
        }
        if (a.has("index")) {
            val probe = intArg(a, "index", 0)
            if (probe < 0) {
                throw IllegalArgumentException(
                    "index 不能是负数：收到 $probe。序号从 0 开始，0 是最近一组，"
                        + "按时间取更稳：get_crash({time:\"…\"})。"
                )
            }
        }
        // 一次快照贯穿到底：episodes 和后面切段用的 kept 必须是同一份，
        // 否则下标对不上（见 episodesNewestFirst 的注释）。
        val kept = AppGraph.logs.crashKept()
        val episodes = episodesNewestFirst(kept)
        if (episodes.isEmpty()) {
            val sel = when {
                a.has("signature") -> "signature=`${a.optString("signature").trim()}`"
                a.has("time") -> "time=`${a.optString("time").trim()}`"
                a.has("index") -> "index=${intArg(a, "index", 0)}"
                else -> "没给选择器"
            }
            return "崩溃保留区里没有崩溃段（本次查询：$sel），先看 loglens_status 确认是否在采集。\n" +
                "保留区为空时 index / signature / time 都取不到东西——这不是你参数写错。"
        }
        // 传成对象/数组时别再 optString 成一段 JSON 文本拿去比对：
        // 那会回「找不到这个签名对应的崩溃」，把类型错误伪装成「查过了没有」。
        val sigArg = strArg(a, "signature", "").trim().takeIf { it.isNotEmpty() }
        val timeArg = strArg(a, "time", "").trim().takeIf { it.isNotEmpty() }
        val noSelector = sigArg == null && timeArg == null && !a.has("index")
        // 同时给了多个选择器时，原来按 signature → time → index 的优先级静默取第一个，
        // 实测 get_crash({index:0, signature:"signal 11 (SIGSEGV)"}) 返回的是 SIGSEGV，
        // index=0 那组（FGS 崩溃）被悄悄丢掉，输出里一个字都没提。
        val selectorNote = run {
            val given = ArrayList<String>(3)
            if (a.has("index")) given.add("index=${intArg(a, "index", 0)}")
            if (sigArg != null) given.add("signature=`$sigArg`")
            if (timeArg != null) given.add("time=`$timeArg`")
            if (given.size < 2) ""
            else {
                // 同一签名会有多组（实测 signal 6 同签名 4 次），签名只锁到「哪一类」；
                // 时间戳精确到毫秒，能唯一锁定一组。所以两个都给了就按 time 取。
                val used = if (timeArg != null) "time" else "signature"
                "注意：同时给了 ${given.joinToString("、")}，这里按 $used 取，其余的被忽略。" +
                    "时间戳能唯一锁定一组，签名只锁到「哪一类」。要按序号取就只传 index。\n"
            }
        }
        val picked: CrashEpisode? = if (timeArg != null) {
            // 序号会变：实测 list_crashes 说 [0] 是 pid 28040，紧接着 get_crash({index:0})
            // 拿到的却是 pid 14216——两次调用之间崩溃保留区滚进了新行。给一个按时间锁定的入口。
            episodes.firstOrNull { it.time.startsWith(timeArg) }
                ?: episodes.firstOrNull { it.time.contains(timeArg) }
        } else if (sigArg != null) {
            val norm = if (sigArg.startsWith("c|")) sigArg else "c|$sigArg"
            episodes.firstOrNull { it.sig == norm }
                ?: episodes.firstOrNull { it.sig.removePrefix("c|").equals(sigArg, ignoreCase = true) }
        } else {
            // 原来越界会 coerceIn 到最后一组，于是 index:99 拿到的是一组真实崩溃，
            // 调用方以为「第 99 组」存在。越界就说越界。
            val idxRaw = intArg(a, "index", 0)
            if (idxRaw !in 0..episodes.lastIndex) {
                return "index=" + idxRaw + " 越界：现在一共 " + episodes.size +
                    " 组（有效 0.." + episodes.lastIndex + "）。序号还会随新崩溃滚入而变，" +
                    "按时间取更稳：get_crash({time:\"" + episodes.first().time + "\"})。"
            }
            episodes[idxRaw]
        }
        if (picked == null) {
            val avail = episodes.map { it.sig.removePrefix("c|") }.distinct().take(15)
            val what = if (sigArg != null) "签名 `$sigArg`" else "时间 `$timeArg`"
            return selectorNote + "找不到$what 对应的崩溃。内存里现有的签名：\n" +
                avail.joinToString("\n") { " - $it" } +
                "\n现有崩溃的时间：\n" + episodes.take(15).joinToString("\n") { " - ${it.time}  ${it.sig.removePrefix("c|")}" }
        }

        // 坐标系必须对齐：`CrashEpisode` 里的 from / to / headIdx 全是 **crashKept 的下标**。
        // 之前把 lines 直接传成 analysisPool（793 行的另一套下标），episodes 的分支又因为
        // `pool === lines` 判成「同一份」，跳过按 id 重定位，于是拿崩溃下标去切证据池——
        // 切到的是 12-29 那一片旧 r8 堆栈，崩溃头也在区间外，`>>` 一行都不出现。
        // 实测「12-30 15:10 的 SIGABRT」下面挂着「12-29 10:00:58 的 at c1.i.m」就是这个。
        // 正确做法：lines 用崩溃列表（坐标系一致），证据池只当 contextPool 补前因。
        if (kept.isEmpty()) return selectorNote + "崩溃保留区里没有崩溃段，先看 loglens_status 确认是否在采集。"
        val pool = AppGraph.logs.analysisPool().ifEmpty { kept }
        val seg = LogSegment.buildEpisodes(
            lines = kept,
            eps = listOf(picked),
            redactOn = true,
            dedupe = true,
            limit = 1,
            contextPool = pool
        )
        if (seg.lines.isEmpty()) return selectorNote + "这段崩溃在内存里已经没有可用行了，可能已被环形缓冲淘汰。"

        // 崩溃前因（触发它的那几条 W/I 前兆）经常已经被内存环形缓冲挤出去，
        // 逐行落盘是唯一能兜底的地方。AI 分析那条路早就接了 LogHistory，
        // MCP 这边一直没接 —— 于是「崩溃前因」只要滚出窗口就恒为空，工具看着像坏了。
        // 回读的行用 H 前缀（和内存里的 L 分开）：它们在当前列表里不存在，没有可回跳的 id。
        val diskTail = runCatching {
            val root = appContext?.getExternalFilesDir(null)
            if (root == null) LogHistory.Tail(emptyList(), 0)
            else LogHistory.before(java.io.File(root, "capture"), picked.time, picked.pid, 15)
        }.getOrElse { LogHistory.Tail(emptyList(), 0) }
        val full = if (diskTail.lines.isEmpty()) seg else seg.withHistory(diskTail.lines)

        val sb = StringBuilder(seg.text.length + 256)
        sb.append(selectorNote)
        if (noSelector) {
            // 一个选择器都没给就默认吐最近一组：说明里得说清这是默认行为，
            // 否则调用方会以为「我按当前状态精确取到的那一组」。
            sb.append("（没给 index / signature / time，按默认取最近一组；" +
                "保留区里共 ${episodes.size} 组，要别的用 list_crashes 挑。）\n")
        }
        sb.append("崩溃：").append(picked.sig.removePrefix("c|")).append('\n')
        val proc = procNameOf(picked.pid, kept)
        sb.append("时间：").append(picked.time).append("  ·  ")
            .append(proc?.let { "$it (pid ${picked.pid})" } ?: "pid ${picked.pid}")
            .append("  ·  ").append(picked.kind).append("  ·  同签名共 ").append(picked.repeats).append(" 次\n")
        sb.append("说明：每行前面的 `Lnn` 是全局行 id（和手机列表里同一条一致），")
        sb.append("`>>` 标在崩溃头那一行；已脱敏。\n")
        // 符号化被跳过时必须说出来：堆栈还是 `at a.b.c.run(E:12)` 的原样，
        // 不解释一句，调用方只会当成「符号化坏了」。
        val symNote = full.symbolNote.ifEmpty { seg.symbolNote }
        if (symNote.isNotEmpty()) sb.append("符号化：").append(symNote).append('\n')
        // Java 崩溃只剩一个头：真机实测 12-31 01:20 那组「FATAL EXCEPTION: main」本体就 1 行，
        // 后面一条 at 都没有——堆栈曾经在 main 缓冲区里，但读到这一块时已经被 logd 覆盖。
        // 不说一句的话，读起来像「工具把堆栈丢了」。
        if (picked.kind == CrashEpisode.Kind.JAVA && picked.bodyLines <= 1) {
            sb.append("堆栈：这一组只有崩溃头，后面没有 at 行——")
            sb.append("那一版崩的时候堆栈没进崩溃保留区（或被 logd 覆盖了）。")
            sb.append("别处能找到同 pid 的 at 行就用 search_logs({query:\"tag:AndroidRuntime\"}) 找；")
            sb.append("要保住完整堆栈得靠落盘的 .log（save_to_file 开着时才写）。\n")
        }
        if (full.historyLines > 0) {
            sb.append("前因：崩溃之前那一段里有 ").append(full.historyLines)
                .append(" 行已经滚出内存窗口，已从磁盘日志回读补在最前面（`H` 前缀）。")
                .append("它们在当前列表里不存在，没有可跳转的 id；`L` 前缀的才是内存里的行。\n")
            // 前因里到底给了什么，得能自检：真机上 7 行 H 清一色 focus=true/false，
            // 而崩溃堆栈自己写着「Last startServiceCommon() call was made here」。
            // 不说明这件事，读起来像「崩溃前就是这么安静」，那是假证据。
            val noise = diskTail.skippedNoise
            if (noise > 0) {
                sb.append("前因口径：另有 ").append(noise)
                    .append(" 行同进程的界面噪声（evt/input_focus 这类切前后台的焦点变化）已跳过——")
                    .append("它们频率高、和崩溃无关，会把额度吃干净。要连它们一起看用 search_logs 按 pid 查。\n")
            }
            val hTags = diskTail.lines.groupBy { it.tag }.mapValues { it.value.size }
            if (hTags.isNotEmpty() && hTags.size <= 3) {
                sb.append("这 ").append(diskTail.lines.size).append(" 行只来自 ")
                    .append(hTags.entries.joinToString("、") { "${it.key}(${it.value}行)" })
                    .append("——同进程在这个时间窗里只写了这些，不是说崩溃前只有这些动作。\n")
            }
        } else if (diskTail.skippedNoise > 0) {
            // 磁盘里其实有同 pid 的更早行，只是全被判成界面噪声跳过了。
            // 这时再说「磁盘里没有更早的同 pid 行」就是假陈述，必须照实说。
            sb.append("前因：磁盘里有 ").append(diskTail.skippedNoise)
                .append(" 行同进程的更早记录，但全是界面噪声（evt/input_focus 这类切前后台的焦点变化），")
                .append("与崩溃无关，已跳过——所以下面没有 H 前缀的前因行。")
                .append("要连它们一起看用 search_logs 按 pid 查。\n")
        } else {
            sb.append("前因：磁盘日志里没有更早的同 pid 行（没开启落盘，或那段已被滚动删除），")
            sb.append("下面只有还在内存窗口内的前因。\n")
        }
        sb.append("─".repeat(40)).append('\n')
        sb.append(dropTrailingBlankBody(full.text))
        return sb.toString()
    }

    // ── search_logs ──────────────────────────────────────────

    private fun searchLogs(a: JSONObject): String {
        // query 传成对象/数组时，JSONObject.optString 会把 JSON 文本原样吐出来，
        // 于是 `{"a":1}` 被当成普通关键词去匹配正文——回一句「没有命中」，
        // 读起来像「查过了但没有」，实际是参数类型压根不对。
        val qv = a.opt("query")
        if (qv != null && qv !is String) {
            return "query 必须是字符串：收到的是 ${qv.javaClass.simpleName}。" +
                "把条件写成一句文本，例如 query:\"level:e\" 或 query:\"tag:AndroidRuntime & level:e\"。"
        }
        val raw = (qv as? String)?.trim().orEmpty()
        if (raw.isEmpty()) return "query 不能为空。用 `is:crash`、`tag:AndroidRuntime`、`level:e` 这类表达式。"

        val prog = try {
            QuerySyntax.parseOrThrow(raw)
        } catch (e: QuerySyntax.ParseException) {
            return "查询语法解析失败：${e.message}\n" +
                "支持的写法：tag: / tag~:（正则匹配 tag）/ message: / level: / pid: / package: / " +
                // is: 的具体取值不再在这里展开：解析器在取值非法时已经逐个给出可选值，
                // 两处都列一遍是 20 个字乘二。这里只交代它管什么。
                "is:（崩溃/堆栈类筛选）/ age:（30s/10m/2h/1d）；" +
                "取反用 - 前缀，与用 & 、或用 | 、可用括号。"
        }

        val wantLimit = intArg(a, "limit", 50)
        val limit = wantLimit.coerceIn(1, MAX_LINES_PER_CALL)
        val rawOffset = intArg(a, "offset", 0)
        val offset = rawOffset.coerceAtLeast(0)
        val redactOn = boolArg(a, "redact", true)

        // 参数被夹掉的说明必须在**每条** return 路径上都出现。
        // 1.6.50 把它们拼在成功分支的 sb 里，于是实测窗口只有 10 行时，
        // limit=0 / limit=-5 / offset=-2 / redact=false 四次调用全都只回
        // 「这个条件在当前窗口里一条都不成立」，一句提示都没有——
        // 参数被悄悄改掉这件事，在 0 命中时反而最需要说。
        val notes = StringBuilder()
        if (!redactOn) {
            notes.append("注意：redact=false，本次输出没有脱敏（原始 URL / 路径 / 长标识会原样带出）。\n")
        }
        if (wantLimit < 1) {
            notes.append("注意：limit=").append(wantLimit)
                .append(" 不是正数，已按 1 处理（想看更多就传 2..").append(MAX_LINES_PER_CALL).append("）。\n")
        }
        if (rawOffset < 0) {
            notes.append("注意：offset=").append(rawOffset).append(" 是负数，已按 0 处理。\n")
        }
        if (wantLimit > MAX_LINES_PER_CALL) {
            // 不写「已按上限截断」：实测 limit=999 时命中只有 176 行，压根没截断，
            // 而输出照样说「已按上限截断」，调用方会以为后面还有 800 行没给。
            notes.append("注意：你要的 limit=").append(wantLimit).append("，单次最多给 ")
                .append(MAX_LINES_PER_CALL).append(" 行，超出部分不会返回。\n")
        }
        // 通道被系统限制时，「0 命中」有两个完全不同的含义，必须点明是哪一个。
        AppGraph.logChannelBlockHint?.let {
            notes.append(
                "注意：当前日志通道被系统限制（系统正在丢弃/加密日志输出），" +
                    "0 命中不代表目标没打日志、没崩溃；结论与开法见 loglens_status 的 log_channel_note。\n"
            )
        }
        // `level:i|w` 里的 `w` 是裸字面量（按正文匹配），不是 level:w。
        // 真机实测 `level:i|w` 命中整窗 2483 行，而单独查 `level:w` 是 0 行——两者完全不是一回事。
        val bareLevel = Regex("""(?:\||\(|\s|^)([vVdDiIwWeEfF])(?=$|[|)&])""").find(raw)
        if (bareLevel != null && Regex("""(?:^|[\s&|(])-?level:""").containsMatchIn(raw)) {
            notes.append("注意：查询里有单个级别字母 `").append(bareLevel.groupValues[1])
                .append("`，它被当成普通关键词（按正文匹配）在搜，不是 `level:")
                .append(bareLevel.groupValues[1].lowercase()).append("`。")
                .append("要按级别或写成 level:i|level:w，或 (level:i|level:w)。\n")
        }
        // age 传负数（age:-5m）等于「未来这段时间内」，逻辑上一条都命中不了，
        // 但回包只说「0 命中」，读的人会以为这段时间真的没日志。
        val negAge = Regex("""(?:^|[\s&|(])age:\s*-\d""").find(raw)
        if (negAge != null) {
            notes.append("注意：age 给了负值（`").append(negAge.value.trim().trimStart('&', '|', '(', ' '))
                .append("`），那是「未来这段时间」，必然 0 命中。要往前收窄就写 age:5m / age:2h。\n")
        }
        // pid:0 命中的是「pid 解析不出来」的行（events 行、没有 pid 前缀的行），不是全部进程。
        val pidZero = Regex("""(?:^|[\s&|(])pid:\s*0(?:$|[\s&|)])""").find(raw)
        if (pidZero != null) {
            notes.append("注意：pid:0 匹配的是 pid 解析不出来的行（events 行、没有 pid 前缀的行），" +
                "不是「所有进程」或「pid 未知的也全算」。要按进程筛就给真实 pid。\n")
        }
        val noteText = notes.toString()

        // 本应用这一条 pid→包名不靠 ps：进程 pid 在本次运行内固定，每次现钉一次最省心。
        runCatching {
            appContext?.let { AppGraph.procs.bindSelf(android.os.Process.myPid(), it.packageName) }
        }
        val procMap = runCatching { AppGraph.procs.snapshot() }.getOrDefault(emptyMap())
        // 除了本应用，pid→包名表里还有没有别人的进程。没有的话 `package:` 只能匹配本应用，
        // 0 命中要按这个说清，不能让调用方读成「目标应用一条日志都没打」。
        val foreignProcs = runCatching { AppGraph.procs.foreignCount() }.getOrDefault(0)
        // `package:` 在自授权通道下一直是假否定：pid→包名表里只有本应用自己，
        // 而窗口里明明全是目标应用的行走。日志行自带 uid（liblog 帧头），
        // 这里按查询里点名的包名向 PackageManager 要 uid，反查表交给过滤器，
        // 不再依赖 ps —— 实测这就把「498 行 SystemUI，package:com.android.systemui 却 0 命中」修掉。
        val uidToPkg = HashMap<Int, String>(4)
        runCatching {
            val pm = ctx().packageManager
            Regex("""(?:^|[\s&|(])-?(?:package|pkg|app|process|proc):([^\s&|()]+)""")
                .findAll(raw).map { it.groupValues[1].trim('"', '\'', ',') }.toSet()
                .forEach { n ->
                    runCatching { pm.getPackageUid(n, 0) }.getOrNull()?.let { u ->
                        if (u > 0) uidToPkg[u] = n
                    }
                }
        }
        val env = QuerySyntax.Env(
            procNames = procMap,
            nowMs = System.currentTimeMillis(),
            caseSensitive = false,
            uidToPkg = uidToPkg
        )
        // snapshot 是新→旧；过滤按时间正序更符合「从头往后看」的直觉
        val window = AppGraph.logs.snapshot().asReversed()
        // 崩溃本体单独留了一份、不在滑动窗口里，原来只搜窗口，于是 is:crash 在
        // 「内存里 7 组崩溃、161 行保留区」的情况下照样回「没有命中」——这是假否定，
        // 而且是最坏的一种：它会让调用方以为「根本没崩」。候选集并上保留区。
        val kept = AppGraph.logs.crashKept()
        // evt 行同样单独留了一份：整机模式下主窗口只有几十毫秒的寿命，
        // evt 进来就被冲掉，`tag:evt/...` 于是永远 0 命中（真机 16 秒 59 万行 evt 全被冲走）。
        // 这里并上 evt 保留区，写清来源，别让调用方以为这些行还在滑动窗口里。
        val evtKept = AppGraph.logs.evtKept()
        val all = (kept + evtKept + window).distinctBy { it.id }.sortedBy { it.id }
        // 只在**这条查询真的关心 evt** 时才提这件事：原来无条件挂在每个结果后面，
        // 连 `level:e`、`pid:0` 这种与事件无关的查询也刷一句「evt 行来自保留区」，
        // 属于纯噪声，反而盖住了真正的重点。
        val queriesEvt = raw.contains("evt", ignoreCase = true)
        val evtNote = if (queriesEvt && evtKept.isNotEmpty()) {
            if (window.any { it.tag.startsWith("evt/") }) ""
            else "提示：本次候选集里 evt 行来自 events 保留区（${evtKept.size} 条），" +
                "它们已经滚出滑动窗口——整机模式下窗口只有几十毫秒的寿命，不是 events 没采到。\n"
        } else ""
        if (all.isEmpty()) {
            return noteText + "内存窗口是空的：还没开始采集，或者刚清空过缓冲。先调 loglens_status。"
        }

        // 按时间倒序（近 → 远）。
        // 原来是从旧到新遍历、take(limit) 取前 N 条，于是 `level:w limit 4`
        // 在「窗口 5000 行 + 崩溃保留区 168 行」的情况下先吐 12-29 的旧崩溃，
        // 调用方要的「最近的 W」一条都看不到。id 是全局单调递增的，
        // 倒序遍历就等于按发生时间从近到远。
        // 不能按 id 倒序当时间倒序：all 是「窗口 + 崩溃保留区 + events 保留区 + 前因环」拼起来的，
        // 历史回填/events 回放的旧行拿到的是更大的 id。实测单应用采京东时，「最新一行」返回的是
        // 14:24 的旧行（id 最大），而窗口最新一行其实是 22:23——文案却写着「按时间从近到远」。
        val hits = ArrayList<LogEntry>()
        for (e in all) {
            if (prog.eval(e, env)) hits.add(e)
        }
        hits.sortWith(
            compareByDescending<LogEntry> { CrashEpisodes.parseTime(it.time) ?: 0L }
                .thenByDescending { it.id }
        )
        // events 没在读时，`tag:evt/...` 必然 0 命中，而原来的文案把原因归到
        // 「窗口已满、旧行被挤出去了」，让调用方去改查询条件——方向完全错了。
        // 真机现场：buffers 明明写了 events，read_diag 的 -b 里没有 events，
        // 窗口一条 evt 都没有，查 tag:evt/wm_ 得到的却是「窗口轮转太快」。
        val evtHint = if (raw.contains("evt") && window.none { it.tag.startsWith("evt/") } &&
            LogcatEngine.Diag.eventsState != "running"
        ) {
            "注意：events 缓冲这一轮没在读（" +
                LogcatEngine.Diag.eventsWhy.ifBlank { "读线程没起来，没留下原因" } +
                "），所以窗口里不会出现 evt/ 行——`tag:evt/...` 0 命中不是被挤出去了，" +
                "也不是 events 里没这条。要看生命周期事件先用 timeline（它退回实时 dump events 尾部）。\n"
        } else ""

        if (hits.isEmpty()) {
            // 原来的尾巴是无条件追一句「崩溃相关的可以用 is:crash」：
            // 对 `regex:abc` 这种查询完全是驴唇不对马嘴，而且它把事情说成
            // 「只是没找对写法」，掩盖了「这个窗口里确实一条都没有」。
            // 只有查询本来就跟崩溃无关时才给这条备选。
            // 原来只要查询里没有 `is:` 就无条件推 is:crash ——
            // 实测 `age:30s & level:w`、`package:dev.loglens` 这种查询后面也挂这句，
            // 完全不相干。只有**纯关键词**（压根没写过滤条件）时才给这个备选。
            val tail = if (raw.contains(":")) {
                // 提示里点的过滤项必须来自**这次查询实际用到**的那些。
                // 原来固定写「去掉 age:/level:/package: 之类」，实测查的是
                // `is:crash & tag:evt`，一个都对不上——等于给了一条没法执行的建议。
                val used = Regex("""(?:^|[\s&|(])(-?)([A-Za-z~]+):""")
                    .findAll(raw)
                    .map { (it.groupValues[1] + it.groupValues[2] + ":") }
                    .distinct()
                    .toList()
                // 已经给过专向解释（负 age、pid:0、evt 没在读）时，通用建议就成了误导：
                // 实测 `age:-5m` 已经说清「负值是未来、必然 0 命中」，后面又追一句
                // 「去掉 age: 里的一个再试」——照做只会更错。
                val hasSpecific = negAge != null || pidZero != null || evtHint.isNotEmpty()
                val hint = if (used.isEmpty()) "换个更宽的条件"
                else "去掉 ${used.joinToString(" 或 ")} 里的一个再试"
                // 「窗口只有 10 行」在窗口没填满时是假象：容量是 cap，10 行只是还没攒起来。
                // 原来一律说「窗口只有 N 行、还一直在滚」，实测刚启动时给出的是
                // 「窗口只有 10 行、还一直在滚」——10 行不会「一直滚」，它是在等日志进来。
                val cap = AppGraph.logs.capacity
                // 「窗口满了就轮转很快」这句话在旧版本上是纯误导：真机 1.6.103 实测
                // window 满 5000 行、uid 10081 已经收进来 2.5 万行，但窗口最新一行停在 22:37
                // （当时 22:40，滞后 167 秒），`age:2m` 命中 0——原因是熄屏/后台静默档把新行拦在
                // 窗口外，窗口里是「半小时前那一段」，根本不是被新行挤掉了。
                // 现在先看窗口最新一行落后多少：落后就说落后，别再归因到轮转速度。
                val newestMs = window.maxOfOrNull { CrashEpisodes.parseTime(it.time) ?: 0L } ?: 0L
                val lagSec = if (newestMs > 0L) ((System.currentTimeMillis() - newestMs) / 1000).coerceAtLeast(0L) else -1L
                val newestText = window.maxByOrNull { CrashEpisodes.parseTime(it.time) ?: 0L }?.time.orEmpty()
                if (lagSec >= 60L) {
                    return "这个条件在当前窗口里一条都不成立。" +
                        "注意：窗口里最新一行是 $newestText，比现在落后 $lagSec 秒——这是采集窗口没跟上（旧版本熄屏/后台会停喂窗口），" +
                        "不是过滤条件的问题，也不是「被新行挤掉了」。先看 loglens_status 的 read_diag（scanned 是否在涨）、quiet_now、historical_rows_skipped。\n"
                }
                val sizeNote = if (window.size < cap) {
                    "窗口还没填满（当前 ${window.size} 行 / 容量 $cap 行）：刚启动或日志量很小，再多等几秒"
                } else {
                    "窗口已满（$cap 行）且轮转很快：旧行被挤出去了"
                }
                // 负 age / pid:0 / events 没在读这三种已经有专向解释了：再加「再多等几秒」
                // 或「换个更宽的条件」都是错的建议——等再久、放宽条件也不会命中。
                if (hasSpecific) {
                    "这个条件在当前窗口里一条都不成立。" +
                        (if (window.size >= cap) "窗口已满（$cap 行）且轮转很快：旧行被挤出去了。" else "")
                } else "这个条件在当前窗口里一条都不成立。$sizeNote，$hint。"
            } else {
                "窗口里没有包含 `$raw` 的行。想直接看崩溃可以用 `is:crash`，或调 list_crashes 看有哪些崩溃组。"
            }
            // `package:` / `process:` 的判据原来是 pid→包名表。这张表在自授权通道下只有本应用一条
            // （ps 以本应用 uid 跑，列不出别人的进程），于是查别人的包名会 0 命中，
            // 而输出只说「没有命中」——读起来就是「那个应用没打日志」，属于假否定。
            // 1.6.110 起 `package:` 多了一条路：行自带 uid → 包名（查 UID 时现问 PackageManager）。
            // 所以文案必须分开说，否则「按 pid 表匹配」这句会把真正的原因指错。
            val needsPkgKey = Regex("""(?:^|[\s&|(])-?(package|pkg|app):""").containsMatchIn(raw)
            val needsProcKey = Regex("""(?:^|[\s&|(])-?(process|proc):""").containsMatchIn(raw)
            val uidResolved = uidToPkg.keys.toList()
            val pkgNote = if (!needsPkgKey) "" else {
                if (uidResolved.isEmpty()) {
                    "注意：`package:` 这次没把包名解析成 uid（PackageManager 不认这个包名，或者被包可见性挡住了），" +
                        "只能退回 pid→包名表，而当前通道的表里只有本应用自己（${procMap.size} 条）。" +
                        "这不代表目标应用没打日志。\n"
                } else {
                    "说明：`package:` 是按「行自带 uid → 包名」查的（本次把 ${
                        uidToPkg.size
                    } 个包名解析成了 uid：${uidResolved.joinToString(",")}），pid→包名表只是兜底；" +
                        "行里 uid 为 -1 的（hdr<24 的帧、续行）认不出包名，会被当成不命中。\n"
                }
            }
            val procNote = if (!needsProcKey) "" else {
                "注意：`process:` / `proc:` 只按 pid→包名表匹配" +
                    "（当前表里 ${procMap.size} 条，其中非本应用 $foreignProcs 个）。" +
                    "自授权通道下 ps 看不全别人的进程，所以它查别人常常 0 命中，不说明对方没打日志；" +
                    "按应用筛请改用 `package:`，按进程筛可用行首括号里的 `pid:`。\n"
            }
            val hintBlock = pkgNote + procNote

            // 写了冒号但一个字段都没认出来：解析器会把整串当普通关键词去匹配正文，
            // 于是「乱写:::」这种回的是「没有命中」，读起来像「查过但没有」，
            // 实际是「这句话根本没被当成条件」。
            val KNOWN_KEYS = setOf(
                "tag", "tag~", "tag=", "message", "level", "pid", "tid",
                "package", "pkg", "app", "process", "proc", "is", "age", "time"
            )
            val tokenKeys = Regex("""(?:^|[\s&|(])-?([A-Za-z~=]+):""").findAll(raw)
                .map { it.groupValues[1] }.toList()
            val unknownKeys = tokenKeys.filter { it !in KNOWN_KEYS }
            val fieldHint = if (unknownKeys.isNotEmpty()) {
                // 以前只有「冒号前面不是字母」才会提示（`14:24` 会提示），
                // 而把字段名拼错成 `pakcage:xxx` 这种反而一声不响地当普通关键词搜，
                // 0 命中读起来就是「查过、确实没有」。拼错要明说。
                "注意：没认出 `" + unknownKeys.joinToString("`, `") +
                    ":` 这个过滤项，整串被当成普通关键词去匹配正文了。" +
                    "支持的是：tag: / tag~: / message: / level: / pid: / package: / is: / age:。\n"
            } else if (raw.contains(":") && tokenKeys.isEmpty()) {
                "注意：这句里有冒号，但没认出任何过滤字段，整串被当成普通关键词去匹配正文了。" +
                    "想按字段筛要写 tag: / tag~: / message: / level: / pid: / package: / is: / age:。\n"
            } else ""
            // `pid:` 在 events 行上永远命中 0：events 由 system_server 写出，行首括号里是系统 pid，
            // 不是目标应用的 pid。真机实测 `pid:10461` 0 命中，而同一个包里 tag:evt 有 871 行。
            val pidHint = if (Regex("""(?:^|[\s&|(])-?pid:""").containsMatchIn(raw) &&
                window.any { it.tag.startsWith("evt/") }
            ) {
                "注意：窗口里有 evt/ 事件行，但它们的 pid 是写出事件的服务（system_server），" +
                    "不是目标应用的 pid，所以 `pid:` 筛不到它们。要按包查事件用 tag:evt，或在 timeline 里按 package 看。\n"
            } else ""
            return fieldHint + pidHint + evtHint +
                "窗口 ${window.size} 行 + 崩溃保留区 ${kept.size} 行 + events 保留区 ${evtKept.size} 行里没有命中 `$raw`。\n" +
                noteText + evtNote + hintBlock + tail
        }

        val page = hits.drop(offset).take(limit)
        if (page.isEmpty()) {
            // 只说「越界了」不够用：调用方还得自己猜能取到哪。
            // 窗口是流式的，hits.size 每次调用都可能变，所以给出**这一次**的有效范围。
            return noteText + if (hits.isEmpty()) {
                "命中 0 行，没有可翻的页。"
            } else {
                "命中 ${hits.size} 行，但 offset=$offset 已经越过末尾。" +
                    "这次能用的 offset 是 0..${hits.size - 1}（一次最多 ${MAX_LINES_PER_CALL} 行）。"
            }
        }

        val sb = StringBuilder(1024)
        sb.append("窗口 ").append(window.size).append(" 行 + 崩溃保留区 ").append(kept.size)
            .append(" 行 + events 保留区 ").append(evtKept.size)
            .append(" 行，命中 ").append(hits.size).append(" 行（按时间从近到远）")
        sb.append("；本次返回第 ").append(offset + 1).append("–").append(offset + page.size).append(" 条")
        if (offset + page.size < hits.size) {
            sb.append("（未完，用 offset=").append(offset + page.size).append(" 继续）")
        }
        sb.append("：\n")
        sb.append(noteText)
        if (evtNote.isNotEmpty()) sb.append(evtNote)
        if (offset > 0) {
            // 翻页的隐性坑：窗口每秒都在滚，新行不断从前面挤进来，
            // 同一个 offset 两次调用指到的不是同一批行。实测「命中 N 行」在一次翻页里
            // 从 221 掉到 166，page 2 会跟 page 1 有重叠。翻页时得说清。
            sb.append("注意：窗口在滚，offset 是「此刻命中的第几条」，翻页之间会有重复或漏行；" +
                "要精确取一段请用 age:10m 这种时间条件把范围收窄。\n")
        }

        var total = 0
        var cut = false
        var shown = 0
        for (e in page) {
            val line = if (redactOn) Redact.redact(format(e)) else format(e)
            val trimmed = if (line.length > MAX_LINE_CHARS) line.take(MAX_LINE_CHARS) + " …[截断]" else line
            sb.append("L").append(e.id).append(" | ").append(trimmed).append('\n')
            shown++
            total += trimmed.length
            if (total > MAX_TOTAL_CHARS) {
                cut = true
                break
            }
        }
        if (cut) {
            // 开头已经写了「本次返回第 a–b 条」，但体积上限一到就提前 break，
            // 实际只给了 a..a+shown 那一段。不改口径的话，调用方会以为全都拿到了。
            sb.append("…[本次输出已达体积上限：实际只给了上面 ").append(shown)
                .append(" 行（第 ").append(offset + 1).append("–").append(offset + shown)
                .append(" 条），不是 ").append(page.size)
                .append(" 行。缩小 limit 或加更严格的过滤条件再翻页]")
        }
        // 窗口覆盖多长时间必须写出来：整机模式下 5000 行只够零点几秒，
        // 实测从 search_logs 拿到 id 到调 get_context 中间隔了 16 秒，那行已经被挤出去了。
        // 只说「可直接用于 get_context」而不给时间预算，等于给了一个会失效的承诺。
        // 跨度必须只按**内存窗口**算：候选集是 window + 崩溃保留区 + events 保留区，
        // 后两者的行可能是几十小时前的历史。原来拿合并后的列表算，真机实测
        // 3162 行的窗口被写成「只覆盖约 259446.3 秒」（≈72 小时），而它实际只有十几秒——
        // 这个数字是给人判断「拿到 id 后还有多少时间」用的，错了就完全失去意义。
        val spanSec = spanSecondsOf(window)
        sb.append("\n每行开头的 Lnn 是全局行 id，可直接用于 get_context({id:nn})，")
        sb.append("和手机列表里同一条的编号一致。\n")
        if (spanSec != null) {
            // 只报「覆盖约 N 秒」会被读成「这是一段连续时间」：真机实测窗口里混进 2 行
            // events 回放的 14:24 旧事件时，同一句话变成「覆盖约 31713.7 秒」（8.8 小时），
            // 而实际实时部分只有一分半。把最早/最新两行一起写出来，读的人自己就能看出有没有夹旧行。
            val oldestText = window.minByOrNull { CrashEpisodes.parseTime(it.time) ?: Long.MAX_VALUE }?.time.orEmpty()
            val newestText = window.maxByOrNull { CrashEpisodes.parseTime(it.time) ?: 0L }?.time.orEmpty()
            sb.append("注意：这 ").append(window.size).append(" 行内存窗口里最早一行 ").append(oldestText)
                .append("、最新一行 ").append(newestText)
                .append("（相差约 ").append(String.format(java.util.Locale.US, "%.1f", spanSec))
                .append(" 秒），窗口每秒都在滚——要取上下文就趁现在，")
                .append("崩溃本体在崩溃保留区里不受影响。")
        }
        return sb.toString()
    }

    // ── get_context ──────────────────────────────────────────

    private fun getContext(a: JSONObject): String {
        // search_logs / get_crash 打印出来的是「L1418901」，而这里原样 optLong 只会得到 0，
        // 于是调用方把工具自己生成的 id 复制回来却被告知「id 必须是 Lnn 里的 nn」——
        // 实测就是这么撞上的：格式不是用户写错，是我们自己的输出口径和输入口径不一致。
        val rawId = idArg(a, "id")
        val id = rawId.removePrefix("L").removePrefix("l").removePrefix("#")
            .toLongOrNull() ?: 0L
        if (id <= 0L) {
            // 0 和负数能解析成数字，只是不合法。原来和「解析不出来」用同一句，
            // 收到 `-7` 会被说成「解析不出行号」，读起来像格式问题，实际是值域问题。
            // 完全没传时 rawId 是空串，原来会打成「收到 ``（解析成 0）」——两个空引号。
            if (rawId.isEmpty()) {
                return "没传 id。用 search_logs / list_crashes / get_crash 输出里行首的 Lnn，" +
                    "例如 get_context({id:1418901})；带 L 一起复制也行。"
            }
            return "id 必须是正整数：收到 `$rawId`（解析成 $id）。" +
                "行 id 从 1 开始，L1 是最早那一行。可用 search_logs / get_crash 输出里行首的 " +
                "Lnn（原样带 L 复制也行），或纯数字。"
        }
        // 负数是「给了但写错」，静默夹成 0 会让调用方以为「前后各 0 行是我要的」。
        val rawBefore = intArg(a, "before", 30)
        val rawAfter = intArg(a, "after", 30)
        if (rawBefore < 0 || rawAfter < 0) {
            throw IllegalArgumentException(
                "before / after 不能是负数：收到 before=$rawBefore after=$rawAfter。取几行就写几（0~200）。"
            )
        }
        val before = rawBefore.coerceIn(0, 200)
        val after = rawAfter.coerceIn(0, 200)
        // 超 200 原来静默夹：传 before=500 只拿到 200 行，调用方会以为「这行前面本来就只有 200 行」。
        val redactOn = boolArg(a, "redact", true)
        val rangeNote = buildString {
            if (rawBefore != before) append("注意：before=$rawBefore 超出 0..200，已按 $before 处理。\n")
            if (rawAfter != after) append("注意：after=$rawAfter 超出 0..200，已按 $after 处理。\n")
            // redact=false 必须明说：原始路径 / 长标识会原样带出，调用方要知道自己拿到的是未脱敏文本。
            // search_logs 早就有这句，get_context 一直没有——同一个参数在两个工具里行为提示不一致。
            if (!redactOn) append("注意：redact=false，本次输出没有脱敏（原始路径 / 长标识会原样带出）。\n")
        }

        val all = AppGraph.logs.snapshot().asReversed()
        val idx = all.indexOfFirst { it.id == id }
        if (idx < 0) {
            // 整机模式下每秒能进上千行，5000 行窗口只够一两秒；光说「可能被挤掉」，
            // 调用方会以为是自己 id 写错了。给出当前窗口的 id 区间和行数，让它能立刻自检。
            val oldest = all.firstOrNull()?.id ?: 0L
            val newest = all.lastOrNull()?.id ?: 0L
            val kept = AppGraph.logs.crashKept()
            val kIdx = kept.indexOfFirst { it.id == id }
            if (kIdx >= 0) {
                // 崩溃本体单独留了一份，不在滑动窗口里；能在这里找到就别再报「没有」。
                // 取前因必须按「同一 pid + 时间贴近」挑，不能按数组位置切：
                // 保留区是把多组崩溃首尾相接塞在一起的，位置相邻的两行可能隔着 28 分钟、
                // 属于完全不同的另一个崩溃。实测 L11873（FGS 崩溃头）的 before=2 拿到的
                // 是 L11579/L11580——那是 00:52 那次 SIGSEGV 的 DEBUG 行，
                // 当成「崩溃前因」递出去，等于给了一条会把人带偏的假证据。
                val anchor = kept[kIdx]
                // 第一优先：同一次崩溃的**本体**。本体天然首尾相接，而且一条 native 崩溃里
                // 每行 pid 都不一样（F/libc 是 29717、F/DEBUG 是 31229、at 帧又是别的 tid），
                // 只按 pid 分账会把本体自己也滤掉——实测 before=15 回「0 行邻居」，
                // 而它的本体明明有 5 行紧邻着；这属于另一种假否定。
                val group = runCatching { CrashEpisodes.scan(kept) }
                    .getOrNull()?.firstOrNull { kIdx >= it.from && kIdx <= it.to }
                val lo = group?.from ?: kIdx
                val hi = group?.to ?: kIdx
                val bodyBefore = (maxOf(lo, kIdx - before) until kIdx).toList()
                val bodyAfter = (kIdx + 1..minOf(hi, kIdx + after)).toList()
                // 第二优先：本体不吃满额度时，才用「同 pid + 12 秒内」的邻居补齐，
                // 而且绝不能越出本体所在的那一组——跨组的行属于另一次崩溃，一律不当前因。
                val anchorMs = CrashEpisodes.parseTime(anchor.time) ?: 0L
                val sameProc: (Int) -> Boolean = { i ->
                    val e = kept[i]
                    e.id != anchor.id && anchor.pid > 0 && e.pid == anchor.pid &&
                        (anchorMs <= 0L ||
                            Math.abs((CrashEpisodes.parseTime(e.time) ?: anchorMs) - anchorMs) <=
                            12_000L)
                }
                val remainBefore = before - bodyBefore.size
                val remainAfter = after - bodyAfter.size
                val extraBefore = if (remainBefore > 0) {
                    (maxOf(0, lo - 200) until lo).filter(sameProc).takeLast(remainBefore)
                } else emptyList()
                val extraAfter = if (remainAfter > 0) {
                    (hi + 1..minOf(kept.lastIndex, hi + 200)).filter(sameProc).take(remainAfter)
                } else emptyList()
                val pickedIdx = (extraBefore + bodyBefore + kIdx + bodyAfter + extraAfter).sorted()
                val from = pickedIdx.first()
                val to = pickedIdx.last()
                val dropped = (before + after) - (pickedIdx.size - 1)
                val sb2 = StringBuilder(512)
                sb2.append(rangeNote)
                sb2.append("这一行不在滑动窗口里，但在崩溃保留区（第 ")
                    .append(kIdx + 1).append('/').append(kept.size).append(" 行）。\n")
                if (group != null) {
                    sb2.append("分账口径：这次崩溃本体共 ").append(hi - lo + 1)
                        .append(" 行，先给本体里的相邻行；本体不够才补「同 pid + 12 秒内」的邻居，")
                        .append("跨到别的崩溃段的行一律不作为前因。\n")
                }
                if (dropped > 0) {
                    sb2.append("注意：本体 + 同进程同时间窗里只凑到 ")
                        .append(pickedIdx.size - 1).append(" 行邻居，")
                        .append("不够你要的 ").append(before + after)
                        .append(" 行——省略的 ").append(dropped)
                        .append(" 行属于别的进程或别的崩溃段，不当作前因。\n")
                }
                sb2.append("下面是 ").append(kept[from].time).append(" → ").append(kept[to].time)
                    .append(" 的 ").append(pickedIdx.size).append(" 行，命中行前标 `>>`：\n")
                for (i in pickedIdx) {
                    val e = kept[i]
                    var line = if (redactOn) Redact.redact(format(e)) else format(e)
                    if (line.length > MAX_LINE_CHARS) line = line.take(MAX_LINE_CHARS) + " …[截断]"
                    sb2.append(if (i == kIdx) ">> L" else "   L").append(e.id).append(" | ")
                        .append(line).append('\n')
                }
                return sb2.toString()
            }
            // evt 保留区和崩溃保留区一样是「单独留的一份」：search_logs 会把它们并进候选集
            // 并把 L 编号返回，但这里原来只查窗口和崩溃保留区，于是 evt 行的 id
            // 一律被告知「被挤出去了」——是我们自己给的 id，却说自己没有，属于假否定。
            val evt = AppGraph.logs.evtKept()
            val eIdx = evt.indexOfFirst { it.id == id }
            if (eIdx >= 0) {
                val lo = (eIdx - before).coerceAtLeast(0)
                val hi = (eIdx + after).coerceAtMost(evt.lastIndex)
                val sb2 = StringBuilder(512)
                sb2.append(rangeNote)
                sb2.append("这一行不在滑动窗口里，但在 events 保留区（第 ")
                    .append(eIdx + 1).append('/').append(evt.size).append(" 行）。\n")
                sb2.append("口径：events 保留区是单独留的一份 evt/ 行，和滑动窗口不是同一份数据；")
                sb2.append("这里的 before/after 按保留区里的相邻行取，所以是「事件意义上的前后」，")
                sb2.append("不是同一时刻的完整进程日志。要同一时刻的全部行，用 search_logs 按 pid 或 age 收窄后再取。\n")
                sb2.append("下面是 ").append(evt[lo].time).append(" → ").append(evt[hi].time)
                    .append(" 的 ").append(hi - lo + 1).append(" 行，命中行前标 `>>`：\n")
                for (i in lo..hi) {
                    val e = evt[i]
                    var line = if (redactOn) Redact.redact(format(e)) else format(e)
                    if (line.length > MAX_LINE_CHARS) line = line.take(MAX_LINE_CHARS) + " …[截断]"
                    sb2.append(if (i == eIdx) ">> L" else "   L").append(e.id).append(" | ")
                        .append(line).append('\n')
                }
                return sb2.toString()
            }
            // 空窗口时 oldest/newest 都是 0，原来会输出「比窗口最新的一行（L0）还新」——
            // 窗口里根本没有 L0，这句话是凭空造出来的方向判断。
            if (all.isEmpty()) {
                return rangeNote + "内存窗口和崩溃保留区都是空的：还没开始采集，或者刚清空过缓冲，" +
                    "所以没有 id=${idArg(a, "id").ifEmpty { id.toString() }} 这一行。先调 loglens_status 看 capturing。"
            }
            val rawId = idArg(a, "id")
            val shown = if (rawId.isNotEmpty()) rawId else "L$id"
            val where = when {
                id < oldest -> "它比窗口最老的一行（L$oldest）还早，已经被挤出去了"
                id > newest -> "它比窗口最新的一行（L$newest）还新——可能不属于这个服务（别的设备/别的会话的 id）"
                else -> "当前窗口是 L$oldest ~ L$newest，没有这个 id"
            }
            val span = spanSecondsOf(all)
            // all 是 snapshot().asReversed()，即**旧→新**升序。
            // 原来按「新→旧」写了 last 当 oldest、first 当 newest，
            // 实测输出成「01:16:04 → 01:15:28」——右边比左边更早，读起来像时光倒流。
            val oldestTime = all.first().time
            val newestTime = all.last().time
            return "窗口和崩溃保留区里都没有 id=$id 这一行：$where。\n" +
                "当前窗口 ${all.size} 行只覆盖 " +
                (span?.let { String.format(java.util.Locale.US, "%.1f 秒", it) } ?: "极短一段") +
                "（$oldestTime → $newestTime），出了这个区间就查不到了。\n" +
                "要前因就趁早查；崩溃本体在崩溃保留区里单独留了一份，不会被挤掉。\n" +
                // 原来这里不管什么模式都写「整机模式下滚得很快」，单应用模式下也在这么说，
                // 用户按它去「改成单应用」等于照着错建议操作。
                if (CaptureController.currentArgs()?.globalMode == true) {
                    "整机模式行密度高，想覆盖更长时间只能缩小目标（start_capture 显式传 global_mode:false，或干脆不传）。"
                } else {
                    "当前是单应用模式，窗口只收目标 uid 的行；滚得快是因为这个应用本身刷得勤，" +
                        "要更长的上下文就把采集目标再缩小（只抓一个包，别加 global_mode），或趁早取走。"
                }
        }
        val from = (idx - before).coerceAtLeast(0)
        val to = (idx + after).coerceAtMost(all.lastIndex)
        val sb = StringBuilder(512)
        sb.append(rangeNote)
        sb.append("窗口内第 ").append(idx + 1).append("/").append(all.size).append(" 行，")
            .append("下面是 ").append(all[from].time).append(" → ").append(all[to].time)
            .append(" 的 ").append(to - from + 1).append(" 行，命中行前标 `>>`：\n")
        // 窗口把 events 回放的历史和实时 main 行混在一起，行号相邻不等于时间相邻：
        // 真机实测 31 行「上下文」跨了 26 分钟。不标出来的话，读的人会当成同一段。
        var prevMs = 0L
        var gaps = 0
        for (i in from..to) {
            val e = all[i]
            val ms = CrashEpisodes.parseTime(e.time)
            if (prevMs > 0L && ms > 0L) {
                val d = ms - prevMs
                if (d > 60_000L || d < -1_000L) {
                    sb.append("   ⋯ 与上一行相差 ")
                        .append(if (d < 0) "倒退 " else "")
                        .append(String.format(java.util.Locale.US, "%.0f 秒", kotlin.math.abs(d) / 1000.0))
                        .append("（窗口混了历史回填，行号相邻不等于时间相邻）\n")
                    gaps++
                }
            }
            if (ms > 0L) prevMs = ms
            var line = if (redactOn) Redact.redact(format(e)) else format(e)
            if (line.length > MAX_LINE_CHARS) line = line.take(MAX_LINE_CHARS) + " …[截断]"
            sb.append(if (i == idx) ">> L" else "   L").append(e.id).append(" | ").append(line).append('\n')
        }
        if (gaps > 0) {
            sb.append("说明：上面有 $gaps 处时间断点，说明这段不是连续时间流。")
                .append("要真正的「同一时刻前后文」用 search_logs 加 age:30s 收窄，再逐条 get_context。\n")
        }
        return sb.toString()
    }

    // ── 控制组实现 ───────────────────────────────────────────

    /** 当前正在采集的目标；没在采集返回 null */
    private fun currentTarget(): CaptureController.Target? =
        (CaptureController.state.value as? CaptureController.State.Capturing)?.target

    /** 诊断类工具的 package 参数：不填就落到当前目标上，别让模型自己瞎猜 */
    private fun requirePkg(a: JSONObject): String = requirePkgWithNote(a).first

    /**
     * 同 [requirePkg]，但把「package 是回落的」这件事一并返回。
     *
     * 原来没传 package 时静默换成当前采集目标：实测 app_profile / resource_report
     * 都这样，调用方读到一段完整的分析，会以为这是自己点名要的那个包。
     * 回落到当前目标是合理的，但不说明就等于偷换对象。
     */
    private fun requirePkgWithNote(a: JSONObject): Pair<String, String> {
        val arg = strArg(a, "package", "").trim()
        if (arg.isNotEmpty()) return arg to ""
        val target = currentTarget()?.packageName
            ?: throw IllegalArgumentException(
                "没给 package，当前也没有在采集的应用。这个工具必须点名包名：" +
                    "先用 list_apps({query:\"关键词\"}) 查到包名，再传 package（例如 package:dev.loglens）。"
            )
        return target to "注意：没传 package，下面说的是**当前采集目标** $target。" +
            "要看别的应用就显式传 package。\n"
    }

    /**
     * 诊断类全局单飞。
     *
     * 不排队而是立刻拒绝：MCP 的调用方是模型，它拿到「忙，等几秒」会自己重试，
     * 而把连接线程挂在这里等，只会让客户端的 30 秒超时先到，看起来像服务挂了。
     */
    private inline fun <T> withDiag(block: () -> T): T {
        if (!diagLock.tryLock(0, TimeUnit.SECONDS)) {
            throw IllegalStateException(
                "另一个诊断正在跑（dumpsys 串行执行，避免把 shell 通道拖死）。等几秒再调。"
            )
        }
        try {
            return block()
        } finally {
            diagLock.unlock()
        }
    }

    private fun listApps(a: JSONObject): String {
        val ctx = ctx()
        val query = strArg(a, "query", "").trim()
        val rawLimit = intArg(a, "limit", 40)
        val limit = rawLimit.coerceIn(1, 200)
        // 原来夹到 200 不说，尾巴还固定写「缩小 query 或调大 limit」——
        // 实测传 limit=9999，读到的建议是「调大 limit」，而它已经是上限了。
        val limitNote = limitNoteOf(rawLimit, 1, 200, limit)
        // 原来默认只给非系统应用：真机上 list_apps("systemui") 只回 com.hihonor.desktop.systemui，
        // com.android.systemui 被悄悄滤掉，调用方据此断言「这机器没 SystemUI」。
        // 点名 query 时默认连系统应用一起查；只有显式传 include_system=false 才排除。
        val systemArg = if (a.has("include_system")) boolArg(a, "include_system", false) else null
        val withSystem = systemArg ?: query.isNotEmpty()

        val all = runBlocking { AppRepository.loadInstalled(ctx) }
        val scope = if (withSystem) all else all.filterNot { it.isSystem }
        val hits = if (query.isEmpty()) scope else scope.filter {
            it.packageName.contains(query, ignoreCase = true) ||
                it.label.contains(query, ignoreCase = true)
        }

        if (hits.isEmpty()) {
            val err = AppRepository.lastError
            return if (err != null) {
                "枚举应用失败：$err\n已扫描 ${scope.size} 个${if (withSystem) "" else "非系统"}应用。" +
                    "这不是「手机上一个应用都没有」，是 PackageManager 这一次没给出列表。"
            } else if (query.isEmpty()) {
                // query 为空还一个都没枚举出来时，原本文案会写成「没有匹配 `` 的应用」，
                // 看着像查询条件的问题，实际是枚举本身没拿到东西。
                "一个应用都没枚举出来（${if (withSystem) "全量" else "非系统"}范围）。\n" +
                    "这不等于「手机上没装应用」：PackageManager 这次给了空列表，\n" +
                    "多半是应用列表权限没到位（或者还在首次枚举中）。试 include_system=true 再查一次。"
            } else {
                "没有匹配 `$query` 的应用（已扫描 ${scope.size} 个${if (withSystem) "" else "非系统"}应用）。\n" +
                    "换个关键词，或者 include_system=true 把系统应用也列出来。"
            }
        }
        val keep = hits.take(limit)
        val sb = StringBuilder(256)
        sb.append(limitNote)
        sb.append("匹配 ").append(hits.size).append(" 个，下面列 ").append(keep.size).append(" 个：\n")
        keep.forEach { app ->
            sb.append("  ").append(app.packageName)
                .append("  ·  ").append(app.label)
                .append("  ·  uid ").append(app.uid)
            if (app.isSystem) sb.append("  ·  系统")
            // 本应用从 1.6.52 起也在这个列表里（原来被剔掉了，导致查自己的包名永远 0 命中）。
            // 标出来，免得用户看到自己的 App 混在里头以为是别人的同名应用。
            if (app.packageName == ctx.packageName) sb.append("  ·  本应用")
            sb.append('\n')
        }
        if (hits.size > keep.size) {
            sb.append("…还有 ").append(hits.size - keep.size).append(" 个没显示")
            // limit 已经在上限时不能再建议「调大 limit」——实测传 9999 时
            // 读到的就是「缩小 query 或调大 limit」，两条建议里有一条根本做不到。
            if (limit >= 200) sb.append("，单次上限就是 200，用 query 收窄或 include_system 分类查。\n")
            else sb.append("，缩小 query 或调大 limit（上限 200）。\n")
        }
        sb.append("\n挑好包名后调 start_capture({package:\"...\"})。")
        return sb.toString()
    }

    /**
     * 把 buffers 参数归一成逗号串。
     * 接受三种写法："main,system"、["main","system"]、["main", "system"]；
     * 也容忍调用方把整个数组再包成字符串（收到的就是 `["main","system"]` 这种字面量）。
     * 认不出的词仍交给 parseStrict 报错 —— 归一化只负责去壳，不做取舍。
     */
    private fun bufferCsv(raw: Any?): String = when (raw) {
        null -> ""
        is org.json.JSONArray -> {
            val parts = ArrayList<String>(raw.length())
            for (i in 0 until raw.length()) parts.add(raw.optString(i).trim())
            parts.joinToString(",").trim()
        }
        is String -> raw.trim().removeSurrounding("[", "]")
            .replace("\"", "").replace("'", "").trim()
        else -> raw.toString().trim()
    }

    private fun startCapture(a: JSONObject): String {
        val ctx = ctx()
        val pkg = strArg(a, "package", "").trim()
        if (pkg.isEmpty()) {
            throw IllegalArgumentException("package 必填。先用 list_apps 查准包名，别猜。")
        }
        val app = AppRepository.resolve(ctx, pkg)
            ?: throw IllegalArgumentException(
                "找不到包 `$pkg`。用 list_apps({query:\"...\"}) 查一下真实包名。"
            )

        val prefs = Prefs(ctx)
        // global_mode 不能沿用 App 界面的开关。原来不传就继承 prefs.globalMode，
        // 真机实测：用户界面上把整机模式开着，AI 只写 start_capture({package})，
        // 结果 quietly 变成整机 —— 窗口 5000 行只覆盖 0.1 秒，get_context 永远追不上，
        // 调用方还以为自己在看这一个应用。MCP 是程序入口，不传就是「只抓这个包」。
        val globalMode = boolArg(a, "global_mode", false)
        val saveToFile = boolArg(a, "save_to_file", prefs.saveToFile)
        // buffers 的 schema 是逗号串，但 AI 调用方经常直接塞 JSON 数组（["main","system"]），
        // optString 会把它转成字面量 ["main","system"]，再按逗号切就得到 `["main"` 这种词，
        // 报错还把它原样吐出来。这里先把数组形态归一成逗号串。
        val buffersArg = bufferCsv(a.opt("buffers"))
        val buffers = if (buffersArg.isNotBlank()) {
            // 实测传 "events,zzz"：zzz 被静默吃掉，回的还是「缓冲区：events」，
            // 调用方以为要的缓冲都在采。手写入口认不出的词必须当场报错。
            val parsed = LogBuffer.parseStrict(buffersArg)
            if (parsed.unknown.isNotEmpty()) {
                throw IllegalArgumentException(
                    "认不出的缓冲区：" + parsed.unknown.joinToString("、") +
                        "。可选 ${LogBuffer.ALL_IDS}，多个用逗号连起来。"
                )
            }
            parsed.buffers
        } else {
            // 默认一定带上 events：timeline 看的就是 events 流，默认不带的话
            // 这个工具在用户不手写 buffers 时永远返回空，等于默认失效。
            // events 侧已有包名边界 + am_/wm_/audit 白名单，不会把窗口灌满。
            LogBuffer.parse(prefs.buffers) + LogBuffer.EVENTS
        }
        // buffers 传了空串（"" / []）时原来是静默走默认，调用方以为「一个缓冲都没开」。
        // kernel / radio 在这类机器上常常根本没有或读不到，也要先说清，别让它看起来像采集失败。
        val buffersNote = buildString {
            if (a.has("buffers") && buffersArg.isBlank()) {
                append("注意：buffers 传的是空值，已按默认 ${LogBuffer.encode(buffers)} 处理。\n")
            }
            val asked = buffers.map { it.id }
            val weak = asked.filter { it == "kernel" || it == "radio" }
            if (weak.isNotEmpty()) {
                append("注意：${weak.joinToString("、")} 缓冲在多数手机上是空的或需要内核/root 支持，")
                append("读不到就是 0 行——不是采集失败。精确定位问题一般只要 main,system,crash,events。")
                append("已经真的把它加进读取列表了；status 的 read_buffers 能核对实际在读哪几个。\n")
            }
        }
        // 显式在 buffers 里点了 events，就必须真的起 events 流；原来只看 prefs.includeEvents，
        // App 里那个开关关着的时候，传 buffers 含 events 会静默不起流，timeline 永远是空。
        val includeEvents = prefs.includeEvents || globalMode || buffers.contains(LogBuffer.EVENTS)

        // 参数校验必须排在「已经在采」之前。
        // 实测：已在采 dev.loglens 时调 start_capture(buffers:["main","bogus"])，
        // 直接被「已经在采，没有重复启动」挡回去，bogus 这个错字一次都没被指出来。
        // 等真的 stop 再 start 才发现要重整参数——先校验，再谈要不要重启。
        val running = currentTarget()
        if (running != null && running.packageName == pkg) {
            // 只有「参数与当前会话完全一致」才算真正重复，才回这句话。
            // 原来是只要包名相同就短路，于是 start_capture(global_mode:true) 被一句
            // 「已经在采，没有重复启动」挡回去，status 里 mode 还是 package ——
            // 真机实测整机模式怎么点都是单应用，看着像整机模式坏了。
            val cur = CaptureController.currentArgs()
            val unchanged = cur != null &&
                cur.globalMode == globalMode &&
                cur.saveToFile == saveToFile &&
                cur.buffers == buffers &&
                cur.includeEvents == includeEvents
            if (unchanged) {
                return "已经在采 $pkg（${running.label}），本次请求的参数和当前会话完全一致，没有重复启动。" +
                    "要重开一次就先 control_capture({action:\"stop\"})，再 start_capture。"
            }
            // 参数变了：落到下面按 force 重启，不要静默沿用旧会话。
        } else if (running != null) {
            return "现在正在采 ${running.packageName}（${running.label}），一个会话只能采一个应用。\n" +
                "换目标要先 control_capture({action:\"stop\"})，再 start_capture。\n" +
                "注意：停掉之后内存窗口会被新会话替换，旧数据没了——需要的话先 list_crashes / search_logs 取走。"
        }



        // MCP 的 start_capture 是明确指令，不能被一道静默 return 吃掉。
        // CaptureSession.start() 里有一句：
        //   if ((state is Capturing || state is Preparing) && !upgrading) return
        // 而 upgrading 要求 passive && saveToFile，MCP 传的是 save_to_file=false，
        // 所以只要已有会话在跑（UI 的被动预录、或上一次用了别的模式），
        // 这次请求就被整段丢掉：调用方拿到"已开始采集"，实际跑的还是旧参数。
        // 实测后果：请求 global_mode=true，logd 的 main 里 F/AndroidRuntime 有 10 条完整栈，
        // 窗口却只有 5 行 I/LogLens —— 旧会话的 globalMode=false 在 emitNative 里按 pid 过滤。
        // 这里传 force=true，由会话内部同步停掉旧引擎再重建；上层等 Idle 不可靠（stop 是异步的）。
        try {
            val wantMode = if (globalMode) "global" else "package"
            val cur = CaptureController.state.value
            if (cur is CaptureController.State.Capturing &&
                (cur.mode != wantMode || cur.target.packageName != app.packageName)
            ) {
                SelfLog.i("mcp", "start_capture 覆盖旧会话：${cur.target.packageName}/${cur.mode} → " +
                    "${app.packageName}/$wantMode")
            }
        } catch (_: Throwable) {
        }

        // 顺序不能反：先把会话状态置成 Preparing，再去拉前台服务。
        // 反过来有一个真实存在的竞态窗口——`startForegroundService` 之后服务在**主线程**排队
        // onCreate/onStartCommand，而本方法跑在 mcp-conn 线程上，中间随时可能被抢占；
        // 服务醒来时若读到 state 还是 Idle，会判定「没有会话」直接收摊返回，
        // 一次 startForeground 都没调，5 秒后系统抛 ForegroundServiceDidNotStartInTimeException
        // 把整个进程杀掉（客户端只看到连接被拒）。实测就是这么闪退的。
        CaptureController.start(
            app = app,
            saveToFile = saveToFile,
            includeEvents = includeEvents,
            globalMode = globalMode,
            buffers = buffers,
            force = true
        )
        // 已经确定失败就别白拉一个前台服务出来闪一下
        val svcStarted = CaptureController.state.value is CaptureController.State.Failed ||
            CaptureService.start(ctx)

        val sb = StringBuilder(256)
        // 引擎是异步起来的，但「已发起」四个字太容易让人以为成功了：实测里紧接着
        // status 就是 phase=failed，而真正原因（没有任何可用通道）只藏在会话里。
        // 这里等一小会儿，成败当场说清，省掉调用方再来一次「起没起来」的追问。
        var waited = 0L
        while (waited < 2_000L) {
            val s = CaptureController.state.value
            if (s is CaptureController.State.Capturing || s is CaptureController.State.Failed) break
            runBlocking { delay(200L) }
            waited += 200L
        }
        if (!svcStarted) {
            sb.append("注意：前台服务没能拉起（后台启动受限），采集可能撑不住后台回收。\n")
        }
        // 把「AI 选的那个应用」记成这台手机上的当前选择。
        // 原来 MCP 起采集不写 prefs：AI 换了应用，主页卡片还是上一次手动选的那个，
        // 用户看到的就是「不管 AI 选什么，主页永远是同一个应用」。
        runCatching {
            if (CaptureController.state.value !is CaptureController.State.Failed) {
                prefs.lastPackage = pkg
                prefs.lastLabel = app.label
            }
        }
        when (val s = CaptureController.state.value) {
            is CaptureController.State.Failed -> {
                sb.append("采集没有起来：").append(pkg).append("（").append(app.label).append("）\n")
                sb.append("原因：").append(s.message).append('\n')
                return sb.toString()
            }
            is CaptureController.State.Capturing -> {
                // 走到这里一定是**本次**刚起的会话：上面 running != null 的分支已经把
                // 「本来就在采」拦掉了。原来这里也写「已在采集」，实测读起来像
                // 「我什么都没做，它本来就在采」——与事实相反的措辞比不写更糟。
                sb.append("已开始采集：").append(pkg).append("（").append(app.label).append("）\n")
            }
            is CaptureController.State.Preparing -> {
                // 引擎起来了但 2 秒内没进 Capturing：这是「拉起成功、还没出数据」，
                // 不是「已开始也」不是「还在准备」两个字糊过去。单应用目标这几秒不打日志是常态。
                sb.append("已开始采集：").append(pkg).append("（").append(app.label)
                    .append("），引擎已拉起，但头 2 秒还没出日志\n")
                sb.append("这不是失败：单应用目标不打日志时就是这样。用 loglens_status 看 window_lines 是否在涨。\n")
            }
            else -> {
                sb.append("已发起采集：").append(pkg).append("（").append(app.label).append("），还在准备中\n")
            }
        }
        sb.append("模式：").append(if (globalMode) "整机（不按 uid 过滤，连系统层一起抓）" else "仅该应用 uid " + app.uid)
            .append(if (a.has("global_mode")) "［本次指定］" else "［未传 global_mode，按单应用；要整机请显式传 true］")
            .append('\n')
        if (!globalMode && LogcatEngine.Diag.pidCount == 0) {
            // 这句原来是「窗口会一直是空的」——真机打脸：按 uid 交给 logcat 过滤时，
            // ps 名单空着照样 7 秒读到 26533 行。ps 看不到别的应用进程只是自授权通道的限制。
            val how = if (LogcatEngine.Diag.channel == "NATIVE" || LogcatEngine.Diag.nativeHandle > 0L)
                "过滤是 liblog 直读拿到条目后按 uid " + app.uid + " 在本地做的（不经过 logcat 子进程）"
            else
                "过滤是按 uid " + app.uid + " 交给 logcat 做的"
            sb.append("注意：ps 看不到目标应用的进程（自授权通道只能看到本应用自己的进程），" +
                "这不等于窗口会空——" + how + "。" +
                "窗口是否在涨，以 loglens_status 的 window_lines 与 target_uid_seen 为准。\n")
        }
        sb.append("缓冲区：").append(LogBuffer.encode(buffers)).append('\n')
        if (buffersNote.isNotEmpty()) sb.append(buffersNote)
        // 没传 save_to_file 时是沿用 App 里的开关：真机实测传与不传都回「落盘：开」，
        // 调用方看不出这是自己点的还是设置里本来就开着。是沿用的就标出来。
        val fileFromSettings = !a.has("save_to_file")
        sb.append("落盘：").append(if (saveToFile) "开（追加到本地 .log）" else "关（只在内存窗口）")
            .append(if (fileFromSettings) "［未传 save_to_file，跟随设置］" else "").append('\n')
        sb.append("\n等 2~3 秒再 loglens_status 看 capturing 和 total_lines_read；" +
            "如果 failed，status 里的 reason 会写清是哪一条通道没就位。")
        return sb.toString()
    }

    private fun controlCapture(a: JSONObject): String {
        val actionRaw = strArg(a, "action", "").trim()
        val action = actionRaw.lowercase()
        if (action.isEmpty()) throw IllegalArgumentException("action 必填：pause / resume / stop")
        // 原来 `PAUSE` 被静默小写化后照样执行：调用方看回包才知道自己写的大小写被改了，
        // 而且这是「会改变采集状态」的操作，不能默默按猜测的意图执行。
        val caseNote = if (actionRaw.isNotEmpty() && actionRaw != action) {
            "注意：action 收到 `" + actionRaw + "`，按 `" + action + "` 执行（不区分大小写）。\n"
        } else ""
        val ctx = ctx()
        val state = CaptureController.state.value

        return caseNote + when (action) {
            "pause" -> {
                // preparing（引擎已拉起、还没锁定目标进程）也算在采：start_capture 刚回过
                // 「已开始采集」，这时说「现在没在采集」会让调用方以为自己没开成功。
                val starting = isStarting(state)
                if (state !is CaptureController.State.Capturing && !starting) return "现在没在采集，不用暂停。"
                if (CaptureController.isPaused()) return "已经是暂停状态，窗口保持不动，没有重复操作。"
                CaptureController.pause()
                (if (starting) "已置为暂停（会话还在启动，锁定目标后不会往里灌行）：" else "已暂停：") +
                    "不再喂新行，内存窗口里已有的行原样留着。用 control_capture({action:\"resume\"}) 接着抓。"
            }
            "resume" -> {
                if (state !is CaptureController.State.Capturing && !isStarting(state)) {
                    return "现在没在采集，先 start_capture 或到 App 里开。"
                }
                if (!CaptureController.isPaused()) return "本来就没暂停，继续抓着呢。"
                CaptureController.resume()
                "已继续，接着往同一个窗口里追加。"
            }
            "stop" -> {
                // preparing 也算在采（引擎已拉起、目标进程还没锁定）。原来只认 Capturing，
                // 于是刚 start_capture 完立刻 stop 会回「现在没在采集」并且**什么都不做**——
                // 会话照样起、日志照样进，调用方以为停掉了。
                val starting = isStarting(state)
                if (state !is CaptureController.State.Capturing && !starting) return "现在没在采集。"
                CaptureController.stop()
                CaptureService.stop(ctx)
                CaptureService.cancelSticky(ctx)
                (if (starting) "会话还在启动阶段，已直接停掉（不会再有行进来）。" else "已停止采集，通知已撤。") +
                    "内存窗口里已有的行还在，可以继续 search_logs / list_crashes 读；" +
                    "但环形缓冲不再进新行，而且下一次 start_capture 会把这批行替换掉——要留证据就趁现在取走。"
            }
            else -> throw IllegalArgumentException("action 只能是 pause / resume / stop，收到 `$action`")
        }
    }

    /** 会话正在启动（引擎已拉起、目标进程还没锁定）——算「在采」，不是「没采」 */
    private fun isStarting(state: CaptureController.State): Boolean =
        state is CaptureController.State.Preparing

    private fun recheckChannel(): String {
        ShellRunner.resetProbes()
        val backend = ShellRunner.backendLabel()
        val shizuku = if (ShellRunner.shizukuReady()) "已就绪" else "不可用"
        val root = if (ShellRunner.rootAvailable()) {
            "有（${ShellRunner.rootFlavor() ?: "未知面具"}）"
        } else {
            "没有"
        }
        val readLogs = if (ShellRunner.readLogsGranted()) "已授予" else "未授予"
        val dump = if (ShellRunner.dumpGranted()) "已授予" else "未授予"
        // 这里必须用 deepCheck 而不是 healthCheck：healthCheck 只看 appops/权限位，
        // 实读被 logd 挡掉时它照样回「正常」。真机现场就是「READ_LOGS 已授予 · 健康度正常」
        // 和「日志通道被系统限制」同时出现，谁也没法据此判断该去修哪一头。
        val health = runCatching { ShellRunner.deepCheck() }.getOrDefault(ShellRunner.Health.UNKNOWN)
        val realRead = runCatching { ShellRunner.hasSelfReadLogs() }.getOrDefault(false)
        val why = ShellRunner.selfReadProbeWhy()
        return buildString {
            append("已清缓存重测通道。\n")
            append("当前走：").append(backend).append('\n')
            append("Shizuku：").append(shizuku).append('\n')
            append("root：").append(root).append('\n')
            append("READ_LOGS：").append(readLogs).append("  ·  DUMP：").append(dump).append('\n')
            append("实际读取：").append(if (realRead) "能读到日志" else "读不到").append('\n')
            if (why.isNotBlank()) append("实读结论：").append(why).append('\n')
            append("自授权健康度：").append(
                when (health) {
                    ShellRunner.Health.OK -> "正常"
                    ShellRunner.Health.DEGRADED -> "权限位在，但真读一次被挡（采集会收不到行）"
                    ShellRunner.Health.REVOKED -> "以前授过，现已被系统收回"
                    ShellRunner.Health.UNKNOWN -> "没授过，或没法判断"
                }
            ).append('\n')
            // dumpsys 分身份探针：resource_report 只会说「未取到」，
            // 通道写着 Shizuku 却全未取到时会自相矛盾。这里把两侧的退出码与首行报错摊开。
            val probe = runCatching { ShellRunner.probeAs("dumpsys power", 8_000) }.getOrDefault(emptyList())
            append("dumpsys 探针（dumpsys power）：\n")
            if (probe.isEmpty()) append("  （没跑起来）\n")
            else probe.forEach { append("  · ").append(it).append('\n') }
            append("\nShizuku 能起进程但 READ_LOGS 没授予的话，采集要靠 shizuku 的 shell 身份转发；")
            append("两者都没有就只能启动失败——先看 loglens_status 的 phase，再决定让用户去授权哪一条。")
            // 权限位和实读结论打架的时候，必须先说清「这不是你关了 AP 日志」，
            // 再给下一步。原来两句话并列摆着，只会把人推去拨工程菜单。
            if (!realRead && readLogs == "已授予") {
                append("\n权限位是「已授予」，但这次实读被挡了：两者同时成立说明**权限名义在位、logd 没放行**，")
                append("跟 ROM 的 AP 日志开关无关，别去改工程菜单。按顺序试：")
                append("① 把本 App 从后台划掉重开一次（会话级授权会重新要一次确认）；")
                append("② 重启手机后直接开本 App，再跑这里一次；")
                append("③ 仍读不到就只能用 Shizuku 的 shell 身份（或 adb pm grant）把 READ_LOGS 落进本包。")
                append('\n')
            }
            if (ShellRunner.logAccessIsPerSession()) {
                append("\n注意：这台机器是 Android 13+，READ_LOGS 每次会话都要系统确认一次，不是永久授权。")
            }
        }
    }

    // ── 诊断组实现 ───────────────────────────────────────────

    private fun appProfile(a: JSONObject): String = withDiag {
        val ctx = ctx()
        val (pkg, pkgNote) = requirePkgWithNote(a)
        val rawExitLimit = intArg(a, "exit_limit", 15)
        val exitLimit = rawExitLimit.coerceIn(1, 60)
        // 原来夹了不说：传 exit_limit=0 想「不要退出记录」，被静默改成 1。
        val exitLimitNote = if (rawExitLimit != exitLimit) {
            if (rawExitLimit < 1) "注意：exit_limit=$rawExitLimit 小于下限，已按 1 处理（范围 1..60）。\n"
            else "注意：exit_limit=$rawExitLimit 超出 1..60，已按 $exitLimit 处理。\n"
        } else ""

        val info = runCatching { DiagRepo.pkgInfo(ctx, pkg) }.getOrElse {
            return@withDiag "找不到包 `$pkg`：这台机器上没有这个应用（不是权限问题）。\n" +
                "用 list_apps({query:\"关键词\"}) 查准确包名，或 include_system=true 再找一次。"
        }
        val procs = DiagRepo.processes(pkg, info.uid)
        val (exits, exitNote) = DiagRepo.exitInfo(pkg)

        val sb = StringBuilder(1024)
        sb.append(exitLimitNote)
        sb.append(pkgNote)
        sb.append("应用：").append(pkg).append("（").append(info.label).append("）\n")
        sb.append("版本：").append(info.versionName).append("（").append(info.versionCode).append("）")
            .append("  ·  targetSdk ").append(info.targetSdk).append('\n')
        sb.append("uid：").append(info.uid)
            .append("  ·  ").append(if (info.debuggable) "debuggable" else "release").append('\n')
        sb.append("安装/更新：").append(DiagRepo.fmtFull(info.lastUpdateMs.takeIf { it > 0 })).append('\n')
        sb.append("codePath：").append(info.codePath).append('\n')
        sb.append("dataDir：").append(info.dataDir).append("\n\n")

        val selfPid = android.os.Process.myPid()
        val isSelf = pkg == ctx.packageName
        // 自授权通道下 ps 只看得见本应用自己的进程，而「本应用自己的进程」是必然存在的
        // （这段代码就跑在里面）。原来这里输出「活着的进程（0 个）：读不到」，紧接着又补一句
        // 「MCP 服务就跑在 pid 29717」——同一段里自己打自己，读的人不知道该信哪个。
        // 知道自己，就直接知道自己。
        if (isSelf && procs.list.isEmpty()) {
            sb.append("活着的进程（1 个，只看得见本应用自己）：\n")
            sb.append("  📱 ").append(pkg).append("  ·  pid ").append(selfPid)
                .append("  ·  这段代码就跑在这个进程里，它一定是活的\n")
            if (procs.blocked != null) {
                sb.append("  看不到的是别人：自授权通道下 ps 以本应用 uid 运行，其他应用的进程表读不到，")
                    .append("这不是权限故障，要看别的应用需要 Shizuku 的 shell 身份或 root。\n")
            }
            sb.append("\n")
        } else {
        sb.append("活着的进程（").append(procs.list.size).append(" 个）：\n")
        if (procs.list.isEmpty()) {
            if (procs.blocked != null) {
                // 「读不到」和「没有」必须分开说。原来这里无条件写「可能已经死了」，
                // 而实测那个包正在跑（MCP 就在它进程里），自授权通道根本没有 DUMP 权限。
                sb.append("  读不到——当前通道没有权限看进程表，这不代表应用没在运行。\n")
                sb.append("  系统原话：").append(procs.blocked.take(200)).append('\n')
                sb.append("  自授权 READ_LOGS 只能读日志，ps / dumpsys 是以 App 自己的身份跑的；")
                    .append("要看进程列表需要 Shizuku 的 shell 身份或 root。\n")
                if (pkg == ctx.packageName) {
                    sb.append("  不过本应用自己不用查也知道：MCP 服务就跑在 pid ")
                        .append(android.os.Process.myPid()).append("，这个进程肯定是活的。\n")
                }
            } else {
                sb.append("  没有——这个包现在确实没有常驻进程，已被系统回收或从未启动。\n")
            }
        } else {
            procs.list.forEach { p ->
                sb.append("  pid ").append(p.pid).append("  ").append(p.name)
                    .append("  启动于 ").append(DiagRepo.fmtFull(p.startMs.takeIf { it > 0 })).append('\n')
            }
        }
        }

        sb.append("\n最近退出记录（").append(exits.size).append(" 条")
        if (exitLimit < exits.size) sb.append("，只列最近 ").append(exitLimit)
        sb.append("）：\n")
        if (exits.isEmpty()) {
            // 「0 条」和「读不到」是两件事：自授权通道没有 DUMP 权限时 ApplicationExitInfo
            // 整个读不出来，写成「没有记录」等于告诉调用方「它没退出过」——那是编的。
            if (exitNote.isNotBlank()) {
                sb.append("  拿不到——").append(exitNote.take(300)).append('\n')
                sb.append("  这不代表「它没有退出记录」，是这条通道读不了退出信息，要 Shizuku 或 root。\n")
            } else {
                sb.append("  没有记录——这个包没有任何退出记录（含正常退出）。\n")
            }
        } else {
            exits.take(exitLimit).forEach { e ->
                sb.append("  ").append(DiagRepo.fmt(e.at))
                    .append("  ").append(e.exitCodeText)
                if (e.is137) sb.append("  ← 被 -9 强杀")
                sb.append('\n')
                sb.append("      ").append(e.reason.take(200)).append('\n')
            }
        }
        if (exits.any { it.is137 }) {
            sb.append("\n137（exit=137）通常是系统 OOM/后台策略杀进程，不是应用自己崩的——" +
                "这种情况别往「代码 bug」上归因，先看内存和后台限制。")
        }
        sb.toString()
    }

    private fun timeline(a: JSONObject): String = withDiag {
        // timeline 跟别的诊断工具不一样：它可以直接现 dump events，不需要先开采集。
        // 原来共用 requirePkgWithNote 的报错，于是这条特例只能塞进共享文案里，
        // 反过来让 app_profile / resource_report 也顶着 timeline 的说法——
        // 真机实测 resource_report({}) 回的是「timeline 不依赖采集会话…」，纯串台。
        if (strArg(a, "package", "").trim().isEmpty() && currentTarget() == null) {
            return@withDiag "没给 package，当前也没有在采集的应用。timeline 不依赖采集会话：直接传 package 就能现 dump 该应用的 events" +
                "（例如 package:dev.loglens）；先开采集再查只是为了让「数据来源」能和 search_logs 对上是同一份窗口。"
        }
        val (pkg, pkgNote) = requirePkgWithNote(a)
        val rawLimit = intArg(a, "limit", 60)
        val limit = rawLimit.coerceIn(1, 300)
        val limitNote = limitNoteOf(rawLimit, 1, 300, limit)
        // 优先用会话里已经读到的 evt/ 行。DiagRepo.timeline 每次都重新 dump events 的
        // 尾部 4000 行，真机实测同一时刻 search_logs 命中 345 条 evt/wm_，
        // timeline 却回「events 日志里没有这个包的记录」——两处对同一份数据给出相反结论。
        // 只有窗口里没有 evt 行（没开 events / 刚启动）时，才去重新 dump。
        val sessionPkg = CaptureController.currentArgs()?.app?.packageName
        // 窗口 + evt 保留区一起取：整机模式下 evt 行在滑动窗口里活不过几十毫秒，
        // 只看窗口的话这条分支永远进不去，每次都要退回实时 dump。
        val evtPool = (AppGraph.logs.snapshot().filter { it.tag.startsWith("evt/") } +
            AppGraph.logs.evtKept()).distinctBy { it.id }
        // 整机模式下 events 现在不再按包名筛（1.6.101 起：整机就是整机的语义），
        // 于是 evt 池里混着所有应用的事件。timeline(package) 必须自己按包名再挑一遍，
        // 否则实测会拿 totemweather / msdp 的 am_proc_start 冒充「京东的启停」。
        val pkgHit = Regex("(?<![A-Za-z0-9_.])" + Regex.escape(pkg) + "(?![A-Za-z0-9_.])")
        val fromWindow = if (sessionPkg != null && sessionPkg == pkg) {
            evtPool.filter { pkgHit.containsMatchIn(it.message) }.mapNotNull { e ->
                val at = CrashEpisodes.parseTime(e.time).takeIf { it > 0L }
                val tag = e.tag.removePrefix("evt/")
                val lv = when (tag) {
                    "am_proc_start" -> 1
                    "am_kill", "am_proc_died" -> 2
                    "am_anr", "am_crash", "am_low_memory" -> 3
                    else -> 0
                }
                DiagRepo.Mark(at, tag, e.message.take(200), lv)
            }.sortedBy { it.at ?: 0L }
        } else emptyList()
        val marks = if (fromWindow.isNotEmpty()) fromWindow.takeLast(300)
        else DiagRepo.timeline(pkg, limit = 4000)
        // 时间对不上的事必须自己说出来：真机实测 22:51 刚开的会话，timeline 里给出的是
        // 「01-01 14:24:49 am_proc_start」——那是 logd events 缓冲尾部八小时前的历史，
        // 不是这次采集期间发生的。原来照原样列出来，读起来就是「刚启动了一次进程」。
        val sessionStartMs =
            (CaptureController.state.value as? CaptureController.State.Capturing)?.startedAt ?: 0L
        val preSession = if (sessionStartMs > 0L) marks.count { (it.at ?: 0L) in 1L until sessionStartMs } else 0
        // marks 只是「拿来排的那一段」：会话里读到上万条 evt 行时这里只取最后 300 条。
        // 报「共 marks.size 条」会把一万多条说成 300 条，属于把抽样当全量。
        val marksTotal = if (fromWindow.isNotEmpty()) fromWindow.size else marks.size
        if (marks.isEmpty()) {
            // 包名根本不存在时，下面那三条「可能原因」全是假原因。
            // app_profile / resource_report 都会先报「找不到包」，timeline 原来不报：
            // 实测 timeline({package:"com.nonexistent.app"}) 回的是
            // 「① 事件发生在采集开始之前；② events 缓冲被冲掉；③ 这个包确实没启停」——
            // 三条都不成立，真实原因是这台机器上没有这个包。
            val pkgExists = runCatching { DiagRepo.pkgInfo(ctx(), pkg) }.isSuccess
            if (!pkgExists) {
                return@withDiag limitNote + "找不到包 `$pkg`：这台机器上没有这个应用，" +
                    "所以 events 里不可能有它的记录（不是采集问题、也不是时间范围问题）。\n" +
                    "用 list_apps({query:\"关键词\"}) 查准确包名。"
            }
            // 先看这次采集到底开没开 events：实测 buffers 是 main,system,crash 时
            // 这里还列了三条「可能原因」让调用方猜，最该说的一条（根本没开 events）反而混在里面。
            val bufs = CaptureController.currentArgs()?.buffers
            val hasEvents = bufs == null || bufs.any { it.id == "events" }
            if (!hasEvents) {
                val cur = bufs.joinToString(",") { it.id }
                return@withDiag limitNote + "events 日志里没有 $pkg 的记录，因为**这次采集没有开 events 缓冲**" +
                    "（当前 buffers = $cur）。\n" +
                    "timeline 看的就是 events 流，不开就一定是空——不是「这个应用没有启停记录」。\n" +
                    "要查生命周期先 control_capture({action:\"stop\"})，" +
                    "再 start_capture 时把 events 加进 buffers（例如 buffers:\"main,system,crash,events\"，逗号串）。"
            }
            return@withDiag limitNote + "events 日志里没有 $pkg 的记录（本次 buffers 含 events）。\n" +
                "先说口径：timeline 每次都重新 dump events 缓冲的**最近 4000 条**，" +
                "比这更早的事件看不到——所以它可能「刚才有、这次没有」，那是缓冲尾部滚过去了，不是采集坏了。\n" +
                "其余可能原因：① 事件发生在本次采集开始之前且已被挤出尾部；② 这个包这段时间确实没有启停。\n" +
                "要按时间范围查就用 search_logs，例如 `tag:am_proc_start & package:$pkg`，配 age:30m 收窄。"
        }
        // 只按时间取最近 N 条会让关键事件被噪声挤掉：实测 300 条 events 里
        // 启动/终止/异常只有 5 条，其余全是 input_focus（同一秒能刷七八条），
        // 于是「什么时候启动、什么时候被杀」这两件最该看的事反而不在结果里。
        // 先保生命周期事件（level > 0），剩下额度再给最近的普通事件，最后按时间排回去。
        val core = marks.filter { it.level > 0 }
        val rest = marks.filter { it.level == 0 }
        val keepCore = if (core.size <= limit) core else core.takeLast(limit)
        val budget = limit - keepCore.size
        val keepRest = if (budget > 0) rest.takeLast(budget) else emptyList()
        val newest = (keepCore + keepRest).sortedBy { it.at ?: 0L }
        val sb = StringBuilder(512)
        sb.append(limitNote)
        sb.append(pkgNote)
        if (fromWindow.isNotEmpty()) {
            sb.append("数据来源：当前会话已经读到的 events 行（共 ").append(fromWindow.size)
                .append(" 条）")
            if (AppGraph.logs.snapshot().none { it.tag.startsWith("evt/") }) {
                val isGlobal = runCatching { CaptureController.currentArgs()?.globalMode }.getOrNull() == true
                sb.append("，其中大部分来自 events 保留区——")
                sb.append(
                    if (isGlobal) "整机模式下主缓冲每秒几十万行，滑动窗口只有几十毫秒寿命，evt 行进来就被冲掉，所以留在保留区里"
                    else "单应用模式下 evt 行同样容易被主缓冲的新行挤出去，留下的都进了 events 保留区"
                )
            }
            sb.append("。没有重新 dump events 缓冲——这里的结论和 search_logs 是一致的。\n")
        } else {
            sb.append("数据来源：实时 dump events 缓冲尾部 4000 条（窗口里还没有 events 行）。")
            // 窗口里没有 evt 行有三种情况，必须分开说，不能混成一句：
            //   1) 现在压根没有采集会话 —— 那就只说「这是现 dump 的」；
            //   2) 有会话且 events 读线程不在跑 —— 引用**这一次**会话留下原因；
            //   3) 有会话、events 在跑但窗口里没有 —— 上面「几十毫秒寿命」已经解释。
            // 原来一律读 Diag.eventsWhy，于是「上一个会话 stop 时留下的原因」被当成这一次的，
            // 真机实测出现「events 读线程不在跑（读到 629111 行，没有命中目标包名的事件）」——
            // 那次会话明明命中了 634 条，是一句自相矛盾的假话。
            val liveSession = CaptureController.currentArgs() != null
            if (!liveSession) {
                sb.append("当前没有采集会话，下面这份是现 dump 的——")
                    .append("内容是真实的，但不属于任何采集窗口，和 search_logs 的窗口不是同一份数据。")
            } else if (LogcatEngine.Diag.eventsState != "running") {
                sb.append("这次会话的 events 读线程不在跑（")
                    .append(LogcatEngine.Diag.eventsWhy.ifBlank { "没留下原因" })
                    .append("），所以窗口里不会补进 evt 行——下面这份是现 dump 的，")
                    .append("内容是真实的，但不属于本次采集窗口，和 search_logs 的窗口不是同一份数据。")
            }
            sb.append("\n")
        }
        // 原来写的是「X 与会话相关的 events 共 N 条」——这句话在两处都是假的：
        // ① 没有采集会话时是现 dump 的历史数据，谈不上会话；
        // ② 有会话时 events 回放会把采集开始前的旧事件一起读进来，
        //    真机实测 02:30、03:02 的 am_kill 被算成 10:04 这次会话的事件。
        // 改成按「events 里与该应用相关」这个客观口径说，不再替数据编会话归属。
        sb.append(pkg).append(" 在 events 里相关的共 ").append(marksTotal).append(" 条")
        if (preSession > 0) {
            sb.append("（其中 ").append(preSession)
                .append(" 条发生在本次采集开始之前——来自 logd events 缓冲尾部的历史事件，不是这次采集期间发生的）")
        }
        if (marksTotal > marks.size) sb.append("（按时间只取了最近 ").append(marks.size).append(" 条来排）")
        sb.append("，")
            .append("其中进程级启停与异常（启动/强制停止/ANR/崩溃）").append(core.size).append(" 条")
        if (core.size > keepCore.size) sb.append("，只列最近 ").append(keepCore.size)
        if (keepRest.isNotEmpty()) sb.append("；另附最近 ").append(keepRest.size).append(" 条其他事件")
        sb.append('\n')
        sb.append("图例：↑启动  ↓终止  ⚠异常退出  ·其他\n")
        sb.append("─".repeat(40)).append('\n')
        newest.forEach { m ->
            val icon = when (m.level) {
                3 -> "⚠"
                2 -> "↓"
                1 -> "↑"
                else -> "·"
            }
            sb.append(icon).append(' ').append(DiagRepo.fmt(m.at))
                .append("  ").append(m.tag).append("  ").append(m.text.take(200)).append('\n')
        }
        if (core.isEmpty()) {
            sb.append("\n这台机器的 events 里没有进程级启停记录——不代表应用没启停过。")
                .append("下面那些 wm_* / input_focus 是 activity 级事件（哪个页面获得焦点、")
                .append("哪个页面被暂停），不是进程启动或被杀；两者不能互相顶替。\n")
                .append("进程是否被杀可以看 app_profile 的退出记录（需要 Shizuku/root），")
                .append("或 search_logs 里 `-tag:wm_ & level:e`。")
        }
        sb.toString()
    }

    private fun binderStats(a: JSONObject): String = withDiag {
        val rawLimit = intArg(a, "limit", 20)
        val limit = rawLimit.coerceIn(1, 50)
        val limitNote = limitNoteOf(rawLimit, 1, 50, limit)
        // 有采集目标就按目标的 pid 收敛统计，否则「×n 最高」的那组很可能来自别的 App。
        val targetPid = currentTarget()?.let { t ->
            runCatching { ShellRunner.pidsFor(t.packageName, t.uid).firstOrNull() }.getOrNull()
        }
        val (list, note) = DiagRepo.binderStats(targetPid)
        val scope = DiagRepo.binderScopeNote
        if (list.isEmpty()) {
            // limitNote 也要带：实测这条 return 把「limit=-3 已按 1 处理」整句丢掉了，
            // 而调用方正是在「没数据」时才最需要知道参数被动过。
            // 更不能一律说「没拿到」：真机 1.6.113（Shizuku 通道）实测 logcat 里 0 行 binder，
            // 但 dumpsys binder_calls_stats 是能读的（回包里就有 Start time / Per-UID raw data），
            // 原来那句「没拿到 binder 数据」下面紧跟着贴真实统计，自相矛盾。
            val hasDump = note.contains("Per-UID raw data") || note.contains("Start time:")
            val noService = note.contains("Can't find service")
            return@withDiag limitNote + when {
                hasDump -> "日志窗口里没有 binder 行（这几百行里没 binder 流量），但本机能读到 " +
                    "dumpsys binder_calls_stats —— 下面贴的是它的原始回包（真实调用统计，按 uid 聚合），不是日志计数。\n"
                noService -> "没拿到 binder 数据：这台设备没有 binder_calls_stats 诊断服务（不是权限问题）。\n"
                else -> "没拿到 binder 数据。\n"
            } + scope + "\n" +
                (if (note.isNotBlank()) "说明：${note.take(1200)}" else
                    "多半是 shell 身份拿不到 dumpsys binder 的权限，或这台机器上没有这个服务。")
        }
        val sb = StringBuilder(512)
        sb.append(limitNote)
        sb.append("binder 相关日志按 tag 汇总，共 ").append(list.size).append(" 组，")
            .append("下面是前 ").append(minOf(limit, list.size)).append(" 组")
        if (list.size > limit) sb.append("（还有 ").append(list.size - limit)
            .append(" 组没列，调大 limit 看）")
        sb.append("：\n")
        // 必须说清这是「日志里带 Binder 字样的行数」，不是 dumpsys binder_calls_stats 的真实调用量：
        // 实测排第一的 PgedBinderAdapter ×5 是 SDK 自己的 DEBUG 行，跟 IPC 流量毫无关系。
        sb.append("口径：这里是日志里提到 binder 的行按 tag 计数，不是系统的 binder 调用统计；\n")
        sb.append("`×n` 是这类日志出现了几行，不等于发生了 n 次 IPC。真要调用量看 dumpsys binder_calls_stats；\n")
        sb.append("本机有没有这个服务、以及本工具到底读没读到，看下面的“样本口径”与实际回包，别自己假设。\n")
        if (scope.isNotBlank()) sb.append(scope).append('\n')
        list.take(limit).forEachIndexed { i, b ->
            sb.append(i + 1).append(". ").append(b.tag)
                .append("  ×").append(b.count).append('\n')
            if (b.sample.isNotBlank()) sb.append("   ").append(b.sample.take(300)).append('\n')
        }
        sb.append("\n计数特别高的 tag 往往是对应系统服务在被高频调用；")
        sb.append("配合 search_logs 里的 ANR / TransactionTooLarge 一起看更有意义，单看这个列表不能定因。")
        sb.toString()
    }

    private fun resourceReport(a: JSONObject): String = withDiag {
        val ctx = ctx()
        val (pkg, pkgNote) = requirePkgWithNote(a)
        // 原来这里失败就默认 uid=-1 继续跑五段 dumpsys，全部落成「拿不到——通道没权限」，
        // 而真实原因是包名不存在。包不存在就先说包不存在，别往下跑。
        val uid = runCatching { DiagRepo.pkgInfo(ctx, pkg).uid }.getOrElse {
            return@withDiag "找不到包 `$pkg`：这台机器上没有这个应用，所以没有任何资源数据可查（不是权限问题）。\n" +
                "用 list_apps({query:\"关键词\"}) 查准确包名。"
        }
        val sections = ResourceRepo.snapshot(pkg, uid)
        val sb = StringBuilder(1024)
        sb.append(pkgNote)
        sb.append("资源分析：").append(pkg)
        if (uid > 0) sb.append("  ·  uid ").append(uid)
        // 别写死「shell 身份」：这台机器只有自授权时，dumpsys 是以 App 身份跑的，
        // 拿不到电池 / meminfo 却被开头一句「shell 身份」骗着以为都该有数
        val channel = when (runCatching { ShellRunner.backend() }.getOrNull()) {
            ShellRunner.Backend.ROOT -> "root"
            ShellRunner.Backend.SHIZUKU -> "Shizuku 的 shell 身份"
            ShellRunner.Backend.SELF_GRANT -> "自授权（App 自己的身份）"
            else -> "当前没有可用通道"
        }
        sb.append("\n全部来自 dumpsys，本次通道：$channel。每一项只在命中时才下结论，"
            + "拿不到的会直接写「拿不到」，不会当成 0。\n")
        sb.append("─".repeat(40)).append('\n')
        // 五项全是被同一条通道挡掉时，别每段都复读同一句「拿不到——当前通道没有 dumpsys 权限…」：
        // 实测 21 行输出里有 10 行是同一句重复，读的人以为写了五件不同的事。
        // 被挡的原因只在开头说一次，各段只报「未取到」。
        val allBlocked = sections.isNotEmpty() && sections.all { it.blocked }
        if (allBlocked) {
            // 原来这里是「（自授权（App 自己的身份）只能读日志）」，括号套括号读起来别扭。
            // 更糟的是：通道是 Shizuku 的 shell 身份时，这句话会变成
            // 「当前通道 [Shizuku 的 shell 身份] 读不了 dumpsys……要这些数据需要 Shizuku 的 shell 身份」，
            // 自相矛盾（真机 1.6.111 实测）。所以这里把每一侧的真实退出码与首行报错直接摆出来。
            sb.append("下面 ").append(sections.size).append(" 项全部未取到。当前通道：").append(channel).append('\n')
            val probe = runCatching { ShellRunner.probeAs("dumpsys power", 8_000) }.getOrDefault(emptyList())
            if (probe.isNotEmpty()) {
                sb.append("dumpsys 分身份探针（dumpsys power）：\n")
                probe.forEach { sb.append("  · ").append(it).append('\n') }
            }
            sb.append("按上面探针判断该修哪一侧：本地身份被 Permission Denial 挡属正常；\n")
            sb.append("Shizuku shell 身份也报错，则说明 Shizuku 没真正给到 shell（先在 Shizuku 里授权本应用、确认服务在跑）。\n")
        }
        sections.forEach { s ->
            sb.append("\n【").append(s.title).append("】")
            if (s.blocked) sb.append("未取到")
            else sb.append("命中 ").append(s.found).append(" 条")
            sb.append('\n')
            if (!allBlocked) sb.append("结论：").append(s.conclusion).append('\n')
            if (s.body.isNotBlank()) {
                val body = if (s.body.length > 4000) s.body.take(4000) + "\n…[该段已截断]" else s.body
                sb.append(body.trimEnd()).append('\n')
            }
        }
        sb.append("\n这些是「资源被谁占着」的事实，不是根因结论。")
        sb.append("要把它和崩溃/ANR 对上，用 timeline 看时间是否吻合，用 search_logs 找对应的日志行。")
        sb.toString()
    }

    // ── 工具函数 ─────────────────────────────────────────────

    /**
     * 崩溃是哪个应用的？只给 `pid 10128` 用户看不懂，`com.follow.clash` 才看得懂。
     *
     * 先查进程名表（会话期间每 10 秒刷一次）；表里没有就回崩溃本体里找——
     * native 崩溃头自己带进程名（`Fatal signal 6 ... pid 10128 (dev.loglens)`），
     * Java 崩溃带 `Process: xxx, PID: 10128`。两处都没有就不编，返回 null。
     */
    private val PID_NAME_RE = Regex("""pid\s+(\d+)\s+\(([A-Za-z0-9_.:$-]+)\)""")
    private val PROC_LINE_RE = Regex("""Process:\s*([A-Za-z0-9_.:$-]+),\s*PID:\s*(\d+)""")

    private fun procNameOf(pid: Int, kept: List<LogEntry>): String? {
        if (pid <= 0) return null
        runCatching { AppGraph.procs.nameOf(pid) }.getOrNull()?.let { if (it.isNotBlank()) return it }

        // 第一轮：不带 e.pid 预筛，直接按行内自带的 PID 比对。
        // AndroidRuntime 的 `Process: x, PID: n` 这一行在 logcat 里的 pid 字段经常是 0，
        // level 也解析不出来（实测显示成 `·`）。原来先用 `if (e.pid != pid) continue`
        // 过一遍，正好把唯一能给出进程名的那行筛掉了——于是 JAVA 崩溃只剩「pid 17420」，
        // 而同一次 native 崩溃因为 `Fatal signal … pid n (pkg)` 是同一行，反而认得出来。
        for (e in kept) {
            PROC_LINE_RE.find(e.message)?.let { m ->
                if (m.groupValues[2].toIntOrNull() == pid) return m.groupValues[1]
            }
        }
        // 第二轮：`Fatal signal … in tid n (t) pid m (pkg)` 这种自带进程名的一行
        for (e in kept) {
            if (e.pid != pid) continue
            PID_NAME_RE.find(e.message)?.let { m ->
                if (m.groupValues[1].toIntOrNull() == pid) return m.groupValues[2]
            }
        }
        return null
    }

    /**
     * 去掉正文尾部「消息部分是空」的续行。
     *
     * 实测 get_crash 的最后一行是 `L4429 | 01:20:39.712 ·/AndroidRuntime: `——
     * 行号、时间、tag 都在，消息为空。这种行对读的人没有信息，却被算进
     * list_crashes 报的「本体 N 行」里，看起来像多收了不属于这次崩溃的内容。
     * 只在「行里有 `|` 且 `: ` 之后全空白」时才裁，认不出格式就原样返回。
     */
    private fun dropTrailingBlankBody(text: String): String {
        val ls = text.trimEnd('\n').lines().toMutableList()
        while (ls.isNotEmpty()) {
            val line = ls.last()
            if (!line.contains("|") || !line.contains(": ")) break
            val msg = line.substringAfter(": ")
            if (msg.isNotBlank()) break
            ls.removeAt(ls.size - 1)
        }
        return ls.joinToString("\n")
    }

    /**
     * 「limit 被夹了」的统一说明。
     *
     * 原来每个工具各写一句「超出 1..N，已按 X 处理」，对 limit=0 / 负数也是这句——
     * 0 是低于下限，方向说反了。实测 list_apps({limit:0}) 读到「超出 1..200 单次上限」。
     */
    private fun limitNoteOf(raw: Int, lo: Int, hi: Int, coerced: Int, unit: String = ""): String = when {
        raw == coerced -> ""
        raw < lo -> "注意：limit=$raw 小于下限，已按 $coerced 处理（范围 $lo..$hi$unit）。\n"
        else -> "注意：limit=$raw 超出 $lo..$hi，已按 $coerced 处理。\n"
    }

    /**
     * 一段行覆盖多少秒。
     *
     * 用 [CrashEpisodes.parseTime] 而不是 [LogTime.millisOf]：后者对带年份的完整时间戳
     * 返回过 null（实测 5000 行窗口的时间跨度算不出来，提示退化成「很短一段」）。
     * 这里两个都给不出来的情况才算算不出。
     */
    private fun spanSecondsOf(list: List<LogEntry>): Double? {
        if (list.size < 2) return null
        // 首尾相减只在「窗口按时间有序」时才对。events 回放会把几天前的行混进来，
        // 实测首尾相减算出 248 秒，而窗口真正的跨度是 33827 秒。这里取真实 min/max。
        var minMs = Long.MAX_VALUE
        var maxMs = 0L
        for (e in list) {
            val ms = CrashEpisodes.parseTime(e.time)
            if (ms <= 0L) continue
            if (ms < minMs) minMs = ms
            if (ms > maxMs) maxMs = ms
        }
        if (minMs == Long.MAX_VALUE || maxMs <= 0L) return null
        return (maxMs - minMs) / 1000.0
    }

    /** 与界面列表、AI 弹窗完全相同的行格式，用户能用同一串文本在两处对着看 */
    private fun format(e: LogEntry): String = buildString {
        if (e.time.isNotEmpty()) append(e.time).append(' ')
        append(e.level.letter).append('/').append(e.tag)
        if (e.pid > 0) append('(').append(e.pid).append(')')
        append(": ")
        // RAW 行里有相当一部分正文本来就是空的（thermal-service 一路都是 `·/tag: `），
        // 原样拼出来就是「原生 tag 后面一片空白」，看着像解析失败或丢内容。
        // 显式标出「没有正文」，让调用方知道这是源数据如此，不是我们没抓到。
        if (e.message.isEmpty()) append("(这一行没有正文，logcat 原样就是空)") else append(e.message)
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

    /**
     * 绝对时间点 → 毫秒。`since` 和 get_crash 的 `time` 现在共用同一套写法，
     * 只给日期时补 00:00:00（否则「2026-12-31」会被当成解析失败）。
     */
    private fun absTimeOf(raw: String): Long? {
        var v = raw.trim().replace('T', ' ')
        if (v.isEmpty()) return null
        LogTime.millisOf(v)?.let { return it }
        // 只给日期：2026-12-31
        if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(v)) {
            return LogTime.millisOf("$v 00:00:00.000")
        }
        // 缺秒或缺毫秒：2026-12-31 00:00 / 2026-12-31 00:00:00。
        // 这三种写法人都会写，LogTime 的严格正则要求有毫秒，所以先补全再解析——
        // 1.6.53 只补了「只给日期」一种，`2026-12-31 00:00:00` 仍然被拒。
        if (Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}(:\d{2})?$""").matches(v)) {
            if (v.count { it == ':' } == 1) v += ":00"
            return LogTime.millisOf("$v.000")
        }
        return null
    }
}
