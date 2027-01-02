package dev.loglens.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.mcp.McpConfig
import dev.loglens.mcp.McpServer
import dev.loglens.mcp.McpTools
import dev.loglens.service.McpService
import dev.loglens.ui.mx.Button
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.OutlinedButton
import dev.loglens.ui.mx.OutlinedTextField
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Switch
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import dev.loglens.ui.theme.AppType
import dev.loglens.ui.theme.LocalLogPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * AI 接入（MCP）页面。
 *
 * 这一页只解决三件事：开没开、从哪儿连、拿什么凭证。
 * 刻意不放「日志内容预览」——那已经在日志页了，这里再放一份只会让人以为
 * 两处看到的是两份数据。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current
    val cfg = remember { McpConfig(context) }

    var enabled by remember { mutableStateOf(cfg.enabled) }
    var portText by remember { mutableStateOf(cfg.port.toString()) }
    var lan by remember { mutableStateOf(cfg.lanReachable) }
    var token by remember { mutableStateOf(cfg.token) }
    var running by remember { mutableStateOf(McpServer.isRunning) }
    var actualPort by remember { mutableIntStateOf(McpServer.port) }
    var conns by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    var lastError by remember { mutableStateOf(cfg.lastError) }
    /** 刚点开开关的时刻。用来给「开了却起不来」一个死线，超时就把开关弹回去 */
    var enableAt by remember { mutableLongStateOf(0L) }
    /**
     * 兜底模式：前台服务怎么都起不来时，直接在 App 进程里监听那个端口。
     *
     * 加了它是因为实测过：这台机器上开关点开、端口始终没有 enter listening，
     * 而服务层连异常都没留下（说明进程里那条 onStartCommand 根本没跑到底）。
     * 端口能不能 bind 和服务能不能起来是两件事，不该被同一个失败绑死——
     * 进程内 bind 一次就能把这两件事分开：bind 得动就用，bind 不动才真报错。
     */
    var localMode by remember { mutableStateOf(false) }
    /** 已经为哪一次开启做过兜底尝试，避免每 2 秒重复 bind */
    var fallbackFor by remember { mutableLongStateOf(-1L) }

    // 服务状态在另一个线程改，这里靠轮询同步显示。2 秒一次、只读几个字段，代价可以忽略。
    LaunchedEffect(tick) {
        while (true) {
            running = McpServer.isRunning
            actualPort = McpServer.port
            conns = McpServer.activeConnections
            if (running) {
                if (enableAt > 0L) {
                    enableAt = 0L
                    if (!localMode) lastError = null
                }
            } else if (enabled) {
                val now = System.currentTimeMillis()
                val waited = if (enableAt > 0L) now - enableAt else 0L
                if (enableAt > 0L && waited > 3_000L && fallbackFor != enableAt) {
                    // 前台服务 3 秒还没进监听，不再等它，就地起一个
                    fallbackFor = enableAt
                    val r = withContext(Dispatchers.IO) {
                        McpServer.start(context, cfg.port, cfg.lanReachable, cfg.token)
                    }
                    if (r.isSuccess) {
                        localMode = true
                        running = true
                        actualPort = McpServer.port
                        val svcErr = cfg.lastError
                        lastError = if (svcErr.isNullOrBlank()) null
                        else "前台服务没起来（$svcErr），已改为就地监听"
                        cfg.lastError = null
                    } else {
                        lastError = r.exceptionOrNull()
                            ?.let { "${it.javaClass.simpleName}: ${it.message}" }
                            ?: cfg.lastError
                            ?: "端口没能打开"
                        cfg.lastError = lastError
                    }
                } else if (enableAt > 0L && waited > 9_000L && fallbackFor == enableAt) {
                    // 服务没起来、就地 bind 也失败：这才是真的开不了，开关退回关闭
                    enabled = false
                    cfg.enabled = false
                    enableAt = 0L
                    localMode = false
                    McpService.stop(context)
                    if (lastError.isNullOrBlank()) {
                        lastError = "服务没起来，端口也没能就地打开，且没有任何异常信息"
                        cfg.lastError = lastError
                    }
                }
            } else if (lastError == null) {
                // 失败原因可能是 Service 线程写的，比这轮轮询晚到一点，这里补读一次
                lastError = cfg.lastError
            }
            delay(2_000L)
        }
    }

    val host = remember(tick, lan, running) {
        if (lan) McpServer.localAddresses().firstOrNull() ?: "本机 IP" else "127.0.0.1"
    }
    val endpoint = "http://$host:${if (running) actualPort else portText.toIntOrNull() ?: cfg.port}/mcp"

    fun applyAndRestart() {
        cfg.port = portText.toIntOrNull() ?: cfg.port
        portText = cfg.port.toString()
        cfg.lanReachable = lan
        if (enabled) {
            McpService.stop(context)
            McpServer.stop()
            cfg.lastError = null
            lastError = null
            localMode = false
            fallbackFor = -1L
            enableAt = System.currentTimeMillis()
            McpService.start(context)
            tick++
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("AI 接入", style = AppType.titleLarge, color = colors.onSurface)
                        Text(
                            text = when {
                                running && localMode -> "就地监听 · 端口 $actualPort"
                                running -> "运行中 · 端口 $actualPort"
                                enabled -> "已开启，但端口没起来"
                                else -> "未开启"
                            },
                            style = AppType.labelSmall,
                            color = when {
                                running -> palette.info
                                enabled -> palette.warn
                                else -> colors.onSurfaceSecondary
                            },
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = colors.onSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        }
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(4.dp))

            // ── 开关与端点 ────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeader("MCP 服务")
                    Text(
                        "开一个本机端口，让电脑上的 AI 客户端（Claude Code / Cursor / Codex）直接读这份日志。" +
                            "9 个只读工具随便问；开采集、暂停继续、重检通道这 4 个会改状态，客户端会先跟你确认。" +
                            "清缓冲、换 token、改端口仍然只能你在手机上点。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("启用", style = AppType.bodyMedium, color = colors.onSurface)
                            Text(
                                if (running) "已监听 · $conns 个连接" else "关闭后端口立即释放",
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = { on ->
                                enabled = on
                                cfg.enabled = on
                                if (on) {
                                    lastError = null
                                    cfg.lastError = null
                                    localMode = false
                                    fallbackFor = -1L
                                    enableAt = System.currentTimeMillis()
                                    McpService.start(context)
                                } else {
                                    enableAt = 0L
                                    localMode = false
                                    fallbackFor = -1L
                                    // 就地监听不是服务，stop 服务关不掉它，得单独放端口
                                    McpServer.stop()
                                    McpService.stop(context)
                                }
                                tick++
                            }
                        )
                    }

                    // 开着却没在监听 = 失败。这一行不给的话，用户只能看到一颗绿的开关
                    // 和一句「未开启」，既分不清是没点开还是点开了没起来，也拿不到任何线索。
                    if (enabled && !running) {
                        Text(
                            if (lastError.isNullOrBlank()) "端口没在监听，正在起监听…"
                            else "正在重试：$lastError",
                            style = AppType.labelSmall,
                            color = palette.warn,
                            lineHeight = 17.sp
                        )
                    } else if (running && localMode) {
                        Text(
                            if (lastError.isNullOrBlank())
                                "这一步是 App 进程自己开的端口：退到后台或被清掉进程，连接就断"
                            else "$lastError（现在由 App 进程自己开端口，App 活着就能连）",
                            style = AppType.labelSmall,
                            color = palette.warn,
                            lineHeight = 17.sp
                        )
                    } else if (!enabled && !lastError.isNullOrBlank()) {
                        Text(
                            "上次启动失败：$lastError",
                            style = AppType.labelSmall,
                            color = palette.error,
                            lineHeight = 17.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("局域网可访问", style = AppType.bodyMedium, color = colors.onSurface)
                            Text(
                                if (lan) "同 Wi-Fi 的电脑可直接连" else "只有 adb forward 能连（更安全）",
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary
                            )
                        }
                        Switch(
                            checked = lan,
                            onCheckedChange = { v ->
                                lan = v
                                applyAndRestart()
                            }
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { s ->
                                val clean = s.filter { it.isDigit() }.take(5)
                                portText = clean
                            },
                            modifier = Modifier.weight(1f),
                            label = { Text("端口", style = AppType.labelSmall) },
                            singleLine = true
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { applyAndRestart() },
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) { Text("应用") }
                    }

                    CopyRow(
                        label = "端点",
                        value = endpoint,
                        mono = true,
                        onCopied = { toast(context, "端点已复制") }
                    )
                }
            }

            // ── 凭证 ──────────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("访问令牌")
                    Text(
                        "每个请求都要带这个 Bearer token，没有它就 401。点「换一个」当场作废旧的那份。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    CopyRow(
                        label = "token",
                        value = token,
                        mono = true,
                        mask = true,
                        onCopied = { toast(context, "token 已复制") }
                    )
                    OutlinedButton(
                        onClick = {
                            token = cfg.rotateToken()
                            applyAndRestart()
                            toast(context, "已换新 token，旧的立即失效")
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("换一个") }
                }
            }

            // ── 怎么连 ────────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeader("三步连上")
                    Text(
                        "1. 手机和电脑连同一个 Wi-Fi（或 USB + adb forward）\n" +
                            "2. 电脑上跑下面那条命令\n" +
                            "3. 让 AI 先问「日志现在什么状态」",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 20.sp
                    )

                    val cmd = "claude mcp add --transport http loglens $endpoint --header \"Authorization: Bearer $token\""
                    CopyRow(
                        label = "Claude Code",
                        value = cmd,
                        mono = true,
                        onCopied = { toast(context, "命令已复制") }
                    )

                    val json = """
                        {
                          "mcpServers": {
                            "loglens": {
                              "type": "http",
                              "url": "$endpoint",
                              "headers": { "Authorization": "Bearer $token" }
                            }
                          }
                        }
                    """.trimIndent()
                    CopyRow(
                        label = "通用 JSON（Cursor / Codex）",
                        value = json,
                        mono = true,
                        onCopied = { toast(context, "配置已复制") }
                    )

                    Text(
                        "连不上先做一件事：电脑浏览器打开 http://$host:${if (running) actualPort else cfg.port}/health" +
                            " —— 能看到 ok 就是端口通，问题出在 token 或客户端配置；看不到就是网络或端口被占。",
                        style = AppType.labelSmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 16.sp
                    )
                }
            }

            // ── 工具 ──────────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader("AI 能用的 ${McpTools.tools.size} 个工具")
                    listOf("读日志", "诊断", "控制").forEach { group ->
                        val items = McpTools.tools.filter { it.group == group }
                        if (items.isEmpty()) return@forEach
                        // 数字与「会改状态」的判断都从工具自己的注解算出来，
                        // 不再写死文案——写死过一次，把纯只读的 list_apps 也算成了写工具
                        Text(
                            when (group) {
                                "读日志" -> "读日志 · ${items.size} 个 · 一个字节都不改"
                                "诊断" -> "诊断 · ${items.size} 个 · 跑 dumpsys，慢，串行执行"
                                else -> "控制 · ${items.size} 个 · 其中 " +
                                    "${items.count { it.destructive }} 个会改采集状态，客户端会先弹确认"
                            },
                            style = AppType.labelMedium,
                            color = if (group == "控制") colors.primary else colors.onSurfaceSecondary
                        )
                        items.forEach { t ->
                            Column(Modifier.padding(start = 8.dp)) {
                                Text(
                                    t.name,
                                    style = AppType.labelMedium,
                                    color = colors.onSurface,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    t.title,
                                    style = AppType.bodySmall,
                                    color = colors.onSurfaceSecondary,
                                    lineHeight = 16.sp
                                )
                                if (!t.readOnly) {
                                    Text(
                                        if (t.destructive) "会改采集状态" else "只重探通道，不碰采集与窗口数据",
                                        style = AppType.labelSmall,
                                        color = if (t.destructive) colors.primary else colors.onSurfaceSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ── 边界 ──────────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeader("这条通道的边界")
                    Text(
                        "· 读日志与诊断是只读的：不改采集状态、不碰你的设置\n" +
                            "· 控制类能开始 / 暂停 / 停止采集：会替换或终结当前窗口里的数据，" +
                            "客户端会先向你征得同意\n" +
                            "· 仍然不给的：清空缓冲、换 token、改端口、往任意路径导出 —— 前一个不可逆，" +
                            "后几个会把 AI 自己的连接掐断\n" +
                            "· 日志正文默认脱敏：search_logs / get_crash / get_context 返回的行里，" +
                            "token、手机号、邮箱、UUID、长串十六进制标识在返回前已按 App 内同一套规则替换\n" +
                            "· 不脱敏的几处，说清楚免得误会：timeline 的事件摘要、binder 样本、" +
                            "应用路径（codePath / dataDir）都是原样给出 —— 排查就要靠它们\n" +
                            "· 只绑局域网：不往公网暴露，也没有做内网穿透\n" +
                            "· 关掉开关或划掉通知，端口当场释放\n" +
                            "· token 明文存在 App 私有目录里 —— 能读 /data/data 的人本来也能读日志，" +
                            "所以没做 Keystore 加密，别把它当第二道防线",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CopyRow(
    label: String,
    value: String,
    mono: Boolean,
    mask: Boolean = false,
    onCopied: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val shown = if (mask && value.length > 12) value.take(6) + "…" + value.takeLast(4) else value
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = AppType.labelSmall, color = colors.onSurfaceSecondary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = shown,
                style = AppType.bodySmall,
                color = colors.onSurface,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                maxLines = 3,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText(label, value))
                    onCopied()
                },
                modifier = Modifier.height(36.dp),
                shape = RoundedCornerShape(12.dp)
            ) { Text("复制", style = AppType.labelSmall) }
        }
    }
}

private fun toast(context: Context, msg: String) {
    runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
}
