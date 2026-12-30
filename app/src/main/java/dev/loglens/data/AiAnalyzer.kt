package dev.loglens.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenAI 兼容的 /chat/completions 调用。
 *
 * 只用 java.net.HttpURLConnection：为这一个功能引 OkHttp 会多一份依赖和一份攻击面，
 * 而请求体就是一段 JSON，标准库够用。
 *
 * 这里任何一行都不打日志：请求头里有 API Key，请求体里有用户日志，
 * LogLens 自己就在抓 logcat，打进日志等于把两样东西一起写进导出文件。
 */
object AiAnalyzer {

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 90_000
    private const val MAX_TOKENS = 1600

    sealed class Outcome {
        data class Ok(
            val answer: String,
            /** 本次输入里命中服务端前缀缓存的 token 数；0 表示没命中或端点没返回 */
            val cacheHit: Int = 0,
            /** 本次输入的总 token 数，用来判断有没有达到这家的缓存门槛 */
            val promptTokens: Int = 0
        ) : Outcome()
        data class Fail(val message: String) : Outcome()
    }

    /**
     * 一轮已经发生过的对话。
     *
     * 追问时把上一轮的「问」和「答」按原样带回去，模型才知道用户在接着说什么；
     * 片段本身只发一次（首轮的 user 消息里已经包含），追问只追加问题，
     * 否则每问一句都要把几十行日志重发一遍，token 成倍涨还容易把重点冲淡。
     */
    data class Turn(val role: String, val content: String)

    /**
     * 日志之外、但排查崩溃必须知道的运行环境。
     *
     * 这些信息 logcat 里通常没有：一个 `NullPointerException` 在 Android 12 和 14 上、
     * 在 AOSP 和某家 ROM 上，根因可能完全不同。以前只发日志正文，模型只能靠猜版本。
     *
     * 字段全部由调用方填字符串（不在数据层读 Build）：这样单测不必起设备，
     * 也能保证「发出去的环境描述」和「实际看到的内容」一致。
     */
    data class AnalyzeEnv(
        /** 如 `Android 14（SDK 34）` */
        val os: String = "",
        /** 如 `Xiaomi 23127PN0CC` */
        val device: String = "",
        /** 是否已经导入过符号文件（mapping / .so） */
        val symbolicated: Boolean = false,
        /** 崩溃类型：Java 异常 / ANR / Native 崩溃；非崩溃分析留空 */
        val kind: String = "",
        /** 同一签名在本次会话里出现过几次，0 表示未知 */
        val repeats: Int = 0
    )

    internal const val SYSTEM = """你是 Android 崩溃排查专家。用户给你一段带行号的 logcat 片段，你要据实说清它出了什么问题、根因在哪、怎么修。

硬约束：
1. 事实与推断分开。引用必须逐字照抄片段原文并标行号：正文行写成「（L12）原文」，H 前缀的历史行写成「（H3）原文」。片段里没有的类名、方法名、堆栈帧、库行为、设备行为、版本号，一律不许写；涉及具体版本或库的实现细节，就标「需查证」。
2. 每条结论标置信度：高（有直接证据行）/ 中 / 低。只有「高」能写成断言，中低必须带保留词。
3. 行内带 `>>` 的是崩溃头，也就是症状从这一行开始被记录下来。它通常不是根因点：真正的 bug 常在上游调用、回调来源、或状态被提前清空的地方。不要只看崩溃头或栈顶帧就下结论，要往回调链和数据来源上追。
4. 假设最多 3 个，按可能性从高到低排。每个假设都要写：依据哪几行（引原文）+ 一个能确认或排除它的具体检查动作。没有依据的假设直接删掉。
5. 按崩溃类型分流：Java 异常沿 Caused by 由内向外读，最内层是直接原因、最外层是用户看到的症状，中间层不能跳过不提；ANR 只看主线程在这段时间卡在哪（锁 / IO / binder / 广播），不要扯到别的线程；native 崩溃看 signal、fault addr，以及第一个属于应用或第三方的 .so 帧。
6. 同一个栈被重复打印（多行同栈、多进程同栈）只算一次崩溃，不要报成多次。
7. 不同 pid / tid 的行是并行打印的，行序不等于时序；跨进程的行不要串成一条因果链，除非片段里有明确的传递证据。
8. 证据不够就直接写「仅凭这段日志定位不了」，然后说清两件事：这段日志能排除掉什么、还剩哪几种可能。不要要求用户再提供这段日志之外的材料（tombstone、ANR traces 之类）——他手上只有这段日志；也不要补一个看起来像样的猜测。
9. 输入标「已脱敏」时，标识串是替换后的短码（如 <hex:9f8a>）；不要试图还原，也不要在回答里重复整串。
10. 「怎么修」分两栏：应用自己代码能改的；第三方库或系统侧（OEM、ROM、Android 版本）的。后者给可绕过的办法，不要写「等厂商修」。
11. 输出简体中文、纯文本：不用 Markdown 表格、代码围栏、emoji、加粗，因为要显示在手机小窗里。
12. 结构固定四段，小标题就用下面这几个词，别自创：现象 / 最可能的根因 / 证据 / 怎么修。不要额外加「还缺什么」这类段——用户手上就只有这段日志，问他要日志以外的材料没有意义。
    总长 400 字内；复杂崩溃可到 700 字，仍不许注水。写完回看一遍，删掉任何没有原文依据的话。"""

    suspend fun analyze(
        cfg: AiConfig,
        segment: PreparedSegment,
        question: String,
        env: AnalyzeEnv = AnalyzeEnv(),
        /** 追问时把之前几轮带上；为空就是首轮 */
        prior: List<Turn> = emptyList()
    ): Outcome = withContext(Dispatchers.IO) {
        val key = cfg.apiKey() ?: return@withContext Outcome.Fail("还没填 API Key")
        if (segment.text.isBlank()) return@withContext Outcome.Fail("没有可发送的日志")

        val url = runCatching { URL(cfg.baseUrl + "/chat/completions") }.getOrNull()
            ?: return@withContext Outcome.Fail("Base URL 格式不对：${cfg.baseUrl}")

        val payload = JSONObject().apply {
            put("model", cfg.model)
            put("temperature", 0.2)
            put("max_tokens", MAX_TOKENS)
            put(
                "messages",
                JSONArray().apply {
                    buildMessages(segment, question, env, prior).forEach {
                        put(JSONObject().put("role", it.role).put("content", it.content))
                    }
                }
            )
            // 只有 Kimi 系支持顶层 prompt_cache_options。追问间隔经常超过默认 5 分钟，
            // 一旦过期就要重新写一次缓存（写入是额外收费的）；标 1h 后命两次就覆盖多付的写入费。
            // 别家传未知字段可能被网关 400，所以只对这家的 host 加。
            if (providerOf(cfg.baseUrl).ttlParam) {
                put("prompt_cache_options", JSONObject().put("mode", "implicit").put("ttl", "1h"))
            }
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $key")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()

            if (code !in 200..299) {
                return@withContext Outcome.Fail(httpError(code, body))
            }
            parseAnswer(body)
        } catch (t: Throwable) {
            // 只报异常类型和短消息，绝不把请求内容带进异常文案
            Outcome.Fail("请求失败：${t.javaClass.simpleName} ${t.message.orEmpty().take(100)}")
        } finally {
            conn?.disconnect()
        }
    }

    /** /models 的返回：让用户从真正可用的模型里选，而不是靠记忆猜模型名 */
    sealed class Models {
        data class Ok(val ids: List<String>) : Models()
        data class Fail(val message: String) : Models()
    }

    /**
     * 拉 {base}/models。OpenAI 兼容端点都有这个接口，DeepSeek、智谱、本地网关同理。
     * 与 analyze 一样不打任何日志：请求头里带 Key。
     */
    suspend fun listModels(baseUrl: String, key: String): Models = withContext(Dispatchers.IO) {
        if (key.isBlank()) return@withContext Models.Fail("先填 API Key")
        val url = runCatching { URL(baseUrl.trimEnd('/') + "/models") }.getOrNull()
            ?: return@withContext Models.Fail("Base URL 格式不对：$baseUrl")

        var conn: HttpURLConnection? = null
        try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code !in 200..299) return@withContext Models.Fail(httpError(code, body))

            val arr = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull()
                ?: return@withContext Models.Fail("这个端点没返回 data 数组，可能不是 OpenAI 兼容接口")
            val ids = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                if (id.isNotBlank() && id !in ids) ids.add(id)
            }
            if (ids.isEmpty()) Models.Fail("端点没返回任何模型") else Models.Ok(ids.sorted())
        } catch (t: Throwable) {
            Models.Fail("拉取失败：${t.javaClass.simpleName} ${t.message.orEmpty().take(100)}")
        } finally {
            conn?.disconnect()
        }
    }

    internal fun userPrompt(
        segment: PreparedSegment,
        question: String,
        env: AnalyzeEnv = AnalyzeEnv()
    ): String = buildString {
        // 环境块放在日志之前：模型先知道「这是什么机器、栈是不是混淆的」，
        // 再读日志，才不会把混淆帧当真实类名去推业务逻辑。
        val envLines = ArrayList<String>(4)
        if (env.os.isNotBlank()) envLines.add("系统：${env.os}")
        if (env.device.isNotBlank()) envLines.add("设备：${env.device}")
        if (env.kind.isNotBlank()) {
            envLines.add(
                "崩溃类型：${env.kind}" + if (env.repeats > 1) "（本次会话同签名已出现 ${env.repeats} 次）" else ""
            )
        }
        envLines.add(
            if (env.symbolicated) {
                "栈状态：已导入符号文件，帧名多半已还原；仍看不清的帧不要猜。"
            } else {
                "栈状态：未导入符号文件。若出现 a.b.c() 这类短包名的帧，那是 R8 混淆后的名字，" +
                    "不要按字面推断真实类名或业务含义；需要确认真名就说明要 mapping。"
            }
        )
        append("【运行环境】\n").append(envLines.joinToString("\n")).append("\n\n")

        append("下面是 Android logcat 片段，每行以 L<序号> 开头，行号可以直接引用。\n")
        append("总行数：${segment.lines.size}")
        append("；已脱敏：${if (segment.redacted) "是" else "否"}")
        if (segment.collapsedLines > 0) {
            append("；重复行已折叠：${segment.collapsedLines} 行（同一栈刷屏或重复崩溃，已合成一条）")
        }
        if (segment.crashKinds > 0) {
            append("；片段里不同崩溃签名：${segment.crashKinds} 种")
        } else {
            append("；片段里没有识别到崩溃头（可能只有普通错误日志）")
        }
        if (segment.crashHeads > 0) {
            append("；行内带 >> 的是崩溃头，共 ${segment.crashHeads} 行")
        }
        if (segment.historyLines > 0) {
            append("；最前面 H 前缀的 ${segment.historyLines} 行是从磁盘日志回读的、" +
                "已经滚出内存窗口的更早前因，与正文同等可信")
        }
        append("\n\n")
        append("```\n").append(segment.text).append("\n```\n\n")
        append("请回答：")
        append(question.ifBlank { "这段日志里发生了什么问题？最可能的根因是什么？具体怎么修？" })
    }

    private fun parseAnswer(body: String): Outcome = runCatching {
        val root = JSONObject(body)
        val arr = root.optJSONArray("choices")
        val first = arr?.optJSONObject(0)
        val content = first?.optJSONObject("message")?.optString("content", "").orEmpty()
        if (content.isBlank()) {
            val reason = first?.optString("finish_reason", "").orEmpty()
            Outcome.Fail(if (reason.isBlank()) "模型返回空内容" else "模型返回空内容（finish_reason=$reason）")
        } else {
            Outcome.Ok(content.trim(), cacheHitTokens(root), promptTokens(root))
        }
    }.getOrElse { Outcome.Fail("看不懂的响应：${body.take(200)}") }

    /**
     * 这次输入里有多少 token 走了服务端前缀缓存。
     *
     * 追问时片段不重发，效果全靠这个机制：DeepSeek 只完整匹配「已落盘的缓存前缀单元」才命中，
     * 命中价是未命中的 1/50。把数字显示给用户，等于让他自己确认「片段真的没再发一遍」。
     * 兼容两种字段：`prompt_cache_hit_tokens`（Chat Completions 口径）和
     * `prompt_tokens_details.cached_tokens`（部分端点只给这个）。
     */
    internal fun cacheHitTokens(root: JSONObject): Int {
        val usage = root.optJSONObject("usage") ?: return 0
        return maxOf(
            // DeepSeek：顶层直给
            usage.optInt("prompt_cache_hit_tokens", 0),
            // OpenAI / Gemini(兼容层) / Kimi(Chat)：细节里给
            usage.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", 0) ?: 0,
            // Anthropic 原生 / Kimi(Messages)：换个名字
            usage.optInt("cache_read_input_tokens", 0),
            // Gemini 原生（万一网关把 usageMetadata 原样透传）
            usage.optJSONObject("usageMetadata")?.optInt("cachedContentTokenCount", 0) ?: 0,
        )
    }

    /** 本次输入总 token，各家字段名不同，按顺序取第一个有的 */
    internal fun promptTokens(root: JSONObject): Int {
        val usage = root.optJSONObject("usage") ?: return 0
        val v = usage.optInt("prompt_tokens", 0)
        if (v > 0) return v
        val meta = usage.optJSONObject("usageMetadata")
        return meta?.optInt("promptTokenCount", 0) ?: 0
    }

    private fun httpError(code: Int, body: String): String {
        val msg = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        val hint = when (code) {
            401, 403 -> "Key 无效或没有权限"
            404 -> "路径不对，Base URL 应该以 /v1 结尾这类形式，不含 /chat/completions"
            429 -> "额度或频率超了，等一会儿再试"
            in 500..599 -> "服务端错误，稍后重试"
            else -> ""
        }
        return buildString {
            append("HTTP $code")
            if (hint.isNotEmpty()) append("（").append(hint).append("）")
            if (msg.isNotBlank()) append("：").append(msg.take(200))
        }
    }
}

/**
 * 组 messages。
 *
 * 抽出来是为了能单测：追问最容易错的地方就是「片段被重发一遍」——
 * 那会让 token 翻倍，还会把模型注意力从追问本身拽回日志。
 */
internal fun buildMessages(
    segment: PreparedSegment,
    question: String,
    env: AiAnalyzer.AnalyzeEnv,
    prior: List<AiAnalyzer.Turn>
): List<AiAnalyzer.Turn> = buildList {
    add(AiAnalyzer.Turn("system", AiAnalyzer.SYSTEM))
    if (prior.isEmpty()) {
        add(AiAnalyzer.Turn("user", AiAnalyzer.userPrompt(segment, question, env)))
    } else {
        // 首轮保持原样（片段 + 环境 + 空问题），后面按原顺序接上，最后是这次的追问
        add(AiAnalyzer.Turn("user", AiAnalyzer.userPrompt(segment, "", env)))
        addAll(prior)
        add(AiAnalyzer.Turn("user", question))
    }
}
