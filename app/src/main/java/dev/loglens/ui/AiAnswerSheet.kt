package dev.loglens.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog as ComposeDialog
import androidx.compose.ui.window.DialogProperties
import dev.loglens.ui.mx.HorizontalDivider
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * AI 分析结果的外壳：模态底部弹窗（Material 3 modal bottom sheet 那套）。
 *
 * 之前用的是居中大标题弹窗，标题按库的样式排到 20 多 sp、还能折行，
 * 内容区靠 `heightIn(max = 500.dp)` + `weight(1f, fill = false)` 硬撑，
 * 一旦结论长过一屏就整块溢出卡片，底部的追问输入框直接压在正文上——
 * 截图里「接着问…」横在「L17 的令」中间就是这个原因。
 *
 * 现在的形状：
 *  - 贴底、圆角、默认占 88% 屏高，内容永远在卡片里滚，不再越界；
 *  - 顶部一条抓手 + 一行紧凑标题（16sp，单行省略），副标题（行数 / token / 目标站）压成一行；
 *  - 关闭按钮放在标题栏右侧，这是全屏弹窗的必备出口；
 *  - footer 钉在卡片底部（追问输入框 + 主按钮），不进滚动区，键盘弹出时整张卡片跟着抬。
 */
@Composable
internal fun AiSheet(
    title: String,
    subtitle: String,
    onDismiss: () -> Unit,
    dismissEnabled: Boolean = true,
    headerActions: @Composable RowScope.() -> Unit = {},
    footer: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val noRipple = remember { MutableInteractionSource() }
    ComposeDialog(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.34f))
                .clickable(indication = null, interactionSource = noRipple) {
                    if (dismissEnabled) onDismiss()
                },
            contentAlignment = Alignment.BottomCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(colors.surface)
                    // 吃掉落在卡片上的点击，否则会被外层的遮罩当成「点空白关闭」
                    .clickable(indication = null, interactionSource = noRipple) {}
                    .imePadding()
            ) {
                // 抓手：告诉用户这是个能下拉关掉的层，而不是一个居中弹框
                Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(width = 36.dp, height = 4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(colors.onSurfaceSecondary.copy(alpha = 0.35f))
                    )
                }
                // 标题独占一行：崩溃标题带 signal/ABI 常很长，一旦和「复制/重跑/✕」挤在一行，
                // 就会被压成「SIG…」。操作按钮下移到副标题行，横向空间全让给标题。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.Top) {
                        Text(
                            title,
                            modifier = Modifier.weight(1f).padding(top = 6.dp),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(onClick = { if (dismissEnabled) onDismiss() }) {
                            Text("✕", fontSize = 15.sp, color = colors.onSurfaceSecondary)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (subtitle.isNotEmpty()) {
                            Text(
                                subtitle,
                                modifier = Modifier.weight(1f),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceSecondary
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        headerActions()
                    }
                }
                HorizontalDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content
                )
                HorizontalDivider()
                footer()
            }
        }
    }
}

/* ---------------- 结论的分段渲染 ---------------- */

/** 提示词里约定的小标题（AiAnalyzer.SYSTEM 第 12 条）。模型偶尔换标点或加粗，解析时都吸收掉 */
internal val SECTION_LABELS = listOf(
    "现象", "最可能的根因", "根因", "可能的原因", "证据", "怎么修", "修复建议", "结论", "下一步", "建议"
)

internal data class AnswerBlock(val label: String?, val lines: List<String>)

/**
 * 把「现象\n……\n最可能的根因：\n高：……」这种纯文本切成带小标题的段。
 *
 * 不做 Markdown 解析：提示词明确要求纯文本，模型只会用这几个固定小标题。
 * 但 `现象：xxx`（同一行）和 `**现象**`、`## 现象` 都认，模型漏格式时不至于整段塌成散文。
 */
internal fun splitSections(text: String): List<AnswerBlock> {
    if (text.isBlank()) return emptyList()
    val out = ArrayList<AnswerBlock>()
    var label: String? = null
    val buf = ArrayList<String>()
    fun flush() {
        if (label != null || buf.isNotEmpty()) out.add(AnswerBlock(label, buf.toList()))
        buf.clear()
    }
    text.lines().forEach { raw ->
        val line = raw.trimEnd()
        val bare = line.trim()
            .removePrefix("**").removePrefix("##").removePrefix("#")
            .trim()
            .removeSuffix("**").trim()
        val hit = SECTION_LABELS.firstOrNull { lbl ->
            bare == lbl || bare.startsWith("$lbl：") || bare.startsWith("$lbl:")
        }
        if (hit != null) {
            flush()
            label = hit
            val rest = bare.removePrefix(hit).trim().trimStart('：', ':').trim()
            if (rest.isNotEmpty()) buf.add(rest)
        } else {
            buf.add(line)
        }
    }
    flush()
    // 段内首尾空行去掉（模型常在标题后空一行）
    return out.map { b ->
        var l = b.lines
        while (l.isNotEmpty() && l.first().isBlank()) l = l.drop(1)
        while (l.isNotEmpty() && l.last().isBlank()) l = l.dropLast(1)
        AnswerBlock(b.label, l)
    }.filter { it.label != null || it.lines.isNotEmpty() }
}

/** 置信度前缀：高 / 中 / 低（后面可能直接跟「：」，也可能跟「（有直接证据）」） */
private val CONF_RE = Regex("""^(高|中|低)\s*[：:（(]""")

/** 堆栈帧 / 崩溃行：这些行必须等宽显示，否则 pc 偏移和 .so 名对不齐 */
private fun looksLikeFrame(line: String): Boolean {
    val t = line.trim()
    return t.startsWith("#") && t.contains("pc ") ||
        t.startsWith("at ") && t.contains("(") ||
        t.startsWith("Caused by:") ||
        t.startsWith(">>") ||
        Regex("""\b(0x[0-9a-fA-F]+|lib\w+\.so)\b""").containsMatchIn(t) && t.length < 200
}

/**
 * 结论正文：**一个 Text**（富文本 span），不再用一堆 Text 拼段落。
 *
 * 上一版是「每个小标题一个 Row、每段文字一个 Text」叠在滚动容器里，结果整段答案被画了
 * 两遍——上面一坨各段压在同一位置，下面才是正常排版（真机截图可见）。多 Composable
 * 拼长文在滚动 + 选择容器里排版不可控，索性让系统按一个文本流排：单 Text 不可能自己重叠，
 * 长按选择也是一整段，复制出来不会丢顺序。
 *
 * 结构靠 span 表达，不靠布局：
 *  - 小标题：主色 + 加粗 + 上下各留一空行；
 *  - 「高：/中：/低：」：置信度本身加粗，正文照常；
 *  - 栈帧 / 崩溃头 / 0x 地址：等宽 + 淡底，和叙述分开看。
 */
@Composable
internal fun AnswerBody(answer: String) {
    val colors = MiuixTheme.colorScheme
    val blocks = remember(answer) { splitSections(answer) }
    val text = remember(blocks, colors) { answerAnnotated(blocks, colors.primary) }
    if (text.isEmpty()) return
    SelectionContainer {
        Text(
            text,
            fontSize = 13.5.sp,
            lineHeight = 22.sp,
            color = colors.onSurface
        )
    }
}

/** 把分段结果拼成一条带样式的文本；空行负责分段呼吸，span 负责结构 */
internal fun answerAnnotated(
    blocks: List<AnswerBlock>,
    colors: androidx.compose.ui.graphics.Color
): AnnotatedString = buildAnnotatedString {
    fun line(s: String) {
        append(s)
        append('\n')
    }
    blocks.forEachIndexed { i, block ->
        if (block.label != null) {
            // 段与段之间空一行，标题自带一条向上的空白，读起来是「一块一块」而不是一整片
            if (i > 0) line("")
            withStyle(
                SpanStyle(
                    color = colors,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.4.sp
                )
            ) { append(block.label) }
            append('\n')
        }
        var lastBlank = false
        block.lines.forEach { raw ->
            val t = raw.trim()
            when {
                t.isEmpty() -> {
                    if (!lastBlank) { line(""); lastBlank = true }
                }
                CONF_RE.find(t) != null -> {
                    lastBlank = false
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        append(t.substring(0, 1))
                    }
                    line(t.substring(1).trim().trimStart('：', ':').trim().let { ": $it" })
                }
                looksLikeFrame(t) -> {
                    lastBlank = false
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            background = FRAME_BG
                        )
                    ) { append(" $t ") }
                    append('\n')
                }
                else -> {
                    lastBlank = false
                    line(t)
                }
            }
        }
    }
}

/** 栈帧那一小块的底色：中性灰，不抢主色 */
private val FRAME_BG = androidx.compose.ui.graphics.Color(0x14000000)

/** 结论里引用的行：点一下跳回原日志 */
@Composable
internal fun RefChips(
    refs: List<Pair<String, Long>>,
    jumpFailed: Boolean,
    onJump: (Long) -> Unit,
) {
    if (refs.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("引用了这些行 · 点一下跳到原日志", fontSize = 11.sp, color = colors.onSurfaceSecondary)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            refs.forEach { (label, id) ->
                Text(
                    label,
                    fontSize = 11.sp,
                    color = colors.primary,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.primary.copy(alpha = 0.12f))
                        .clickable { onJump(id) }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
        if (jumpFailed) {
            Text("这一行不在当前筛选结果里，先清掉筛选再跳", fontSize = 11.sp, color = colors.error)
        }
    }
}
