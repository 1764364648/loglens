package dev.loglens.mcp

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * AI 通过 MCP 动手时的「实时看板」。
 *
 * 之前 MCP 纯粹是个后台口子：AI 在那边换应用、开采集、搜日志，手机上除了采集状态
 * 什么都不动——用户只看到「空闲」和一个不是 AI 选的那个应用，根本不知道 AI 干了什么。
 * 这个对象就是那条线：每一次工具调用都先 announce（现在在干什么、动的是谁），
 * 结束后再登记结果，并按操作性质发一次「该给人看哪一页」的跳转意图。
 *
 * 只存内存，不落盘：它表达的是「此刻正在发生」，重启后没有意义。
 */
object AiActivity {

    /** 该跳哪一页。和 MainActivity 的 Screen 一一对应，别在这里引 UI 类型。 */
    enum class Where { Logs, Diag, Logs_Then_Diag, None }

    data class Step(
        val at: Long,
        val tool: String,
        val pkg: String,
        /** 一句话：这步在干什么（进行中时是「正在…」，结束后是结果摘要） */
        val text: String,
        val running: Boolean
    )

    const val KEEP = 20

    /** 正在跑的那一步（同一时刻只有一个：MCP 调用是串行排队的） */
    val now = MutableStateFlow<Step?>(null)

    /** 刚跑完的几步，新的在前 */
    val recent = MutableStateFlow<List<Step>>(emptyList())

    /** 跳转意图。没有 Activity 在前台时自然没人收，别积压：extraBufferCapacity 小一点 */
    val nav = MutableSharedFlow<Where>(extraBufferCapacity = 4)

    /**
     * 是否跟着 AI 跳页。默认开：用户要的就是「AI 在动，我能看见」。
     * 关掉之后看板还在，只是不再抢屏。
     */
    @Volatile
    var follow: Boolean = true

    fun begin(tool: String, pkg: String) {
        now.value = Step(System.currentTimeMillis(), tool, pkg, "正在" + actionOf(tool), true)
    }

    /**
     * 结束。summary 是回包正文，这里只留第一句能看懂的话——
     * 完整回包在 MCP 客户端那边，界面上放全文反而看不清。
     */
    fun end(tool: String, pkg: String, summary: String) {
        val one = summary.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("注意：") }
            ?: "完成"
        val text = if (one.length > 64) one.take(64) + "…" else one
        val step = Step(System.currentTimeMillis(), tool, pkg, text, false)
        now.value = null
        recent.value = (listOf(step) + recent.value).take(KEEP)
    }

    fun fail(tool: String, pkg: String, message: String) {
        val text = "失败：" + (message.take(48))
        now.value = null
        recent.value = (listOf(Step(System.currentTimeMillis(), tool, pkg, text, false)) + recent.value)
            .take(KEEP)
    }

    /** 按操作性质决定要不要把人拉到对应页面 */
    fun jumpFor(tool: String) {
        if (!follow) return
        val where = when (tool) {
            // 换了目标 / 开了新会话：直接给日志页，人会看到行在滚
            "start_capture" -> Where.Logs
            "search_logs", "get_context" -> Where.Logs
            // 诊断类：进程表、时间线、binder、资源、崩溃清单，都在诊断页
            "app_profile", "timeline", "binder_stats", "resource_report",
            "list_crashes", "get_crash" -> Where.Diag
            // status / list_apps / recheck_channel / control_capture 不抢屏：
            // 这几个是「问一句」或「收尾」，把人从正在看的页面拽走只会烦
            else -> Where.None
        }
        if (where != Where.None) nav.tryEmit(where)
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
}
