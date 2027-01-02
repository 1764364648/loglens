package dev.loglens.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 结论分段。
 *
 * 弹窗以前把模型返回的整段文字直接铺进一个 Text，四段小标题糊在散文里，
 * 手机上就是一大坨看不清结构的字。分段器是这套版面的地基，格式稍有偏差就会整段塌掉，
 * 所以把模型实际会写出来的几种形态都钉住。
 */
class AnswerSectionsTest {

    @Test
    fun `四段各归各位`() {
        val text = """
            现象
            致命信号来自本进程 native 线程，L9 显示 tid 27856。
            最可能的根因
            高：libclash.so 内部主动触发 abort。
            证据
            （L11）signal 6 (SIGABRT)
            怎么修
            应用侧把 jni 里的断言挪出热路径。
        """.trimIndent()
        val blocks = splitSections(text)
        assertEquals(listOf("现象", "最可能的根因", "证据", "怎么修"), blocks.map { it.label })
        assertTrue(blocks[0].lines.single().contains("tid 27856"))
        assertTrue(blocks[1].lines.single().startsWith("高："))
        assertTrue(blocks[3].lines.single().contains("热路径"))
    }

    @Test
    fun `标题后直接跟冒号和正文`() {
        val blocks = splitSections("现象：进程自杀了\n最可能的根因:libclash 断言")
        assertEquals(listOf("现象", "最可能的根因"), blocks.map { it.label })
        assertEquals(listOf("进程自杀了"), blocks[0].lines)
        assertEquals(listOf("libclash 断言"), blocks[1].lines)
    }

    @Test
    fun `模型漏了格式写了 markdown 加粗也认`() {
        val blocks = splitSections("**现象**\n一堆字\n## 证据\n（L3）原文")
        assertEquals(listOf("现象", "证据"), blocks.map { it.label })
    }

    @Test
    fun `没有小标题就整段当正文 不丢内容`() {
        val blocks = splitSections("just some text\nsecond line")
        assertEquals(1, blocks.size)
        assertNull(blocks[0].label)
        assertEquals(2, blocks[0].lines.size)
    }

    @Test
    fun `标题前后的空行不占正文`() {
        val blocks = splitSections("现象\n\n第一行\n\n最可能的根因\n\n第二行\n\n")
        assertEquals(listOf("现象", "最可能的根因"), blocks.map { it.label })
        assertEquals(listOf("第一行"), blocks[0].lines)
        assertEquals(listOf("第二行"), blocks[1].lines)
    }

    @Test
    fun `空回答不炸`() {
        assertTrue(splitSections("").isEmpty())
        assertTrue(splitSections("   ").isEmpty())
    }
}

/**
 * 正文只能出现一遍。
 *
 * 真机上出现过「同一段答案被画两遍」——上半截各段压在同一个位置、下半截正常（1.6.119 截图）。
 * 现在正文是一个 Text 排出来的，先在这里钉住「文本流里每段只出现一次」，排版层再出错也不会是叠印。
 */
class AnswerTextFlowTest {

    private val sample = """
        现象
        致命信号来自本进程自己的 native 线程，pid 是 13587。
        所属进程是 com.follow.clash，L7 显示进程为 32 位 app_process32。

        最可能的根因
        高：libclash.so 内某处主动触发 abort，在非主线程上执行了 tgkill 自杀。
        直接原因点是 pc 偏移 0x196d138。
    """.trimIndent()

    @Test
    fun `每段只出现一次`() {
        val blocks = splitSections(sample)
        val text = answerAnnotated(blocks, androidx.compose.ui.graphics.Color.Black).text
        assertEquals(1, Regex("app_process32").findAll(text).count())
        assertEquals(1, Regex("0x196d138").findAll(text).count())
        assertEquals(1, text.split("现象").count() - 1)
        assertTrue(text.contains("最可能的根因"))
    }

    @Test
    fun `小标题后不重复标题本身`() {
        val blocks = splitSections(sample)
        val text = answerAnnotated(blocks, androidx.compose.ui.graphics.Color.Black).text
        // 「最可能的根因」只作为段首出现，不该再混进正文行里
        assertEquals(1, Regex("最可能的根因").findAll(text).count())
    }

    @Test
    fun `置信度前缀按冒号拆开`() {
        val blocks = splitSections(sample)
        val text = answerAnnotated(blocks, androidx.compose.ui.graphics.Color.Black).text
        assertTrue(text.contains("高: libclash.so"))
    }
}
