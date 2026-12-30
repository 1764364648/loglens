package dev.loglens.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示词契约测试。
 *
 * 这些断言不检查措辞好不好听，只钉住「哪几条约束必须有」——
 * 它们是踩过坑换来的（报错帧≠bug 帧、ANR 要只看主线程、不能编造库行为、
 * 输出要能在手机小窗里读），删掉任何一条都会让回答重新变得不可核对。
 *
 * 措辞可以改，语义不能删；改文案时同步改这里的断言即可。
 */
class AiPromptTest {

    private fun seg(
        lines: List<String>,
        redacted: Boolean = true,
        collapsed: Int = 0,
        crashKinds: Int = 0,
        crashHeads: Int = 0,
        historyLines: Int = 0
    ) = PreparedSegment(
        lines = lines,
        text = lines.joinToString("\n"),
        rawChars = lines.sumOf { it.length },
        redacted = redacted,
        ids = lines.indices.map { it.toLong() },
        collapsedLines = collapsed,
        crashKinds = crashKinds,
        crashHeads = crashHeads,
        historyLines = historyLines
    )

    @Test
    fun `system 要求引用逐字原文而不只是行号`() {
        assertTrue(AiAnalyzer.SYSTEM.contains("逐字照抄"))
        assertTrue(AiAnalyzer.SYSTEM.contains("（L12）原文"))
    }

    @Test
    fun `system 禁止编造片段外的类名方法帧库行为与版本`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("类名"))
        assertTrue(s.contains("库行为"))
        assertTrue(s.contains("设备行为"))
        assertTrue(s.contains("版本号"))
        assertTrue(s.contains("需查证"))
    }

    @Test
    fun `system 要求置信度分级且只有高置信能写成断言`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("置信度"))
        assertTrue(s.contains("高"))
        assertTrue(s.contains("保留词"))
    }

    @Test
    fun `system 明确崩溃头与栈顶帧都不是根因点`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("不是根因点"))
        assertTrue(s.contains("栈顶帧"))
        assertTrue(s.contains("上游调用"))
    }

    @Test
    fun `system 对崩溃类型分流`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("Caused by"))
        assertTrue(s.contains("主线程"))
        assertTrue(s.contains("signal"))
        assertTrue(s.contains("fault addr"))
        assertTrue(s.contains(".so"))
    }

    @Test
    fun `system 要求假设最多三个且每个配可执行的检查`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("最多 3 个"))
        assertTrue(s.contains("确认或排除"))
    }

    @Test
    fun `system 禁止 markdown 表格与代码围栏`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains("Markdown 表格"))
        assertTrue(s.contains("代码围栏"))
        assertTrue(s.contains("emoji"))
    }

    @Test
    fun `system 不含思维链诱导语以免回答注水`() {
        // arXiv 2312.10448 实测：明文 CoT 让简洁性评分掉到 0.2，日志场景只需要结论和证据
        val s = AiAnalyzer.SYSTEM
        assertFalse(s.contains("一步步"))
        assertFalse(s.contains("逐步分析"))
        assertFalse(s.contains("Let's think"))
    }

    @Test
    fun `system 长度在合理范围防止膨胀成几千字`() {
        // 每次请求都会带这段，过长只是白烧 token；上限留一倍余量
        assertTrue("SYSTEM 太短，约束可能被删没了", AiAnalyzer.SYSTEM.length > 400)
        assertTrue("SYSTEM 过长：${AiAnalyzer.SYSTEM.length}", AiAnalyzer.SYSTEM.length < 1600)
    }

    @Test
    fun `userPrompt 带行数脱敏状态与折叠信息`() {
        val p = AiAnalyzer.userPrompt(seg(listOf("L1 | boom"), collapsed = 137, crashKinds = 1), "")
        assertTrue(p.contains("总行数：1"))
        assertTrue(p.contains("已脱敏：是"))
        assertTrue(p.contains("重复行已折叠：137 行"))
        assertTrue(p.contains("不同崩溃签名：1 种"))
    }

    @Test
    fun `userPrompt 在没识别到崩溃头时说明这一点`() {
        val p = AiAnalyzer.userPrompt(seg(listOf("L1 | warn")), "")
        assertTrue(p.contains("没有识别到崩溃头"))
        assertFalse(p.contains("重复行已折叠"))
    }

    @Test
    fun `userPrompt 有自定义问题时用它否则用默认问法`() {
        val custom = AiAnalyzer.userPrompt(seg(listOf("L1 | x")), "主线程在等什么锁")
        assertTrue(custom.endsWith("主线程在等什么锁"))

        val def = AiAnalyzer.userPrompt(seg(listOf("L1 | x")), "")
        assertTrue(def.contains("最可能的根因"))
        assertFalse(def.endsWith("请回答："))
    }

    @Test
    fun `system 说明崩溃头标记的含义并强调它不是根因点`() {
        val s = AiAnalyzer.SYSTEM
        assertTrue(s.contains(">>"))
        assertTrue(s.contains("崩溃头"))
        assertTrue(s.contains("不是根因点"))
    }

    @Test
    fun `userPrompt 报告带标记的崩溃头行数`() {
        val p = AiAnalyzer.userPrompt(
            seg(listOf("L1 | E/T(100): >> FATAL EXCEPTION: main", "L2 |     at a.b(C.kt:9)"), crashKinds = 1, crashHeads = 1),
            ""
        )
        assertTrue(p.contains("带 >> 的是崩溃头，共 1 行"))
    }

    @Test
    fun `没有崩溃头时不出现标记说明`() {
        val p = AiAnalyzer.userPrompt(seg(listOf("L1 | I/T(100): hi")), "")
        assertFalse(p.contains("带 >> 的是崩溃头"))
    }

    @Test
    fun `userPrompt 带运行环境块`() {
        val env = AiAnalyzer.AnalyzeEnv(
            os = "Android 14（SDK 34）",
            device = "Xiaomi 23127PN0CC",
            symbolicated = false,
            kind = "Java 异常",
            repeats = 6
        )
        val p = AiAnalyzer.userPrompt(seg(listOf("L1 | x")), "", env)
        assertTrue(p.contains("【运行环境】"))
        assertTrue(p.contains("Android 14（SDK 34）"))
        assertTrue(p.contains("Xiaomi 23127PN0CC"))
        assertTrue(p.contains("Java 异常"))
        assertTrue(p.contains("已出现 6 次"))
        assertTrue(p.contains("未导入符号文件"))
        assertTrue(p.contains("R8 混淆"))
        // 环境块必须在日志正文之前，模型先知道栈是否混淆再读帧
        assertTrue(p.indexOf("【运行环境】") < p.indexOf("```"))
    }

    @Test
    fun `已导入符号文件时环境块换一种说法`() {
        val p = AiAnalyzer.userPrompt(
            seg(listOf("L1 | x")), "",
            AiAnalyzer.AnalyzeEnv(symbolicated = true)
        )
        assertTrue(p.contains("已导入符号文件"))
        assertFalse(p.contains("未导入符号文件"))
    }

    @Test
    fun `崩溃只出现一次时不写重复次数`() {
        val p = AiAnalyzer.userPrompt(
            seg(listOf("L1 | x")), "",
            AiAnalyzer.AnalyzeEnv(kind = "ANR（应用无响应）", repeats = 1)
        )
        assertTrue(p.contains("ANR"))
        assertFalse(p.contains("已出现"))
    }

    @Test
    fun `没有崩溃类型时环境块仍给系统与设备`() {
        val p = AiAnalyzer.userPrompt(
            seg(listOf("L1 | x")), "",
            AiAnalyzer.AnalyzeEnv(os = "Android 13（SDK 33）")
        )
        assertTrue(p.contains("Android 13（SDK 33）"))
        assertFalse(p.contains("崩溃类型"))
    }

    @Test
    fun `userPrompt 说明 H 前缀来自磁盘回读`() {
        val p = AiAnalyzer.userPrompt(
            seg(listOf("H1 | low memory", "L1 | >> FATAL"), crashKinds = 1, historyLines = 1),
            ""
        )
        assertTrue(p.contains("H 前缀的 1 行"))
        assertTrue(p.contains("磁盘日志回读"))
        // 没有历史行时不出现这句
        val none = AiAnalyzer.userPrompt(seg(listOf("L1 | >> FATAL")), "")
        assertFalse(none.contains("的 0 行"))
    }

    @Test
    fun `system 允许引用历史行`() {
        assertTrue(AiAnalyzer.SYSTEM.contains("（H3）原文"))
    }

    @Test
    fun `userPrompt 原样包含片段正文`() {
        val body = "L1 | java.lang.NullPointerException\nL2 |     at a.b(C.kt:9)"
        val p = AiAnalyzer.userPrompt(seg(listOf("L1 | java.lang.NullPointerException", "L2 |     at a.b(C.kt:9)")), "")
        assertTrue(p.contains(body))
    }
}
