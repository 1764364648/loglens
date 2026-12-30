package dev.loglens.data

/**
 * 各家 OpenAI 兼容端点的差异表。
 *
 * 都叫「OpenAI 兼容」，但前缀缓存这件事每家规则不一样，只有三处需要真适配：
 *
 * | 家 | 命中字段 | 最小可缓存 token | 能改 TTL |
 * |---|---|---|---|
 * | DeepSeek | `usage.prompt_cache_hit_tokens` | 按 64 token 为单位落盘 | 否（自动） |
 * | OpenAI | `usage.prompt_tokens_details.cached_tokens` | 1024 | 否（自动） |
 * | Kimi | `prompt_tokens_details` 内 breakdown / `cache_read_input_tokens` | 几百量级 | 是（`prompt_cache_options.ttl` 5m/1h） |
 * | Gemini | `prompt_tokens_details.cached_tokens`，原生是 `usageMetadata.cachedContentTokenCount` | flash 1024 / pro 4096 | 否（隐式，尽力而为） |
 * | 通义 / GLM | 多数不返回缓存字段 | 各家不同 | 否 |
 *
 * 最小 token 这一列很关键：我们一次发的日志片段常常只有几百 token，
 * 就算完全重复也根本达不到门槛。不把这个说清楚，用户看到的「命中 0」
 * 会像是缓存坏了。
 */
data class AiProvider(
    val id: String,
    val label: String,
    /** 直接写进设置页的 Base URL（不含结尾斜杠） */
    val baseUrl: String,
    /** 这个端点常用的默认模型，用户仍可改 */
    val defaultModel: String,
    /** 前缀可被缓存的最小输入 token 数；0 表示这家不公开或不返回 */
    val cacheMinTokens: Int,
    /** 是否支持用 prompt_cache_options 指定 TTL（目前只有 Kimi 系） */
    val ttlParam: Boolean = false,
) {
    val isCustom: Boolean get() = id == ID_CUSTOM
}

const val ID_CUSTOM = "custom"

/** 设置页按顺序摆出来的预设；最后一项是自定义 */
val AI_PROVIDERS: List<AiProvider> = listOf(
    AiProvider("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", 64),
    AiProvider("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", 1024),
    AiProvider("kimi", "Kimi", "https://api.moonshot.cn/v1", "kimi-k3", 256, ttlParam = true),
    AiProvider("qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus", 1024),
    AiProvider("glm", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus", 1024),
    AiProvider(
        "gemini", "Gemini",
        "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash", 1024
    ),
    AiProvider(ID_CUSTOM, "自定义", "", "", 0),
)

/**
 * 按 Base URL 认出是哪家。认不出就当自定义：宁可不给建议，
 * 也不要拿 OpenAI 的 1024 去解释别人的行为。
 */
fun providerOf(baseUrl: String): AiProvider {
    val u = baseUrl.lowercase()
    return AI_PROVIDERS.firstOrNull { p ->
        !p.isCustom && p.baseUrl.isNotBlank() &&
            u.contains(p.baseUrl.removePrefix("https://").substringBefore('/'))
    } ?: AI_PROVIDERS.first { it.isCustom }
}

/**
 * 结果行上那句缓存说明。
 *
 * 三种情况分开讲，因为它们的含义完全不同：
 * 命中 → 真的省了钱；太短 → 根本没资格进缓存，不是坏了；够长但没命中 → 前缀变了或过期了。
 */
fun cacheNote(hit: Int, promptTokens: Int, provider: AiProvider): String {
    if (hit > 0) return "命中缓存 $hit / $promptTokens token"
    val min = provider.cacheMinTokens
    return when {
        min > 0 && promptTokens in 1 until min ->
            "本次 $promptTokens token，未达 ${provider.label} 的缓存门槛 $min，不会命中"
        min > 0 -> "本次没命中缓存（前缀变了或已过期）"
        else -> "本次没命中缓存"
    }
}
