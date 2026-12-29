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
    private const val MAX_TOKENS = 1200

    sealed class Outcome {
        data class Ok(val answer: String) : Outcome()
        data class Fail(val message: String) : Outcome()
    }

    private const val SYSTEM = """你是 Android 日志分析助手，只做一件事：把用户给的 logcat 片段讲清楚。
规则：
1. 只依据给定片段推理，不要编造片段里没有的类名、方法名、堆栈帧。
2. 每条结论后面必须标依据行号，写成（L12）这种形式，行号必须是片段里真实存在的 L 编号。
3. 如果片段不足以定位，直接说「不足以定位」，并说明还需要哪类日志（比如 crash buffer、tombstone、更早的上下文），不要猜。
4. 用简体中文，结构固定：现象 / 根因 / 证据行号 / 怎么修 / 还需补充什么。总长控制在 400 字内。"""

    suspend fun analyze(
        cfg: AiConfig,
        segment: PreparedSegment,
        question: String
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
                "messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", SYSTEM))
                    put(JSONObject().put("role", "user").put("content", userPrompt(segment, question)))
                }
            )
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

    private fun userPrompt(segment: PreparedSegment, question: String): String = buildString {
        append("下面是 Android logcat 片段，每行以 L<序号> 开头。\n")
        append("总行数：${segment.lines.size}；已脱敏：${if (segment.redacted) "是" else "否"}\n\n")
        append("```\n").append(segment.text).append("\n```\n\n")
        append("请回答：")
        append(question.ifBlank { "这段日志里出了什么错？根因是什么？具体怎么修？" })
    }

    private fun parseAnswer(body: String): Outcome = runCatching {
        val arr = JSONObject(body).optJSONArray("choices")
        val first = arr?.optJSONObject(0)
        val content = first?.optJSONObject("message")?.optString("content", "").orEmpty()
        if (content.isBlank()) {
            val reason = first?.optString("finish_reason", "").orEmpty()
            Outcome.Fail(if (reason.isBlank()) "模型返回空内容" else "模型返回空内容（finish_reason=$reason）")
        } else {
            Outcome.Ok(content.trim())
        }
    }.getOrElse { Outcome.Fail("看不懂的响应：${body.take(200)}") }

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
