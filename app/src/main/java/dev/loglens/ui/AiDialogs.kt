package dev.loglens.ui


import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import dev.loglens.data.PreparedSegment
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.data.AiAnalyzer
import dev.loglens.data.AiConfig
import dev.loglens.data.AI_PROVIDERS
import dev.loglens.data.CrashEpisode
import dev.loglens.data.cacheNote
import dev.loglens.data.providerOf
import dev.loglens.data.LogEntry
import dev.loglens.data.LogHistory
import dev.loglens.data.LogSegment
import dev.loglens.data.Symbolizer
import dev.loglens.ui.mx.Button
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CircularProgressIndicator
import dev.loglens.ui.mx.Dialog
import dev.loglens.ui.mx.OutlinedButton
import dev.loglens.ui.mx.OutlinedTextField
import dev.loglens.ui.mx.Switch
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 追问上限。通用的对话产品（ChatGPT、Claude）不限轮次，它们限制的是用量和上下文窗口；
 * 挂在某个任务结果下面的「追问」组件则普遍有预算——每轮都要重带上下文，成本随轮次线性涨。
 * 我们片段只发一次 + 前缀缓存，所以每轮其实很便宜，3 轮是给这段分析划个边界，不是省钱的硬墙。
 */
private const val MAX_ROUNDS = 3

/**
 * AI 设置（BYOK）。
 *
 * 这里不写「我们帮你付」这种话：调用走用户自己的 Key，费用也在用户自己账上。
 * 换来的是 LogLens 不需要托管任何凭据、也不承担任何数据合规责任。
 *
 * 弹窗体走 Miuix（[Dialog] + mx 控件），不再混用 material3 的 AlertDialog：
 * 页面本身是 Miuix 画的，弹窗另起一套观感会很割裂。
 */
@Composable
fun AiSettingsDialog(
    cfg: AiConfig,
    onDismiss: () -> Unit,
    onReady: () -> Unit
) {
    val colors = MiuixTheme.colorScheme
    var base by remember { mutableStateOf(cfg.baseUrl) }
    var model by remember { mutableStateOf(cfg.model) }
    var key by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(cfg.enabled) }
    var autoSend by remember { mutableStateOf(cfg.autoSend) }

    // 模型名不让用户凭记忆敲：拿 Key 去问端点有哪些模型，回来从列表里挑。
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var pickOpen by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    var fetchMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val fetch: () -> Unit = {
        if (!fetching) {
            val k = key.ifBlank { cfg.apiKey().orEmpty() }
            when {
                base.isBlank() -> fetchMsg = "先填 Base URL"
                k.isBlank() -> fetchMsg = "先填 API Key"
                else -> {
                    fetching = true
                    fetchMsg = ""
                    scope.launch {
                        when (val r = AiAnalyzer.listModels(base, k)) {
                            is AiAnalyzer.Models.Ok -> {
                                models = r.ids
                                if (model.isBlank() || model !in r.ids) model = r.ids.first()
                                fetchMsg = "拿到 ${r.ids.size} 个模型，点上面的框选一个"
                            }
                            is AiAnalyzer.Models.Fail -> {
                                models = emptyList()
                                fetchMsg = r.message
                            }
                        }
                        fetching = false
                    }
                }
            }
        }
    }

    // 存过 Key 的，打开弹窗就先拉一次，省得再点
    LaunchedEffect(Unit) {
        if (cfg.hasKey() && models.isEmpty()) fetch()
    }

    Dialog(
        show = true,
        title = "AI 日志分析",
        summary = "调用走你自己的 Key，LogLens 不代理也不转存",
        onDismissRequest = onDismiss
    ) {
        // 外层固定整窗高度，内容区用 weight 吃掉剩余空间：
        // 内容再长也只会自己滚，底部按钮永远在它下面，不会压字
        Column(Modifier.fillMaxWidth().heightIn(max = 470.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "默认关闭。端点和 Key 由你自己填，调用费用算你自己账上。" +
                    "开启后，只有你点「发送」的那一段日志会离开本机。",
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = colors.onSurfaceSecondary
            )
            // 按家选，而不是让人背 URL：每家前缀缓存的命中字段和最小 token 都不一样，
            // 选错家会让结果行上那句缓存说明指向错误的规则。
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val curProvider = providerOf(base)
                AI_PROVIDERS.forEach { p ->
                    val on = curProvider.id == p.id
                    Text(
                        p.label,
                        fontSize = 11.sp,
                        color = if (on) colors.onPrimary else colors.primary,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (on) colors.primary else colors.primary.copy(alpha = 0.10f))
                            .clickable {
                                if (p.isCustom) {
                                    base = ""
                                    model = ""
                                } else {
                                    base = p.baseUrl
                                    model = p.defaultModel
                                }
                                models = emptyList()
                                fetchMsg = ""
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            OutlinedTextField(
                value = base,
                onValueChange = { base = it },
                label = { Text("Base URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "上面点一家会自动填好；自填的地址要写到 /v1 这一层，不含 /chat/completions",
                fontSize = 11.sp,
                color = colors.onSurfaceSecondary
            )
            OutlinedTextField(
                value = key,
                onValueChange = {
                    key = it
                    fetchMsg = ""
                },
                label = { Text("API Key") },
                singleLine = true,
                placeholder = {
                    Text(if (cfg.hasKey()) "已存 ${cfg.keyHint}，留空表示不修改" else "sk-…")
                },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                "Key 用系统 Keystore 加密后只存本机，不会进日志，也不会进导出文件。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = colors.onSurfaceSecondary
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("模型", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = fetch, enabled = !fetching) {
                    Text(
                        if (fetching) "获取中…"
                        else if (models.isEmpty()) "获取模型列表"
                        else "刷新列表"
                    )
                }
            }
            Box(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = model,
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    label = { Text("当前模型") },
                    placeholder = {
                        Text(if (models.isEmpty()) "点右上「获取模型列表」" else "点这里从列表里选")
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                // 透明覆盖层：readOnly 的输入框自己吃不到点击，让这一层去展开列表
                Box(
                    Modifier
                        .matchParentSize()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { if (models.isNotEmpty()) pickOpen = !pickOpen }
                )
            }
            // 模型列表直接铺在弹窗里（Miuix 卡片 + 行），不弹 M3 的 DropdownMenu 浮层
            if (pickOpen && models.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        models.forEach { id ->
                            val pickedNow = id == model
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        model = id
                                        pickOpen = false
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    id,
                                    fontSize = 13.sp,
                                    color = if (pickedNow) colors.primary else colors.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                if (pickedNow) Text("✓", fontSize = 13.sp, color = colors.primary)
                            }
                        }
                    }
                }
            }
            if (fetchMsg.isNotBlank()) {
                Text(
                    fetchMsg,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colors.onSurfaceSecondary
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = enabled, onCheckedChange = { enabled = it })
                Spacer(Modifier.width(10.dp))
                Text("启用 AI 分析", fontSize = 13.sp)
            }
            Text(
                "打开这个开关就表示你同意：把选中的那一段日志发到上面这个端点。" +
                    "只有你点「发送」时才会联网。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = colors.onSurfaceSecondary
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = autoSend, onCheckedChange = { autoSend = it })
                Spacer(Modifier.width(10.dp))
                Text("打开就自动发送", fontSize = 13.sp)
            }
            Text(
                if (autoSend) "点 AI 入口后立刻发出去，弹窗里直接看正在分析——不用再按一次。"
                else "点 AI 入口后只把要发的内容摆出来，你按「发送」才真的外发。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = colors.onSurfaceSecondary
            )
            if (cfg.hasKey()) {
                TextButton(onClick = {
                    cfg.clearKey()
                    key = ""
                }) { Text("清除已保存的 Key") }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedCancelButton(onClick = onDismiss, modifier = Modifier.weight(1f))
            Button(
                onClick = {
                    cfg.baseUrl = base
                    cfg.model = model
                    cfg.enabled = enabled
                    cfg.autoSend = autoSend
                    // 单独那个「我知道日志会外发」的开关撤了：启用开关本身就是那个同意。
                    cfg.consented = enabled
                    if (key.isNotBlank()) cfg.setApiKey(key)
                    onReady()
                },
                modifier = Modifier.weight(1f)
            ) { Text("保存") }
        }
        }
    }
}

/**
 * 发送前先给用户看原文。
 *
 * 「点了发送才发现把自己的 token 一起发出去」是这类功能最容易翻车的地方，
 * 所以预览、脱敏开关、发往哪个 host 三件事必须在发送按钮之前摆出来。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AiAnalyzeDialog(
    cfg: AiConfig,
    lines: List<LogEntry>,
    picked: Set<Long> = emptySet(),
    episodes: List<CrashEpisode> = emptyList(),
    /** true 表示 episodes 来自崩溃存档：这条崩溃已经滚出当前缓冲，lines 是当时抄下的副本 */
    fromArchive: Boolean = false,
    /**
     * 未筛选的全量列表（正序）。崩溃分析时用它补前因——
     * 用户搜 `is:crash` 时 [lines] 里只剩崩溃行，前因已被筛掉。
     */
    contextPool: List<LogEntry>? = null,
    /** 点结论里的引用行：true = 跳过去了（调用方会关弹窗）；false = 这行不在当前视图里 */
    onJumpToRow: (Long) -> Boolean = { false },
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiuixTheme.colorScheme
    val appContext = LocalContext.current
    var redactOn by remember { mutableStateOf(true) }
    var dedupe by remember { mutableStateOf(true) }
    var autoSend by remember { mutableStateOf(cfg.autoSend) }

    // 发给模型的不只是日志：机器、系统版本、栈是否混淆，这些 logcat 里没有，
    // 但少了它们模型只能靠猜版本、把 a.b.c() 当真实类名。
    val env = remember(episodes, appContext) {
        AiAnalyzer.AnalyzeEnv(
            os = "Android ${android.os.Build.VERSION.RELEASE}（SDK ${android.os.Build.VERSION.SDK_INT}）",
            device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
            symbolicated = Symbolizer.hasAny(appContext),
            kind = kindLabel(episodes.firstOrNull()?.kind),
            repeats = episodes.firstOrNull()?.repeats ?: 0
        )
    }

    // 既没选中也没崩溃时不弹空窗：工具自己挑最近的报错行带进去。
    // lines 传进来是时间正序，autoPick 要的是新→旧。
    val auto = remember(lines, picked, episodes) {
        if (picked.isEmpty() && episodes.isEmpty() && lines.isNotEmpty()) {
            LogSegment.autoPick(lines.asReversed())
        } else {
            null
        }
    }
    val ids: Set<Long> = if (auto != null && auto.ids.isNotEmpty()) auto.ids else picked
    val baseSegment = remember(redactOn, dedupe, ids, episodes, contextPool) {
        when {
            episodes.size == 1 -> LogSegment.buildEpisode(lines, episodes[0], redactOn, dedupe, contextPool)
            episodes.size > 1 -> LogSegment.buildEpisodes(lines, episodes, redactOn, dedupe, 5, contextPool)
            else -> LogSegment.build(lines, ids, 0, redactOn, dedupe)
        }
    }

    // 崩溃头刚好在片段第一行 → 内存里已经没有前因了（筛过视图、或者崩溃早已滚出窗口）。
    // 每行都落了盘，去磁盘按「更早时刻 + 同 pid」回读，这是环形缓冲唯一的兜底。
    val needsHistory = episodes.size == 1 && baseSegment.lines.firstOrNull()?.contains(">>") == true
    var history by remember(baseSegment) { mutableStateOf(LogHistory.Tail(emptyList(), 0)) }
    LaunchedEffect(needsHistory, baseSegment) {
        if (!needsHistory) {
            history = LogHistory.Tail(emptyList(), 0)
            return@LaunchedEffect
        }
        val ep = episodes.first()
        history = withContext(Dispatchers.IO) {
            val root = appContext.getExternalFilesDir(null)
            if (root == null) {
                LogHistory.Tail(emptyList(), 0)
            } else {
                LogHistory.before(java.io.File(root, "capture"), ep.time, ep.pid, 15)
            }
        }
    }
    val segment = remember(baseSegment, history) {
        if (history.lines.isEmpty()) baseSegment else baseSegment.withHistory(history.lines)
    }
    var busy by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showRaw by remember { mutableStateOf(false) }
    var stopped by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var jumpFailed by remember { mutableStateOf(false) }
    /** 已经等了多久：超过十秒还只有转圈，用户只能靠这个判断是不是卡死了 */
    var elapsed by remember { mutableStateOf(0) }
    var sendJob by remember { mutableStateOf<Job?>(null) }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    // 追问：片段只发一次，后面只追加「上一轮结论 + 新问题」，最多 MAX_ROUNDS 轮
    /** 本次输入命中服务端前缀缓存的 token 数：追问时片段不重发，靠这个让用户自己确认 */
    var cacheHit by remember { mutableStateOf(0) }
    var promptTokens by remember { mutableStateOf(0) }
    var turns by remember { mutableStateOf<List<AiAnalyzer.Turn>>(emptyList()) }
    var followUp by remember { mutableStateOf("") }
    val round = turns.count { it.role == "assistant" }

    /**
     * @param q 空 = 首轮（片段 + 环境 + 原问题），非空 = 追问（片段不重发，只把那句话接上）
     */
    val runSend: (String) -> Unit = { q ->
        if (!busy) {
            val prior = if (q.isBlank()) emptyList() else turns
            if (q.isBlank()) answer = null
            busy = true
            error = null
            stopped = false
            copied = false
            jumpFailed = false
            sendJob = scope.launch {
                when (val r = AiAnalyzer.analyze(cfg, segment, q, env, prior)) {
                    is AiAnalyzer.Outcome.Ok -> {
                        answer = r.answer
                        cacheHit = r.cacheHit
                        promptTokens = r.promptTokens
                        turns = if (q.isBlank()) {
                            listOf(AiAnalyzer.Turn("assistant", r.answer))
                        } else {
                            turns + AiAnalyzer.Turn("user", q) + AiAnalyzer.Turn("assistant", r.answer)
                        }
                        followUp = ""
                    }
                    is AiAnalyzer.Outcome.Fail -> error = r.message
                }
                busy = false
            }
        }
    }
    val send: () -> Unit = { runSend("") }

    /**
     * 停止 = 不再等结果。
     *
     * java.net.HttpURLConnection 的阻塞读不响应协程取消，所以后台那条请求会自己跑到
     * 超时才结束——文案必须这么说，不能写成「已取消请求」，那是假话。
     */
    val stop: () -> Unit = {
        sendJob?.cancel()
        sendJob = null
        busy = false
        stopped = true
    }

    LaunchedEffect(busy) {
        if (busy) {
            elapsed = 0
            while (true) {
                delay(1000)
                elapsed += 1
            }
        }
    }

    // 结论里引用的行做成可点的 chip。不解析正文里的行号做内联链接：
    // 模型写「（L12）」的形态并不统一，chips 少一次误解析，也一眼能数清引了几行。
    val refs = remember(answer, segment) { parseRefs(answer ?: "", segment) }

    // 自动发送由用户自己决定（设置里可改，弹窗里也能直接切）：
    // 默认是「点一下就看到结论」，关掉之后外发这件事必须由用户亲手按。
    // 只有真正第一次进来才自动发，收发完不会因为切开关重发一遍。
    var sentOnce by remember { mutableStateOf(false) }
    LaunchedEffect(autoSend) {
        if (autoSend && !sentOnce && segment.lines.isNotEmpty()) {
            sentOnce = true
            send()
        }
    }

    Dialog(
        show = true,
        title = when {
            episodes.size == 1 -> episodes[0].title
            episodes.size > 1 -> "${episodes.size} 种崩溃"
            auto != null && auto.ids.isNotEmpty() -> "AI 分析 · ${auto.label}"
            else -> "AI 分析"
        },
        summary = "${segment.lines.size} 行 · 约 ${segment.estTokens} token · 发往 ${hostOf(cfg.baseUrl)}",
        onDismissRequest = { if (!busy) onDismiss() }
    ) {
        // 外层给整窗一个高度，内容区 weight 吃掉剩余：这样按钮行始终在内容下面，
        // 内容再长也只在自己那块里滚，不会像之前那样压到「设置 / 分析中」上
        Column(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 结果优先：结论永远在最上面。
            // 之前结论挂在开关和原文预览之后，用户得先滚过一整屏配置才看得到答案——
            // 那些配置是「发之前要确认的事」，发完了就该让位。
            if (answer != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("结论", fontSize = 13.sp)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(answer ?: ""))
                        copied = true
                    }) { Text(if (copied) "已复制" else "复制") }
                    TextButton(onClick = {
                        answer = null
                        error = null
                        stopped = false
                        turns = emptyList()
                        followUp = ""
                        send()
                    }) { Text("重跑") }
                }
                // 可长按选中：拿到结论总要能带去别处用
                SelectionContainer {
                    Text(answer ?: "", fontSize = 12.sp, lineHeight = 18.sp)
                }
                if (refs.isNotEmpty()) {
                    Text(
                        "结论引用了这些行 · 点一下跳到原日志",
                        fontSize = 11.sp,
                        color = colors.onSurfaceSecondary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        refs.forEach { (label, id) ->
                            Text(
                                label,
                                fontSize = 11.sp,
                                color = colors.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(colors.primary.copy(alpha = 0.12f))
                                    .clickable { if (!onJumpToRow(id)) jumpFailed = true }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    if (jumpFailed) {
                        Text(
                            "这一行不在当前筛选结果里，先清掉筛选再跳",
                            fontSize = 11.sp,
                            color = colors.error
                        )
                    }
                }

                // 建议的下一问：只提「从这段结论里能接着问的具体事」，
                // 不写「再详细一点」这类废话——那种 chip 换了内容也一样能用，等于没建议。
                // 点一下只把话填进输入框（不直接发钱），改完自己按发送。
                val hints = remember(answer, episodes) { suggestFollowUps(episodes.firstOrNull()?.kind) }
                if (hints.isNotEmpty() && round < MAX_ROUNDS) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        hints.forEach { h ->
                            Text(
                                h,
                                fontSize = 11.sp,
                                color = colors.primary,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(colors.primary.copy(alpha = 0.10f))
                                    .clickable { followUp = h }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                if (round >= MAX_ROUNDS) {
                    // 到上限不等于把人的路堵死：业界做法是「提问停止，但给出明确出口」。
                    // 这里给的是一个就地出口——同一段日志重开一轮独立分析，不用关弹窗再去找。
                    Text(
                        "已追问 $MAX_ROUNDS 轮，这段对话的上下文已经够长了，再往上挂每轮都会重算一遍。" +
                            "接着分析同一段日志，重开一轮更省。",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = colors.onSurfaceSecondary
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { runSend("") },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 32.dp)
                    ) {
                        Text("重开一轮（同一段日志）", fontSize = 12.sp)
                    }
                }
            }

            // 发送配置只在「还没结论」时展开：脱敏、折叠这些开关改完不重发就没有意义
            if (answer == null) {
            if (fromArchive && episodes.isNotEmpty()) {
                Text(
                    "这条崩溃已经滚出当前缓冲（缓冲只留最近几千行），以下取自崩溃存档（一次崩溃一个文件，重启也还在）",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colors.primary
                )
            }
            if (auto != null) {
                Text(
                    "没检测到崩溃，已自动带上${auto.label}" +
                        "（共 ${auto.total} 条，取最近 ${auto.ids.size} 条）",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = colors.onSurfaceSecondary
                )
            }
            // 补没补上都要说清楚：补到就说补了几行、最早到哪；补不到就直说没有，
            // 不能让用户以为「带全了」。
            if (needsHistory) {
                Text(
                    if (history.lines.isEmpty()) {
                        "崩溃前因已不在内存窗口，磁盘日志里也没找到更早的同进程记录" +
                            "（磁盘只保留最近几份，最早的可能已被滚动删除）"
                    } else {
                        "崩溃前因已不在内存窗口，已从磁盘日志回读 ${history.lines.size} 行" +
                            "（H 前缀，最早到 ${history.earliest}）"
                    },
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = if (history.lines.isEmpty()) colors.error else colors.primary
                )
            }
            if (episodes.size == 1) {
                val ep = episodes[0]
                Text(
                    "崩溃事件 · pid ${ep.pid} · 本体 ${ep.bodyLines} 行" +
                        " · 前置上下文 ${ep.headIdx - ep.from} 行" +
                        if (ep.repeats > 1) " · 同签名共 ${ep.repeats} 次" else "",
                    fontSize = 11.sp,
                    color = colors.onSurfaceSecondary
                )
            } else if (episodes.size > 1) {
                Text(
                    "共 ${episodes.size} 种不同崩溃，按发生时间排列；同签名只保留最新一次" +
                        "（最近：${episodes.last().title}）",
                    fontSize = 11.sp,
                    color = colors.onSurfaceSecondary
                )
            }
            if (segment.collapsedLines > 0) {
                Text(
                    "已折叠 ${segment.collapsedLines} 行重复" +
                        if (segment.crashKinds > 0) "，识别出 ${segment.crashKinds} 种崩溃" else "",
                    fontSize = 11.sp,
                    color = colors.primary
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = redactOn, onCheckedChange = { redactOn = it })
                Spacer(Modifier.width(10.dp))
                Text("发送前脱敏（Key / 邮箱 / 手机号 / 标识串，同值同码）", fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = dedupe, onCheckedChange = { dedupe = it })
                Spacer(Modifier.width(10.dp))
                Text("折叠重复（连续刷屏合成一条 · 同一崩溃只留首次）", fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = autoSend,
                    onCheckedChange = {
                        autoSend = it
                        cfg.autoSend = it
                    }
                )
                Spacer(Modifier.width(10.dp))
                Text("自动发送（关掉后要自己按「发送」）", fontSize = 12.sp)
            }
            } else {
            // 结果态：把这次到底发了什么压成一行，可疑就看原文
            Text(
                buildString {
                    append("本次发送 ${segment.lines.size} 行 · 约 ${segment.estTokens} token")
                    if (segment.historyLines > 0) append(" · 磁盘回读 ${segment.historyLines} 行")
                    if (segment.collapsedLines > 0) append(" · 已折叠 ${segment.collapsedLines} 行")
                    // 缓存那句要说清「为什么命中/没命中」，不能只丢一个 0 让人以为坏了
                    if (promptTokens > 0) {
                        append(" · ").append(cacheNote(cacheHit, promptTokens, providerOf(cfg.baseUrl)))
                    }
                    if (elapsed > 0) append(" · 用时 ${elapsed}s")
                },
                fontSize = 11.sp,
                color = colors.onSurfaceSecondary
            )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showRaw = !showRaw },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (showRaw) "收起原文"
                    else "看看发了什么（${segment.lines.size} 行 · 约 ${segment.estTokens} token）",
                    fontSize = 11.sp,
                    color = colors.primary,
                    modifier = Modifier.weight(1f)
                )
                Text(if (showRaw) "▴" else "▾", fontSize = 11.sp, color = colors.primary)
            }
            if (showRaw) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        segment.text.ifEmpty { "这屏没有可分析的日志" },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // 等待中必须能停：读超时 90 秒，没有出口等于把人锁在这儿
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (elapsed < 1) "已发出，正在连接…"
                        else "已发出，等模型回答 ${elapsed}s（最长 90s）",
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            if (stopped && !busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已停止等待。请求可能已经在服务端跑完，结果会被丢弃。",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = colors.onSurfaceSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { stopped = false; send() }) { Text("重发") }
                }
            }
            error?.let {
                Text("没成功：$it", fontSize = 12.sp, lineHeight = 17.sp, color = colors.error)
                val hint = errorHint(it)
                if (hint.isNotEmpty()) {
                    Text(hint, fontSize = 11.sp, lineHeight = 16.sp, color = colors.onSurfaceSecondary)
                }
            }
        }

        // 追问输入常驻在底部（不随结论滚走，也不藏进折叠按钮）：
        // 别家的做法是 composer 钉在内容下方，问题随时能敲；
        // 藏一层「继续追问」再展开，等于每次多两次点击才轮到打字。
        if (answer != null && round < MAX_ROUNDS) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = followUp,
                    onValueChange = { followUp = it },
                    label = { Text("接着问，比如「哪一行该改」") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                OutlinedCancelButton(
                    onClick = { runSend(followUp.trim()) },
                    modifier = Modifier.width(56.dp),
                    label = "问"
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedCancelButton(onClick = onOpenSettings, modifier = Modifier.weight(1f), label = "设置")
            val done = answer != null && !busy
            // 生成中主操作位就是「停止」：别家一致做法是把 Stop 放在同一个圆盘上，
            // 而不是让主按钮变成不可点的「分析中…」再在旁边另开一个停止。
            Button(
                onClick = {
                    when {
                        busy -> stop()
                        done -> onDismiss()
                        else -> send()
                    }
                },
                enabled = busy || done || segment.lines.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    when {
                        busy -> "停止"
                        done -> "关闭"
                        segment.lines.isEmpty() -> "没有可发的日志"
                        stopped -> "重发"
                        error != null -> "重试"
                        answer == null && sentOnce -> "重试"
                        else -> "发送"
                    }
                )
            }
        }
        }
    }
}

/** 弹窗左下那个描边按钮：取消 / 设置，和右侧主色按钮等宽 */
@Composable
private fun OutlinedCancelButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "取消"
) {
    OutlinedButton(onClick = onClick, modifier = modifier) {
        Text(label)
    }
}

private fun hostOf(base: String): String =
    runCatching { java.net.URL(base).host }.getOrDefault(base)

/** 崩溃类型的中文说法：SYSTEM 里按类型分流，得先告诉它这次是哪种 */
private fun kindLabel(kind: CrashEpisode.Kind?): String = when (kind) {
    CrashEpisode.Kind.JAVA -> "Java 异常"
    CrashEpisode.Kind.ANR -> "ANR（应用无响应）"
    CrashEpisode.Kind.NATIVE -> "Native 崩溃（signal）"
    CrashEpisode.Kind.UNKNOWN, null -> ""
}

/** 结论里「（L12）」这类行号引用。「H」是磁盘回读的，内存里没有 id，后面会跳过 */
private val REF_RE = Regex("""[（(]\s*([LH])(\d{1,4})\s*[）)]""")

/**
 * 把结论引用的行号映射回内存条目 id，做成可点的 chip。
 *
 * 模型的行号是相对片段写的（L1 = 片段第 1 行），而 [PreparedSegment.ids] 是同一顺序，
 * 所以 L n 对应 ids[n-1]。历史行（H 前缀）在 ids 里是 -1，跳不过去，宁可不显示也不跳错。
 */
internal fun parseRefs(answer: String, seg: PreparedSegment): List<Pair<String, Long>> {
    if (answer.isEmpty()) return emptyList()
    val out = LinkedHashMap<String, Long>()
    for (m in REF_RE.findAll(answer)) {
        if (m.groupValues[1] != "L") continue
        val label = "L" + m.groupValues[2]
        if (out.containsKey(label)) continue
        val n = m.groupValues[2].toIntOrNull() ?: continue
        val id = seg.ids.getOrNull(n - 1) ?: continue
        if (id > 0) out[label] = id
    }
    return out.entries.take(16).map { it.key to it.value }
}

/** 失败之后要告诉用户下一步做什么，只丢一个异常名等于把人晾在那儿 */
internal fun errorHint(msg: String): String = when {
    msg.contains("HTTP 429") -> "额度或频率超了，等一两分钟再试，或在「设置」里换个 Key"
    msg.contains("HTTP 401") || msg.contains("HTTP 403") -> "Key 无效或没有权限，去「设置」里换一个"
    msg.contains("HTTP 404") -> "Base URL 应该到 /v1 为止，别带 /chat/completions"
    msg.contains("HTTP 5") -> "服务端错误，过一会儿再试"
    msg.contains("API Key") -> "去「设置」里填 Key"
    msg.contains("SocketTimeout") || msg.contains("timed out") || msg.contains("Timeout") ->
        "模型响应超过 90 秒。换个响应快一点的模型，或者把片段缩小一点再发"
    msg.contains("UnknownHost") || msg.contains("ConnectException") ->
        "连不上这个地址：先确认网络，再确认 Base URL 能不能在浏览器里打开"
    else -> ""
}

/**
 * 建议的下一问。
 *
 * 只写「从这段崩溃里能接着问的具体事」。通用建议（再详细点 / 多说些）
 * 换了任何内容都一样能用，等于没建议；这里每条都绑着崩溃类型，
 * 点下去就是一次真的能推进的动作。最多 3 条，一条一行不换行。
 */
internal fun suggestFollowUps(kind: CrashEpisode.Kind?): List<String> = when (kind) {
    CrashEpisode.Kind.JAVA -> listOf("哪一行该改", "给出具体代码补丁", "怎么验证修好了")
    CrashEpisode.Kind.ANR -> listOf("主线程卡在哪", "最可能的原因", "怎么复现")
    CrashEpisode.Kind.NATIVE -> listOf("哪个 .so 帧最可疑", "signal 说明了什么", "怎么定位到代码")
    CrashEpisode.Kind.UNKNOWN, null -> listOf("最可疑的是哪几行", "怎么缩小范围")
}
