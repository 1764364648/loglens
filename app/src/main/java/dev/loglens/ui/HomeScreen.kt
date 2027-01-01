package dev.loglens.ui

import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import dev.loglens.ui.theme.AppType
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import dev.loglens.capture.CaptureController
import dev.loglens.data.AppRepository
import dev.loglens.data.Foreground
import dev.loglens.data.Prefs
import dev.loglens.mcp.AiActivity
import dev.loglens.shizuku.ShizukuHelper
import dev.loglens.ui.mx.Button
import dev.loglens.ui.mx.ButtonDefaults
import dev.loglens.ui.mx.AlertDialog
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.HorizontalDivider
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.OutlinedButton
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Surface
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TextButton
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import dev.loglens.ui.theme.LocalLogPalette
import dev.loglens.data.UiPresence
import dev.loglens.shizuku.ShellRunner
import kotlinx.coroutines.delay

/**
 * 首页只回答一个问题：现在该做什么。
 *
 * 结构按状态收敛：
 * - Shizuku 没跑 / 没授权：首页只留一张复述状态的卡，主操作（打开 Shizuku / 请求授权）吸底常驻；
 * - 就绪：目标应用 + 三个高频开关 + 工具箱入口，最多三张卡；
 * - 低频项（events 缓冲、崩溃前预录、落盘轮转）收进「采集设置」二级页，诊断与取证收进「工具箱」二级页。
 *
 * 主操作不放进页面流，而是固定底部栏：拇指区常驻，不用滑到底才够得着。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    prefs: Prefs,
    selected: AppRepository.AppItem?,
    state: CaptureController.State,
    onPickApp: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTools: () -> Unit,
    onSwitchForeground: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current

    var alive by remember { mutableStateOf(ShizukuHelper.isBinderAlive()) }
    var granted by remember { mutableStateOf(ShizukuHelper.isPermissionGranted()) }
    // 「装没装」和「服务起没起」是两件事：前者要引导去下载，后者只要引导去打开
    var installed by remember { mutableStateOf(ShizukuHelper.isShizukuInstalled(context)) }
    var autoRequested by remember { mutableStateOf(false) }
    var restoredPreRecord by remember { mutableStateOf(false) }
    var lastCrash by remember { mutableStateOf(prefs.lastCrash) }
    // 当前实际在走的采集通道。判定逻辑（root → Shizuku → 自授权）早就在 ShellRunner.backend() 里，
    // 但首页这张卡一直只认 Shizuku，授了自授权也照旧写「Shizuku 服务」，看着像没认出来。
    var backend by remember { mutableStateOf(ShellRunner.Backend.NONE) }
    var selfGranted by remember { mutableStateOf(false) }
    // 权限位说 granted、可真读一次被挡住（ROM / 会话没允许）时，要能和「真就绪」区分开，
    // 否则卡片写着「已就绪」，采集却一行都收不到
    var selfHealth by remember { mutableStateOf(ShellRunner.Health.UNKNOWN) }

    // 高频开关留在首页，改一次立刻写回
    var saveToFile by remember { mutableStateOf(prefs.saveToFile) }
    var highlightCrash by remember { mutableStateOf(prefs.highlightCrash) }
    var globalMode by remember { mutableStateOf(prefs.globalMode) }

    // Shizuku 的 binder 生死有官方事件（OnBinderReceived / OnBinderDead），
    // 页面打开时用 sticky 版注册，立即拿一次当前值，之后只靠回调。
    // 这样「Shizuku 被杀了」能当场反映，而不是等下一次轮询撞上。
    var binderRev by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val off = ShizukuHelper.observeBinder { binderRev++ }
        onDispose { off() }
    }

    LaunchedEffect(Unit) {
        // 探测分两类：
        //   binder 生死：事件驱动（上面的 observeBinder），不等轮询
        //   通道语义 / 权限位：只在「事件到了」「回前台」「结果变了」时重算，**一个定时器都没有**
        //
        // 权限位为什么不需要定时盯着：Android 官方权限指南要求的是「每次执行需要该权限的操作时
        // 检查自己是否具有该权限」——也就是用前校验，而不是后台定时盯状态。
        // 采集引擎每次 spawn 都会调 readLogsGranted()，那才是真正该校验的时刻。
        // Shizuku 官方 API 也只有 binder 生死 + 「你自己发起请求」的结果两种监听，
        // 没有「授权被别人撤销」的通知；用户去 Shizuku 里改设置后必然要回到本页面，
        // 所以「回前台查一次」覆盖了唯一可能的时机（AppOpsNext 这类成熟工具也是这么做的）。
        //
        // root 那边同样没有定时：结论按「本次开机」落盘（Magisk 装/删都要重启），
        // 同一次开机内问过就不再问；重启后 bootKey 变了才会再探一次。
        var justResumed = true
        var lastChannelKey = -1
        var lastBackendGranted: Boolean? = null
        var wasOnScreen = true
        while (true) {
            // 页面在后台或熄屏时没人看这块状态，一次 IPC 都不发。
            // 熄屏时 Activity 仍是 resumed，只看 visible() 会漏，所以还要看亮屏状态。
            val screenOn = runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
            }.getOrDefault(true)
            val onScreen = screenOn && UiPresence.visible()
            // 刚从后台/熄屏回来：用户可能就在外面装了 Shizuku、给了 root 或授了权，强制重算一次
            if (onScreen && !wasOnScreen) {
                lastBackendGranted = null
                justResumed = true
            }
            wasOnScreen = onScreen
            if (onScreen) {
                val revChanged = binderRev != lastChannelKey
                // 只有两个时机问权限：binder 生死变了，或者用户刚回到这个页面。
                // 没有定时器——页面一直开着不动的时候，一次 IPC 都不会发。
                if (revChanged || justResumed) {
                    justResumed = false
                    alive = ShizukuHelper.isBinderAlive()
                    granted = alive && ShizukuHelper.isPermissionGranted()
                }
                // 用户切出去装完 Shizuku 再回来，这里要能自己认出来
                if (!alive) installed = ShizukuHelper.isShizukuInstalled(context)
                // 通道语义只在「binder 事件 / 授权结果变了 / 回前台」时重算。
                // root 的探测本身现在是「一次开机问一次」，这里再问也几乎不花钱。
                if (revChanged || granted != lastBackendGranted) {
                    lastChannelKey = binderRev
                    lastBackendGranted = granted
                    val snap = withContext(Dispatchers.IO) {
                        val b = runCatching { ShellRunner.backend() }
                            .getOrDefault(ShellRunner.Backend.NONE)
                        val sg = runCatching { ShellRunner.readLogsGranted() }.getOrDefault(false)
                        // 只有真走自授权时才深查一次：有 root / Shizuku 时采集不靠它，
                        // 深查只会白起一个 logcat 探针（Android 13 上还会弹一次系统框）
                        val h = if (b == ShellRunner.Backend.SELF_GRANT) {
                            runCatching { ShellRunner.deepCheck() }
                                .getOrDefault(ShellRunner.Health.UNKNOWN)
                        } else {
                            ShellRunner.Health.OK
                        }
                        Triple(b, sg, h)
                    }
                    backend = snap.first
                    selfGranted = snap.second
                    selfHealth = snap.third
                }
            }
            // 服务一就绪就弹一次授权，免得多点一步
            if (alive && !granted && !autoRequested) {
                autoRequested = true
                ShizukuHelper.requestPermission(context) { ok -> granted = ok }
            }
            // 上次开着预录的话，进程重启后把它接回来：设置里的开关是真在跑的，不是摆设
            if (alive && granted && prefs.preRecord && !restoredPreRecord) {
                restoredPreRecord = true
                val pkg = prefs.lastPackage
                if (pkg.isNotBlank() && CaptureController.state.value is CaptureController.State.Idle) {
                    val app = withContext(Dispatchers.IO) { AppRepository.resolve(context, pkg) }
                    if (app != null) CaptureController.startPassive(app)
                }
            }
            // 前台 1 秒转一圈只是为了尽快接住事件标记（每圈只读两个布尔，不发 IPC）；
            // 后台/熄屏时拉长到 4 秒
            delay(if (onScreen) 1000L else 4000L)
        }
    }

    // 离开首页就把授权结果监听注销，否则回调 lambda 会一直持有 Activity context
    DisposableEffect(Unit) {
        onDispose { ShizukuHelper.releaseListener() }
    }

    val capturing = state is CaptureController.State.Capturing
    val preparing = state is CaptureController.State.Preparing
    // 能不能开工看的是「有任意一条通道」，不是「Shizuku 授权成功」：
    // 只认 Shizuku 会让自授权/root 的机器被灰成不可用。
    // 自授权 DEGRADED（权限位在但读不到）不算就绪：让用户选完应用点开始，只会静默收不到行
    val ready = backend != ShellRunner.Backend.NONE &&
        selfHealth != ShellRunner.Health.DEGRADED
    val needManual = alive && !granted && ShizukuHelper.needManualGrant(context)

    fun openShizuku() {
        if (!ShizukuHelper.openShizukuManager(context)) {
            Toast.makeText(context, "没找到 Shizuku，请先装好并用无线调试启动", Toast.LENGTH_LONG).show()
        }
    }

    /** 没装时给一条能走的路：直接打开下载页，而不是只弹一句「请先装好」 */
    fun installShizuku() {
        val ok = runCatching {
            context.startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    "https://shizuku.rikka.app/zh-hans/download/".toUri()
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
        if (!ok) {
            Toast.makeText(context, "打不开浏览器，请手动搜索 Shizuku 下载", Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "日志捕获",
                        style = AppType.titleLarge,
                        color = colors.onSurface
                    )
                },
                actions = {
                    StatusChip(
                        label = when {
                            capturing -> "采集中"
                            preparing -> "启动中"
                            else -> "空闲"
                        },
                        color = when {
                            capturing -> palette.info
                            preparing -> palette.warn
                            else -> colors.onSurfaceSecondary
                        }
                    )
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Rounded.Settings,
                            contentDescription = "设置",
                            tint = colors.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        },
        bottomBar = {
            HomeActionBar(
                alive = alive,
                granted = granted,
                installed = installed,
                needManualGrant = needManual,
                // backend 是缓存值，可能还停在授权前那一拍；selfGranted 是探针直读的结果，
                // 两者取或，避免「刚授完权、卡片已显示就绪、按钮还拦着去开 Shizuku」的空窗
                // 自授权要「权限位在」且「真读一次没被挡」才算就绪：
                // 只有权限位时给「开始捕获」，点下去只会静默收不到行
                localReady = backend == ShellRunner.Backend.ROOT ||
                    (backend == ShellRunner.Backend.SELF_GRANT &&
                        selfHealth != ShellRunner.Health.DEGRADED) ||
                    (selfGranted && selfHealth != ShellRunner.Health.DEGRADED),
                selected = selected,
                capturing = capturing,
                preparing = preparing,
                onOpenShizuku = ::openShizuku,
                onInstallShizuku = ::installShizuku,
                onRequestPermission = {
                    ShizukuHelper.requestPermission(context) { ok ->
                        granted = ok
                        Toast.makeText(
                            context,
                            if (ok) "授权成功，可以开始捕获" else "授权被拒绝，读不到日志",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                onStart = onStart,
                onStop = onStop,
                onOpenLogs = onOpenLogs
            )
        }
    ) { innerPadding ->
        HomeContent(
            innerPadding = innerPadding,
            alive = alive,
            installed = installed,
            ready = ready,
            granted = granted,
            needManual = needManual,
            backend = backend,
            selfGranted = selfGranted,
            selfHealth = selfHealth,
            selected = selected,
            lastCrash = lastCrash,
            state = state,
            capturing = capturing,
            saveToFile = saveToFile,
            highlightCrash = highlightCrash,
            globalMode = globalMode,
            onSaveToFileChange = { saveToFile = it; prefs.saveToFile = it },
            onHighlightCrashChange = { highlightCrash = it; prefs.highlightCrash = it },
            onGlobalModeChange = { globalMode = it; prefs.globalMode = it },
            onPickApp = onPickApp,
            onOpenSettings = onOpenSettings,
            onOpenTools = onOpenTools,
            onSwitchForeground = onSwitchForeground,
            onClearCrash = { prefs.lastCrash = ""; lastCrash = "" }
        )
    }
}
/* ---------------- 内容区 ---------------- */

@Composable
private fun HomeContent(
    innerPadding: androidx.compose.foundation.layout.PaddingValues,
    alive: Boolean,
    installed: Boolean,
    ready: Boolean,
    granted: Boolean,
    needManual: Boolean,
    backend: ShellRunner.Backend,
    selfGranted: Boolean,
    selfHealth: ShellRunner.Health,
    selected: AppRepository.AppItem?,
    lastCrash: String,
    state: CaptureController.State,
    capturing: Boolean,
    saveToFile: Boolean,
    highlightCrash: Boolean,
    globalMode: Boolean,
    onSaveToFileChange: (Boolean) -> Unit,
    onHighlightCrashChange: (Boolean) -> Unit,
    onGlobalModeChange: (Boolean) -> Unit,
    onPickApp: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTools: () -> Unit,
    onSwitchForeground: (String) -> Unit,
    onClearCrash: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current
    // AI 通过 MCP 动手时的实时看板：现在在干什么、动了谁、刚才干过什么
    val aiNow by AiActivity.now.collectAsState()
    val aiRecent by AiActivity.recent.collectAsState()
    var aiFollow by remember { mutableStateOf(AiActivity.follow) }
    val aiTargetPkg by AiActivity.targetPkg.collectAsState()
    val aiTargetAt by AiActivity.targetAt.collectAsState()
    // 只认「15 分钟内 AI 碰过的应用」：昨天的目标不该今天还挂在卡片上
    val aiFocusPkg = if (aiTargetPkg.isNotBlank() &&
        System.currentTimeMillis() - aiTargetAt < 15 * 60_000L
    ) aiTargetPkg else ""
    val aiFocused by produceState<AppRepository.AppItem?>(null, aiFocusPkg) {
        value = if (aiFocusPkg.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching { AppRepository.resolve(context, aiFocusPkg) }.getOrNull()
        }
    }
    val aiPkgLabel = aiFocused?.label ?: aiFocusPkg

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            // 吸底栏是浮在内容上的，留出对应高度，滚到底时不至于被挡住
            .padding(bottom = if (capturing) 164.dp else 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(Modifier.height(4.dp))

        // ── 1. Shizuku 状态 ─────────────────────────────────────
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(
                        icon = if (granted) Icons.Rounded.CheckCircle else Icons.Rounded.Terminal,
                        tint = if (granted) palette.info else colors.primary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            // 这里写的是「当前通道」而不是「Shizuku 服务」：
                            // 授过自授权的人看到自己的通道被写成 Shizuku，会以为识别错了。
                            "当前通道 · " + when (backend) {
                                ShellRunner.Backend.ROOT -> "root"
                                ShellRunner.Backend.SHIZUKU -> "Shizuku"
                                ShellRunner.Backend.SELF_GRANT -> "自授权"
                                ShellRunner.Backend.NONE -> "未就绪"
                            },
                            style = AppType.titleMedium,
                            color = colors.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = when (backend) {
                                ShellRunner.Backend.ROOT -> "su 可用，直接以 root 读，连弹窗都不会有"
                                ShellRunner.Backend.SHIZUKU ->
                                    if (granted) "就绪，shell 身份可用" else "已连上，还没拿到 shell 身份"
                                ShellRunner.Backend.SELF_GRANT ->
                                    if (selfHealth == ShellRunner.Health.DEGRADED)
                                        "权限位记着 granted，但真读一次被系统挡住了——现在采不到日志"
                                    else "READ_LOGS 已授给本包，本进程直接读，不需要 Shizuku 常驻"
                                ShellRunner.Backend.NONE -> when {
                                    !installed -> "没装 Shizuku。装一个并用无线调试启动服务，才读得到别的应用日志"
                                    !alive -> "Shizuku 已装，但服务没在运行"
                                    else -> "已连上，还没拿到 shell 身份"
                                }
                            },
                            style = AppType.bodySmall,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusChip(
                        label = when (backend) {
                            ShellRunner.Backend.ROOT -> "已就绪"
                            ShellRunner.Backend.SELF_GRANT ->
                                if (selfHealth == ShellRunner.Health.DEGRADED) "读不到" else "已就绪"
                            ShellRunner.Backend.SHIZUKU -> if (granted) "已就绪" else "未授权"
                            ShellRunner.Backend.NONE -> if (!installed) "未安装" else if (!alive) "未启动" else "未授权"
                        },
                        color = when (backend) {
                            ShellRunner.Backend.ROOT -> palette.info
                            ShellRunner.Backend.SELF_GRANT ->
                                if (selfHealth == ShellRunner.Health.DEGRADED) palette.error else palette.info
                            ShellRunner.Backend.SHIZUKU -> if (granted) palette.info else palette.error
                            ShellRunner.Backend.NONE -> palette.error
                        }
                    )
                }

                // 自授权单独说一句。两条通道的关系不讲清，用户就会觉得「授权了却没生效」：
                // Shizuku 在跑时优先用 shell 身份，因为 Android 13 起自授权每会话仍要过一次系统弹窗。
                HorizontalDivider(color = colors.dividerLine)
                Text(
                    text = when {
                        backend == ShellRunner.Backend.SELF_GRANT ->
                            "READ_LOGS 已授给本包，日志由本进程直接读。Shizuku 在不在跑都不影响这次采集"
                        selfGranted && backend == ShellRunner.Backend.SHIZUKU ->
                            "READ_LOGS 也已授予，但 Shizuku 在跑时优先走它——" +
                                "Android 13 起自授权每会话仍要过一次系统弹窗，shell 身份不弹"
                        selfGranted -> "READ_LOGS 已授予，当前走的通道用不上它"
                        else -> "READ_LOGS 还没授予：Shizuku 一停就抓不了。点下面的按钮授一次就不用常开 Shizuku"
                    },
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = if (selfGranted) colors.onSurfaceSecondary else palette.warn
                )

                // 只有「拒绝且不再询问」这一种情况需要额外解释，其余靠底部主按钮就够
                if (needManual) {
                    Text(
                        "你之前拒绝过授权并勾选了「不再询问」，系统不会再弹窗。" +
                            "请到 Shizuku 应用里找到 LogLens 手动勾选授权。",
                        color = palette.warn,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }

        // ── 1.5 AI 正在操作（MCP 看板）─────────────────────────
        // 原来 MCP 是个纯后台口子：AI 在那边换应用、开采集、搜日志，这页一动不动，
        // 用户只看到一个「空闲」和一个不是 AI 选的那个应用。这张卡就是「看得见」：
        // 进行中给工具名、目标应用、参数、已跑几秒；空闲时给最近几步和「全部记录」。
        if (aiNow != null || aiRecent.isNotEmpty()) {
            val pulse = rememberInfiniteTransition(label = "ai")
            val dotAlpha by pulse.animateFloat(
                initialValue = 1f,
                targetValue = 0.22f,
                animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
                label = "dot"
            )
            // 进行中时给一个活的计时器：「卡住没卡住」看秒数最直观
            val liveSec by produceState(0L, aiNow) {
                value = 0L
                while (aiNow != null) {
                    value = (System.currentTimeMillis() - (aiNow?.at ?: System.currentTimeMillis())) / 1000
                    kotlinx.coroutines.delay(500)
                }
            }
            var showAll by remember { mutableStateOf(false) }
            val aiColor = LocalLogPalette.current
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (aiNow != null) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .alpha(dotAlpha)
                                    .background(aiColor.info, CircleShape)
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = aiNow?.let { "AI 正在操作 · " + AiActivity.titleOf(it.tool) }
                                ?: "AI 最近的操作",
                            style = AppType.titleMedium,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (aiNow != null) {
                            Text(
                                text = "运行中 ${liveSec}s",
                                style = AppType.labelSmall,
                                color = aiColor.info
                            )
                        }
                    }

                    val focus = aiNow ?: aiRecent.firstOrNull()
                    if (focus != null) {
                        // 目标应用 + 它到底在干什么
                        Text(
                            text = (aiPkgLabel.ifBlank { focus.pkg.ifBlank { "未指定应用（用当前采集目标）" } }) +
                                "  ·  " + (aiNow?.text ?: focus.text),
                            style = AppType.bodySmall,
                            color = colors.onSurface
                        )
                        if (focus.args.isNotBlank() && focus.args != "无参数") {
                            Text(
                                text = "参数：" + focus.args,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    if (aiNow == null) {
                        // 最近几步：时间 · 干了什么 · 耗时
                        aiRecent.take(4).forEach { step ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = hhmmOf(step.at),
                                    style = AppType.labelSmall,
                                    color = colors.onSurfaceSecondary,
                                    fontFamily = FontFamily.Monospace
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = AiActivity.titleOf(step.tool) +
                                        (if (step.pkg.isNotBlank()) " · " + step.pkg.substringAfterLast('.') else ""),
                                    style = AppType.labelSmall,
                                    color = if (step.failed) aiColor.warn else colors.onSurface,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1
                                )
                                if (step.costMs > 0) {
                                    Text(
                                        text = step.costMs.toString() + " ms",
                                        style = AppType.labelSmall,
                                        color = colors.onSurfaceSecondary
                                    )
                                }
                            }
                            Text(
                                text = step.text,
                                style = AppType.labelSmall,
                                color = if (step.failed) aiColor.warn else colors.onSurfaceSecondary,
                                maxLines = 2
                            )
                        }
                        if (aiRecent.size > 1) {
                            TextButton(onClick = { showAll = true }) { Text("全部 ${aiRecent.size} 条") }
                        }
                    }

                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "AI 操作时自动跳页",
                        subtitle = "打开后 AI 换应用 / 搜日志 / 看诊断会自动切过去；关着也能在这张卡上看到每一步",
                        checked = aiFollow,
                        onCheckedChange = {
                            aiFollow = it
                            AiActivity.follow = it
                            context.getSharedPreferences("shizuku_logger", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("ai_follow", it).apply()
                        }
                    )
                    if (aiRecent.isNotEmpty()) {
                        TextButton(onClick = { AiActivity.clear() }) { Text("清空记录") }
                    }
                }
            }

            if (showAll) {
                AiActivityDialog(steps = aiRecent, onClose = { showAll = false })
            }
        }

        // ── 2. 目标应用 ────────────────────────────────────────
        // 这张卡显示的是「现在到底在跟哪个应用打交道」，优先级不能含糊：
        //   1) 正在采集的目标（AI 或人开的都算，采集对象就是它）
        //   2) AI 正在 / 最近 15 分钟处理过的应用
        //   3) 你自己手动选的
        // 原来只认第 3 个，于是下面 AI 面板写着「在操作 X」、上面头像还是京东，自相矛盾。
        val liveTarget = (state as? CaptureController.State.Capturing)?.target
        val focusPkg = aiFocusPkg
        val showPkg = liveTarget?.packageName?.takeIf { it.isNotBlank() }
            ?: focusPkg.takeIf { it.isNotBlank() }
            ?: selected?.packageName.orEmpty()
        val showLabel = when {
            liveTarget != null -> liveTarget.label
            focusPkg.isNotBlank() -> aiFocused?.label ?: focusPkg
            else -> selected?.label.orEmpty()
        }
        val showUid = when {
            liveTarget != null -> liveTarget.uid
            focusPkg.isNotBlank() -> aiFocused?.uid ?: -1
            else -> selected?.uid ?: -1
        }
        val fromAi = liveTarget == null && focusPkg.isNotBlank() && showPkg.isNotBlank()
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .alpha(if (ready) 1f else 0.55f)
                .clickable(enabled = ready && !capturing) { onPickApp() },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showPkg.isNotBlank()) {
                    AppIcon(showPkg, size = 44, corner = 12)
                } else {
                    IconBadge(Icons.Rounded.BugReport, colors.onSurfaceSecondary)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = showLabel.ifBlank { "选择应用" },
                            style = AppType.titleMedium,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f, fill = false),
                            maxLines = 1
                        )
                        if (fromAi) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (aiNow != null) "AI 在用" else "AI 用过",
                                style = AppType.labelSmall,
                                color = palette.info
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    if (showPkg.isBlank()) {
                        Text(
                            text = when {
                                ready -> "按 uid 过滤，覆盖该应用的全部进程"
                                selfHealth == ShellRunner.Health.DEGRADED -> "权限位在但读不到日志，先去设置页修通道"
                                else -> "先完成授权再选"
                            },
                            style = AppType.bodySmall,
                            color = colors.onSurfaceSecondary,
                            maxLines = 1
                        )
                    } else {
                        Text(
                            text = showPkg,
                            style = AppType.bodySmall,
                            color = colors.onSurfaceSecondary,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1
                        )
                        Spacer(Modifier.height(1.dp))
                        Text(
                            text = if (showUid > 0) "uid $showUid · 按 uid 过滤全部进程" else "按包名过滤全部进程",
                            style = AppType.labelSmall,
                            color = colors.onSurfaceSecondary,
                            maxLines = 1
                        )
                        val manual = selected
                        if (fromAi && manual != null && manual.packageName != showPkg) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "AI 正在处理这个应用 · 你手动选的是 " + manual.label,
                                style = AppType.labelSmall,
                                color = palette.info,
                                maxLines = 1
                            )
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = colors.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // ── 2.5 前台应用跟随 ──────────────────────────────────
        // 只做「提示 + 一键切」，不自动抢：正在看日志时被切走比不切更烦
        var fgPkg by remember { mutableStateOf<String?>(null) }
        var fgAccess by remember { mutableStateOf(Foreground.hasAccess(context)) }
        LaunchedEffect(Unit) {
            while (true) {
                fgAccess = Foreground.hasAccess(context)
                fgPkg = runCatching { Foreground.current(context) }.getOrNull()
                kotlinx.coroutines.delay(4000)
            }
        }
        if (!fgAccess) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { Foreground.openSettings(context) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "开启「使用情况访问」后，能一键切到你正在用的应用",
                    style = AppType.labelSmall,
                    color = colors.onSurfaceSecondary,
                    modifier = Modifier.weight(1f)
                )
                Text("去开启", style = AppType.labelSmall, color = palette.info)
            }
        } else {
            val fg = fgPkg?.takeIf { it.isNotBlank() && it != selected?.packageName }
                ?.let { p -> runCatching { AppRepository.resolve(context, p) }.getOrNull() }
            if (fg != null && !capturing) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = colors.surface)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIcon(fg.packageName, size = 26, corner = 8)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "你正在用 ${fg.label}",
                                style = AppType.labelLarge,
                                color = colors.onSurface,
                                maxLines = 1
                            )
                            Text(
                                text = fg.packageName,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1
                            )
                        }
                        TextButton(onClick = { onSwitchForeground(fg.packageName) }) {
                            Text("切到它")
                        }
                    }
                }
            }
        }

        // ── 3. 常用采集设置 ────────────────────────────────────
        Card(
            modifier = Modifier.fillMaxWidth(), // 这一卡里含设置入口，不再按通道状态变灰
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                SectionHeader(if (capturing) "采集设置" else "常用设置")
                if (capturing) {
                    Text(
                        "采集中只读：要改这几项，得先停止捕获再重开，改动才会带上。",
                        color = palette.warn,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    HorizontalDivider(color = colors.dividerLine)
                } else {
                    SettingRow(
                        title = "日志落盘",
                        subtitle = "持续追加到本地 .log，中途断开也不丢",
                        checked = saveToFile,
                        onCheckedChange = onSaveToFileChange
                    )
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "崩溃行高亮",
                        subtitle = "FATAL、ANR、信号崩溃标红",
                        checked = highlightCrash,
                        onCheckedChange = onHighlightCrashChange
                    )
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "全量模式",
                        subtitle = "整机镜像，用来区分系统层还是应用层问题",
                        checked = globalMode,
                        onCheckedChange = onGlobalModeChange
                    )
                    HorizontalDivider(color = colors.dividerLine)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        // 这里是唯一能修通道的入口，不跟 ready 绑定——
                        // 读不到日志时正好最需要进这一页，灰掉等于把人关在门外
                        .clickable(enabled = !capturing) { onOpenSettings() }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "更多设置",
                        style = AppType.bodyMedium,
                        color = colors.onSurface
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "日志显示 · 落盘轮转 · 关于",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1
                    )
                    Icon(
                        Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = colors.onSurfaceSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        // ── 4. 工具箱（诊断 / 取证） ───────────────────────────
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .clickable { onOpenTools() },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconBadge(Icons.Rounded.BugReport, palette.info)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "工具箱",
                        style = AppType.titleMedium,
                        color = colors.onSurface
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "深度诊断（应用档案 / 137 时间轴 / binder 聚类）、取证包",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        maxLines = 2
                    )
                }
                Spacer(Modifier.width(8.dp))
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = colors.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // ── 5. 上次闪退（有才显示） ────────────────────────────
        if (lastCrash.isNotBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.errorContainer)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "上次闪退堆栈",
                            style = AppType.titleSmall,
                            color = colors.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("crash", lastCrash))
                            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                        }) {
                            Text("复制", style = AppType.labelMedium)
                        }
                        TextButton(onClick = onClearCrash) {
                            Text("清除", style = AppType.labelMedium)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = lastCrash,
                        style = AppType.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onErrorContainer,
                        maxLines = 8
                    )
                }
            }
        }

        // ── 6. 启动失败 ────────────────────────────────────────
        if (state is CaptureController.State.Failed) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.errorContainer)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "启动失败",
                        style = AppType.titleSmall,
                        color = colors.onErrorContainer
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        state.message,
                        style = AppType.bodySmall,
                        color = colors.onErrorContainer
                    )
                }
            }
        }

        Text(
            text = "Shizuku 重启后要重新激活 · 采集期间通知会常驻",
            style = AppType.labelSmall,
            color = colors.onSurfaceSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 12.dp)
        )
    }
}

/* ---------------- 底部主操作栏 ---------------- */

/**
 * 一个状态永远对应一个主按钮，常驻拇指区。
 * 采集中把「停止捕获」放在主按钮上面：破坏性操作够得着，但需要多伸一点。
 */
@Composable
private fun HomeActionBar(
    alive: Boolean,
    granted: Boolean,
    installed: Boolean,
    needManualGrant: Boolean,
    /** 本机通道（root / 自授权 READ_LOGS）就绪：这时 Shizuku 死不死都能抓 */
    localReady: Boolean,
    selected: AppRepository.AppItem?,
    capturing: Boolean,
    preparing: Boolean,
    onOpenShizuku: () -> Unit,
    onInstallShizuku: () -> Unit,
    onRequestPermission: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current

    Surface(color = colors.background) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // 开始块复用到两处：本机通道就绪时、以及所有门槛都过了之后
            val startBlock: @Composable () -> Unit = {
                Column {
                    if (selected == null) {
                        Text(
                            "先选一个目标应用",
                            style = AppType.bodySmall,
                            color = colors.onSurfaceSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 6.dp)
                        )
                    }
                    Button(
                        onClick = onStart,
                        enabled = selected != null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("开始捕获")
                    }
                }
            }

            when {
                // 正在跑 / 正在起，比任何通道门槛都靠前：
                // 之前这两个分支排在最末，Shizuku 一掉线，明明在抓的页面会变成「打开 Shizuku」
                capturing -> {
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, palette.error.copy(alpha = 0.55f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.error)
                    ) {
                        Text("停止捕获")
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = onOpenLogs,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Terminal, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("查看实时日志")
                    }
                }

                preparing -> Button(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("正在启动…")
                }

                // 自授权 READ_LOGS 或 root 已经能用时，Shizuku 只是可选项，
                // 不该再占着主操作位把人拦住——这正是「授权了却不让抓」的根子
                localReady -> startBlock()

                !installed -> Button(
                    onClick = onInstallShizuku,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("安装 Shizuku（去下载页）")
                }

                !alive -> Button(
                    onClick = onOpenShizuku,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("打开 Shizuku，用无线调试启动服务")
                }

                !granted && needManualGrant -> Button(
                    onClick = onOpenShizuku,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("去 Shizuku 授权")
                }

                !granted -> Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("请求授权")
                }

                else -> startBlock()
            }
        }
    }
}


/**
 * 「全部 N 条」：把看板上最近的操作摊开。
 * 卡片上只放得下 4 行和一句话结果，真正要追「AI 到底干了什么」得看这个列表：
 * 时间 / 工具 / 应用 / 参数 / 耗时 / 结果，全都在。
 */
@Composable
private fun AiActivityDialog(steps: List<AiActivity.Step>, onClose: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = colors.surfaceVariant,
        title = { Text("AI 操作记录（" + steps.size + " 条）", style = AppType.titleSmall) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                steps.forEach { step ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = hhmmOf(step.at),
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                fontFamily = FontFamily.Monospace
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = AiActivity.titleOf(step.tool),
                                style = AppType.labelSmall,
                                color = if (step.failed) palette.warn else colors.onSurface
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = step.tool,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                                maxLines = 1
                            )
                            if (step.costMs > 0) {
                                Text(
                                    text = step.costMs.toString() + " ms",
                                    style = AppType.labelSmall,
                                    color = colors.onSurfaceSecondary
                                )
                            }
                        }
                        if (step.pkg.isNotBlank()) {
                            Text(
                                text = step.pkg,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        if (step.args.isNotBlank() && step.args != "无参数") {
                            Text(
                                text = "参数：" + step.args,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary
                            )
                        }
                        Text(
                            text = step.text,
                            style = AppType.labelSmall,
                            color = if (step.failed) palette.warn else colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("关闭") }
        },
        dismissButton = {
            TextButton(onClick = {
                val text = steps.joinToString("\n") { step ->
                    hhmmOf(step.at) + "  " + step.tool + (if (step.pkg.isNotBlank()) "  " + step.pkg else "") +
                        "\n  " + step.args + "\n  " + step.text + "  (" + step.costMs + " ms)"
                }
                runCatching {
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("AI 操作记录", text))
                }
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }) { Text("复制全部") }
        }
    )
}

/** AI 看板用的时间戳：只到分钟，别把这一行撑满 */
private fun hhmmOf(at: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))