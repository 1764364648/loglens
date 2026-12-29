package dev.loglens.ui

import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import dev.loglens.data.IssueHit
import dev.loglens.data.IssueRules
import dev.loglens.service.OverlayLogService
import dev.loglens.util.LogFiles
import dev.loglens.util.SnapshotImage
import dev.loglens.util.ExportFormats
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.capture.CaptureController
import dev.loglens.shizuku.ShellRunner
import dev.loglens.data.AiConfig
import dev.loglens.data.CrashArchive
import dev.loglens.data.CrashEpisode
import dev.loglens.data.CrashEpisodes
import dev.loglens.data.CompiledFilter
import dev.loglens.data.CompiledHighlights
import dev.loglens.data.CrashAggregate
import dev.loglens.data.CrashStats
import dev.loglens.data.FilterPreset
import dev.loglens.data.HighlightRule
import dev.loglens.data.HighlightStore
import dev.loglens.data.AppGraph
import dev.loglens.data.LogEntry
import dev.loglens.data.LogSegment
import dev.loglens.data.LogFilter
import dev.loglens.data.LogLevel
import dev.loglens.data.LogRepository
import dev.loglens.data.Prefs
import dev.loglens.data.PresetStore
import dev.loglens.data.ProcNames
import dev.loglens.logcat.DeviceLogGuard
import dev.loglens.ui.mx.BottomAppBar
import dev.loglens.ui.mx.ButtonDefaults
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.FilterChip
import dev.loglens.ui.mx.FilterChipDefaults
import dev.loglens.ui.mx.FloatingActionButton
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.OutlinedTextField
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Surface
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TextButton
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import dev.loglens.ui.theme.LocalLogPalette
import dev.loglens.ui.theme.LogPalette
import dev.loglens.util.ExportFormat
import dev.loglens.util.Exporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** 顶栏：目标包名 + 采集状态胶囊。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogTopBar(
    ui: LogScreenUi,
    capturing: Boolean,
    sessionPaused: Boolean,
    targetLabel: String,
    targetPkg: String,
    onBack: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLogPalette.current

    TopAppBar(
        title = {
            Column {
                Text(
                    targetLabel.ifBlank { "实时日志" },
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    targetPkg,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace
                    ),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = colors.onSurface
                )
            }
        },
        actions = {
            StatusChip(
                label = when {
                    ui.paused || sessionPaused -> "已暂停"
                    capturing -> "实时"
                    else -> "已停止"
                },
                color = when {
                    ui.paused || sessionPaused -> palette.warn
                    capturing -> palette.info
                    else -> colors.onSurfaceVariant
                }
            )
            Spacer(Modifier.width(16.dp))
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
    )
}

/** 底栏：多选操作条 / 采集操作条。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogBottomBar(
    ui: LogScreenUi,
    visible: List<LogEntry>,
    prefs: Prefs,
    listState: LazyListState,
    targetPkg: String,
    logs: LogRepository
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val aiCfg = remember(context) { AiConfig(context) }

    if (ui.selectMode) {
        SelectionBar(
            count = ui.picked.size,
            onCopy = {
                val list = visible.filter { it.id in ui.picked }
                if (list.isEmpty()) {
                    Toast.makeText(context, "没选日志", Toast.LENGTH_SHORT).show()
                } else {
                    Exporter.copy(context, Exporter.dump(list))
                    Toast.makeText(context, "已复制 ${list.size} 行", Toast.LENGTH_SHORT).show()
                }
            },
            onShare = {
                val list = visible.filter { it.id in ui.picked }
                if (list.isEmpty()) {
                    Toast.makeText(context, "没选日志", Toast.LENGTH_SHORT).show()
                } else {
                    Exporter.shareText(context, Exporter.dump(list))
                }
            },
            onAi = {
                // 配好并同意过才直接进分析；否则先给设置页，把「会外发什么」摆在发送之前
                if (aiCfg.enabled && aiCfg.consented && aiCfg.isReady) {
                    ui.aiEpisodes = emptyList()
                    ui.aiOpen = true
                } else {
                    ui.aiSettingsOpen = true
                }
            },
            onSelectAll = {
                ui.picked.clear()
                visible.forEach { ui.picked.add(it.id) }
            },
            onExit = {
                ui.selectMode = false
                ui.picked.clear()
            }
        )
    } else {
        LogActionBar(
            paused = ui.paused,
            autoScroll = ui.autoScroll,
            aiReady = aiCfg.enabled && aiCfg.consented && aiCfg.isReady,
            onPauseToggle = {
                val next = !ui.paused
                ui.paused = next
                ui.pausedRef.set(next)
                if (next) {
                    // 「暂停」就是真的停下采集：logcat 断流 → 通知和岛一起变「已暂停采集」，
                    // 不再出现「页面说暂停了、日志还在涨」这种事
                    CaptureController.pause()
                    ui.hold.clear()
                    ui.holdIds.clear()
                    ui.heldCount = 0
                } else {
                    // 「继续」把会话按原参数拉回来，再补齐暂停期间压在手上的行
                    CaptureController.resume()
                    ui.flushHold(scope, listState)
                }
            },
            onClear = {
                logs.clear()
                ui.items.clear()
                ui.hold.clear()
                ui.seen.clear()
                ui.holdIds.clear()
                ui.heldCount = 0
                // 清空后必须回到最新位置，否则新日志进来看不见，像是"清空后就不动了"
                scope.launch { runCatching { listState.scrollToItem(0) } }
                Toast.makeText(context, "已清空", Toast.LENGTH_SHORT).show()
            },
            onAi = {
                if (!(aiCfg.enabled && aiCfg.consented && aiCfg.isReady)) {
                    ui.aiSettingsOpen = true
                } else {
                    // 有崩溃就直接分析工具自己切好的那几段（不同签名最多 5 种）；
                    // 没有崩溃就进多选，让用户勾要看的行，而不是弹一个「没有可发送的日志」
                    val recent = visible.take(600)
                    val offset = visible.size - recent.size
                    val eps = if (recent.isEmpty()) emptyList() else {
                        CrashEpisodes.scan(recent.asReversed()).map {
                            it.copy(
                                from = it.from + offset,
                                to = it.to + offset,
                                headIdx = it.headIdx + offset
                            )
                        }
                    }
                    if (eps.isNotEmpty()) {
                        val distinct = LinkedHashMap<String, CrashEpisode>()
                        eps.forEach { distinct[it.sig] = it }
                        ui.aiArchiveLines = null
                        ui.aiEpisodes = distinct.values.sortedBy { it.from }.takeLast(5)
                        ui.aiOpen = true
                    } else if (CrashArchive.latest() != null) {
                        // 当前这几百行里没有崩溃，但崩溃确实发生过——只是已经滚出缓冲。
                        // 用当时抄下来的存档分析，别让用户看到「写着崩溃 3、AI 说没检测到崩溃」。
                        val hit = CrashArchive.latest()!!
                        ui.picked.clear()
                        ui.aiArchiveLines = hit.lines
                        ui.aiEpisodes = listOf(hit.episode)
                        ui.selectMode = false
                        ui.aiOpen = true
                    } else {
                        // 内存里没有：去磁盘存档翻（App 重启后内存是空的，但文件还在）。
                        // 读盘不能在按钮回调里同步做，整段放到协程里，失败再回落到「最近报错行」。
                        val archiveDir = java.io.File(context.filesDir, CrashArchive.DIR_NAME)
                        scope.launch {
                            val snap = withContext(Dispatchers.IO) { CrashArchive.files(archiveDir).firstOrNull() }
                            val fromDisk = snap?.let { withContext(Dispatchers.IO) { CrashArchive.load(it.file) } }
                                ?: emptyList()
                            if (snap != null && fromDisk.isNotEmpty()) {
                                ui.aiArchiveLines = fromDisk
                                ui.aiEpisodes = listOf(
                                    CrashArchive.episodeOf(fromDisk, snap.sig, snap.time, fromDisk.first().pid)
                                )
                                ui.picked.clear()
                                ui.selectMode = false
                                ui.aiOpen = true
                                return@launch
                            }
                            // 确实没有崩溃（这次会话还没崩过，崩溃早于本页打开，且没落过盘）：
                            // 工具自己挑最近的报错行
                            val auto = LogSegment.autoPick(recent)
                            if (auto.ids.isEmpty()) {
                                Toast.makeText(context, "这屏还没有可用日志", Toast.LENGTH_SHORT).show()
                            } else {
                            ui.picked.clear()
                            ui.picked.addAll(auto.ids)
                            ui.aiEpisodes = emptyList()
                            ui.aiArchiveLines = null
                            ui.selectMode = false
                            // 会话累计崩溃不为 0 时，措辞要解释清楚「为什么这次没崩溃段可分」，
                            // 否则和顶部那行统计互相打脸
                            val crashTotal = ui.stats.crashes
                            val why = if (crashTotal > 0) {
                                "本会话崩溃 $crashTotal 次都已滚出缓冲，没留下崩溃段；"
                            } else ""
                            Toast.makeText(
                                    context,
                                    "${why}已自动带上${auto.label}" +
                                        "（共 ${auto.total} 条，取最近 ${auto.ids.size} 条）",
                                    Toast.LENGTH_LONG
                                ).show()
                                ui.aiOpen = true
                            }
                        }
                    }
                }
            },
            onExport = { ui.exportOpen = true },
            onShare = {
                scope.launch {
                    val data = withContext(Dispatchers.IO) {
                        visible.asReversed()
                    }
                    if (data.isEmpty()) {
                        Toast.makeText(context, "没有可分享的日志", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val file = withContext(Dispatchers.IO) {
                        ExportFormats.export(context, data, targetPkg, ui.exportFormat)
                    }
                    if (file != null) {
                        runCatching {
                            ExportFormats.shareFile(context, file, ui.exportFormat.mime)
                        }
                    } else {
                        Toast.makeText(context, "分享失败", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onFollowToggle = {
                ui.autoScroll = !ui.autoScroll
                prefs.autoScroll = ui.autoScroll
                if (ui.autoScroll) scope.launch { listState.scrollToItem(0) }
            }
        )
    }

    if (ui.aiSettingsOpen) {
        AiSettingsDialog(
            cfg = aiCfg,
            onDismiss = { ui.aiSettingsOpen = false },
            onReady = {
                ui.aiSettingsOpen = false
                if (aiCfg.enabled && aiCfg.consented && aiCfg.isReady) ui.aiOpen = true
            }
        )
    }

    if (ui.aiOpen) {
        AiAnalyzeDialog(
            cfg = aiCfg,
            // 崩溃已滚出缓冲时用存档那份副本，否则按当前视图（visible 是新→旧，发出去要正序）
            lines = ui.aiArchiveLines ?: visible.asReversed(),
            picked = ui.picked.toSet(),
            episodes = ui.aiEpisodes,
            fromArchive = ui.aiArchiveLines != null,
            onDismiss = {
                ui.aiOpen = false
                ui.aiEpisodes = emptyList()
                ui.aiArchiveLines = null
            },
            onOpenSettings = {
                ui.aiOpen = false
                ui.aiSettingsOpen = true
            }
        )
    }
}

/** 列表上方的四条提示：跳转提示、暂停横幅、通道被拦、搜索历史。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogNotices(
    ui: LogScreenUi,
    prefs: Prefs,
    blocked: Boolean,
    visible: List<LogEntry>
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val palette = LocalLogPalette.current

    // 崩溃事件由工具自己切，用户不必知道哪几行是崩溃。
    // 只看最近 600 行：够覆盖「刚崩过」，又不至于每次重组都扫整份缓冲。
    val episodes = remember(visible) {
        val recent = visible.take(600)
        val offset = visible.size - recent.size
        CrashEpisodes.scan(recent.asReversed()).map {
            it.copy(from = it.from + offset, to = it.to + offset, headIdx = it.headIdx + offset)
        }
    }
    val aiCfg = remember(context) { AiConfig(context) }

    if (episodes.isNotEmpty()) {
        val latest = episodes.last()
        // 一次分析带上所有「不同」的崩溃，同签名只算一种；最多 5 种，防止 token 失控
        val distinct = LinkedHashMap<String, CrashEpisode>()
        episodes.forEach { distinct[it.sig] = it }
        val picks = distinct.values.sortedBy { it.from }.takeLast(5)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(10.dp),
            color = colors.error.copy(alpha = 0.12f),
            contentColor = colors.error
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (picks.size > 1) {
                            "检测到 ${picks.size} 种崩溃 · 最新：${latest.title}"
                        } else {
                            "检测到崩溃 · ${latest.title}"
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        "${latest.bodyLines} 行本体 + ${latest.headIdx - latest.from} 行前置上下文" +
                            if (latest.repeats > 1) " · 同签名共 ${latest.repeats} 次" else "",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                TextButton(
                    onClick = {
                        if (aiCfg.enabled && aiCfg.consented && aiCfg.isReady) {
                            ui.aiEpisodes = picks
                            ui.aiOpen = true
                        } else {
                            ui.aiSettingsOpen = true
                        }
                    }
                ) { Text("AI 分析") }
            }
        }
    }

    ui.jumpHint?.let { hint ->
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            shape = RoundedCornerShape(10.dp),
            color = palette.warn.copy(alpha = 0.14f),
            contentColor = palette.warn
        ) {
            Text(
                hint,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }

    if (ui.paused) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(10.dp),
            color = palette.warn.copy(alpha = 0.12f),
            contentColor = palette.warn
        ) {
            Text(
                if (ui.heldCount > 0) {
                    "已暂停采集，这期间新进来 ${fmt(ui.heldCount.toLong())} 条，点「继续」补齐"
                } else {
                    "已暂停采集 · 日志流已停，点「继续」恢复抓取"
                },
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }

    if (blocked) {
        ChannelBlockedCard(
            onDismiss = { CaptureController.dismissChannelBlocked() },
            onOpenDialer = {
                if (!DeviceLogGuard.openDialer(context)) {
                    Exporter.copy(context, DeviceLogGuard.ENGINEER_CODE)
                    Toast.makeText(
                        context,
                        "无法调起拨号盘，工程码已复制",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onRaiseLevel = {
                scope.launch {
                    val r = withContext(Dispatchers.IO) { DeviceLogGuard.raiseLevel() }
                    Toast.makeText(context, r, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    if (ui.history.isNotEmpty()) {
        HistoryChips(
            history = ui.history.take(8),
            onPick = { q ->
                ui.query = q
                ui.regex = false
            },
            onRemove = { q ->
                prefs.dropQuery(q)
                ui.history = prefs.queryHistory.split("\n").filter { it.isNotBlank() }
            }
        )
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * 自授权掉线提醒。
 *
 * `pm grant` 拿到的东西不是永久的：重装、清数据、ROM 闲置重置、系统升级都可能把它收回去，
 * 而且收回去时界面上不会有任何动静——用户只会觉得“怎么又只能看自己了”。
 * 所以这里每 20 秒复查一次（探针自己有 30 秒缓存，不会把 logcat 打爆），
 * 一旦从“能用”变成“不能用”就挂一条，并给一键重授。
 */
@Composable
internal fun PermissionBanner() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    var health by remember { mutableStateOf(ShellRunner.Health.UNKNOWN) }
    var granting by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            health = withContext(Dispatchers.IO) {
                runCatching { ShellRunner.healthCheck() }.getOrDefault(ShellRunner.Health.UNKNOWN)
            }
            delay(20_000)
        }
    }

    if (dismissed) return
    if (health != ShellRunner.Health.REVOKED && health != ShellRunner.Health.DEGRADED) return

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        color = colors.tertiaryContainer.copy(alpha = 0.55f),
        contentColor = colors.onTertiaryContainer
    ) {
        Column(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 4.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        ShellRunner.healthTitle(health),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        ShellRunner.healthDetail(health),
                        style = MaterialTheme.typography.labelSmall
                    )
                    if (lastResult.isNotBlank()) {
                        Text(lastResult, style = MaterialTheme.typography.labelSmall)
                    }
                }
                TextButton(
                    enabled = !granting,
                    onClick = {
                        granting = true
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching { ShellRunner.selfGrantReadLogs(context.packageName) }.getOrNull()
                            }
                            val after = withContext(Dispatchers.IO) {
                                runCatching { ShellRunner.healthCheck() }.getOrDefault(ShellRunner.Health.UNKNOWN)
                            }
                            health = after
                            granting = false
                            lastResult = when {
                                report == null -> "重授失败，没拿到结果"
                                after == ShellRunner.Health.OK -> "已恢复"
                                else -> report.detail.take(90)
                            }
                            if (after == ShellRunner.Health.OK) {
                                Toast.makeText(context, "自授权已恢复", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) { Text(if (granting) "重授中…" else "重新授权") }
                TextButton(onClick = { dismissed = true }) { Text("先不管") }
            }
        }
    }
}
