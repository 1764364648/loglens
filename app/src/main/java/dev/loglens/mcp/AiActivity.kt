package dev.loglens.mcp

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * AI 通过 MCP 动手时的「实时看板」。
 *
 * 之前 MCP 纯粹是个后台口子：AI 在那边换应用、开采集、搜日志，手机上除了采集状态
 * 什么都不动——用户只看到「空闲」和一个不是 AI 选的那个应用，根本不知道 AI 干了什么。
 *
 * 这里记四样东西，正好回答「AI 现在在干嘛、动了谁、用了什么参数、结果怎么样」：
 *   now       正在跑的那一步（同一时刻只有一个：MCP 调用串行排队）
 *   recent    刚跑完的几步，新的在前
 *   targetPkg 最近被 AI 碰过的应用——主页那张「目标应用」卡片要跟着它变
 *   nav       跳转意图（用户可以选择不跳，看板照样看得到）
 *
 * 只存内存，不落盘：它表达的是「此刻正在发生」，重启后没有意义。
 */
object AiActivity {

    /** 该跳哪一页。和 MainActivity 的 Screen 一一对应，别在这里引 UI 类型。 */
    enum class Where { Logs, Diag, None }

    data class Step(
        val at: Long,
        val tool: String,
        val pkg: String,
        /** 参数摘要，例如 `query="level:e", limit=50` */
        val args: String,
        /** 一句话：这步在干什么（进行中时是「正在…」，结束后是结果摘要） */
        val text: String,
        /** 耗时毫秒；进行中为 0 */
        val costMs: Long,
        val running: Boolean,
        val failed: Boolean
    )

    const val KEEP = 40

    val now = MutableStateFlow<Step?>(null)

    val recent = MutableStateFlow<List<Step>>(emptyList())

    /** 最近被 AI 碰过的包名；空串表示还没动过。主页卡片按它切。 */
    val targetPkg = MutableStateFlow("")

    /** 上一次碰应用的时间：界面上只在「还新鲜」的时候把它当成 AI 当前目标 */
    val targetAt = MutableStateFlow(0L)

    /** 跳转意图。没有 Activity 在前台时自然没人收，别积压。 */
    val nav = MutableSharedFlow<Where>(extraBufferCapacity = 4)

    /**
     * 是否跟着 AI 跳页。**默认关**：跳页是打扰，看板才是主菜；
     * 想要「自己跳过去看」的人在面板上打开就行。
     */
    @Volatile
    var follow: Boolean = false

    private var startedAt: Long = 0L

    fun begin(tool: String, pkg: String, args: String) {
        startedAt = System.currentTimeMillis()
        if (pkg.isNotBlank()) { targetPkg.value = pkg; targetAt.value = System.currentTimeMillis() }
        now.value = Step(startedAt, tool, pkg, args, "正在" + actionOf(tool), 0L, true, false)
    }

    fun end(tool: String, pkg: String, args: String, summary: String) {
        val cost = if (startedAt > 0L) System.currentTimeMillis() - startedAt else 0L
        remember(Step(System.currentTimeMillis(), tool, pkg, args, digestOf(summary), cost, false, false))
    }

    fun fail(tool: String, pkg: String, args: String, message: String) {
        val cost = if (startedAt > 0L) System.currentTimeMillis() - startedAt else 0L
        remember(
            Step(
                System.currentTimeMillis(), tool, pkg, args,
                "失败：" + message.lineSequence().firstOrNull().orEmpty().take(80),
                cost, false, true
            )
        )
    }

    private fun remember(step: Step) {
        now.value = null
        startedAt = 0L
        recent.value = (listOf(step) + recent.value).take(KEEP)
        if (step.pkg.isNotBlank()) { targetPkg.value = step.pkg; targetAt.value = System.currentTimeMillis() }
    }

    /** 按操作性质决定要不要把人拉到对应页面（只在用户开了开关时生效） */
    fun jumpFor(tool: String) {
        if (!follow) return
        val where = when (tool) {
            "start_capture", "search_logs", "get_context" -> Where.Logs
            "app_profile", "timeline", "binder_stats", "resource_report",
            "list_crashes", "get_crash" -> Where.Diag
            else -> Where.None
        }
        if (where != Where.None) nav.tryEmit(where)
    }

    /** 用户自己选了应用：AI 那个目标立刻作废，别让卡片显示的还是 AI 碰过的那个 */
    fun clearTarget() {
        targetPkg.value = ""
        targetAt.value = 0L
    }

    fun clear() {
        now.value = null
        recent.value = emptyList()
        targetPkg.value = ""
        targetAt.value = 0L
        startedAt = 0L
    }

    /** 工具名的中文说法：界面上直接给 tool id 像在报错栈 */
    fun titleOf(tool: String): String = when (tool) {
        "loglens_status" -> "看状态"
        "list_crashes" -> "列崩溃"
        "get_crash" -> "取崩溃详情"
        "search_logs" -> "搜日志"
        "get_context" -> "取上下文"
        "list_apps" -> "列应用"
        "start_capture" -> "开始采集"
        "control_capture" -> "控制采集"
        "recheck_channel" -> "复查通道"
        "app_profile" -> "看应用概况"
        "timeline" -> "排时间线"
        "binder_stats" -> "看 binder"
        "resource_report" -> "看资源占用"
        else -> tool
    }

    private fun actionOf(tool: String): String = when (tool) {
        "start_capture" -> "开采集"
        "control_capture" -> "改采集状态"
        "search_logs" -> "搜日志"
        "get_context" -> "取这段日志的上下文"
        "list_apps" -> "翻应用列表"
        "list_crashes" -> "数崩溃"
        "get_crash" -> "看崩溃详情"
        "timeline" -> "排事件时间线"
        "binder_stats" -> "看 binder 日志"
        "app_profile" -> "取应用概况"
        "resource_report" -> "查资源占用"
        "recheck_channel" -> "复查读取通道"
        "loglens_status" -> "看采集状态"
        else -> "调用 $tool"
    }

    /**
     * 回包太长，看板上只留第一句有信息量的。
     * 跳过「注意：」「口径：」这类前缀行 —— 它们对「刚才干了什么」没帮助。
     */
    private fun digestOf(summary: String): String {
        val skip = listOf("注意：", "口径：", "说明：")
        val one = summary.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && skip.none { p -> it.startsWith(p) } }
            ?: summary.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: "完成"
        return if (one.length > 80) one.take(80) + "…" else one
    }
}
