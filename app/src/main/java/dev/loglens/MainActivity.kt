package dev.loglens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import dev.loglens.capture.CaptureController
import dev.loglens.data.AppRepository
import dev.loglens.data.LogBuffer
import dev.loglens.data.Prefs
import dev.loglens.mcp.McpConfig
import dev.loglens.mcp.McpServer
import dev.loglens.service.CaptureService
import dev.loglens.service.McpService
import dev.loglens.shizuku.ShellRunner
import dev.loglens.shizuku.ShizukuHelper
import dev.loglens.mcp.AiActivity
import dev.loglens.ui.AppPickerScreen
import dev.loglens.ui.DiagScreen
import dev.loglens.ui.FeedbackScreen
import dev.loglens.ui.ForensicsScreen
import dev.loglens.ui.HomeScreen
import dev.loglens.ui.LogScreen
import dev.loglens.ui.McpScreen
import dev.loglens.ui.NetScreen
import dev.loglens.ui.ResourceScreen
import dev.loglens.ui.SettingsScreen
import dev.loglens.ui.ToolsScreen
import dev.loglens.ui.theme.LogLensTheme

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private var launchApp: LogApp? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        launchApp = application as LogApp
        ensureNotificationPermission()

        setContent {
            LogLensTheme {
                AppRoot(launchApp ?: (application as LogApp))
            }
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }
}

private enum class Screen { Home, Picker, Logs, Diag, Forensic, Settings, Tools, Net, Resources, Feedback, Mcp }

@Composable
private fun AppRoot(host: LogApp) {
    val context = LocalContext.current
    val prefs: Prefs = remember { host.prefs }
    val state by CaptureController.state.collectAsState()

    var screen by remember { mutableStateOf(Screen.Home) }
    var selected by remember {
        mutableStateOf(AppRepository.resolve(context, prefs.lastPackage))
    }
    var pendingStart by remember { mutableStateOf(false) }
    // MCP 页有两个入口（设置页、工具箱），返回时要回到来的那一处，
    // 否则从设置点进去、按返回却掉到工具箱，等于白跑一趟
    var mcpReturn by remember { mutableStateOf(Screen.Tools) }

    // 预录开关在冷启动路径上真正生效：之前只有进设置页拨开关才会拉起，
    // 重启后开关亮着却没有任何预录在跑（ADR 里那条已知缺陷）。
    LaunchedEffect(Unit) {
        val target = selected
        // 通道只看 Shizuku 是不对的：只有自授权 / root 的机器上，预录开关亮着却永远不启动。
        // 这里改成问 backend()——它就是采集真正会走的那条路（root → Shizuku → 自授权）。
        // backend() 里可能要起 su / logcat 探针，放在主线程会把首帧冻住
        val canCapture = withContext(Dispatchers.IO) {
            runCatching { ShellRunner.backend() != ShellRunner.Backend.NONE }.getOrDefault(false)
        }
        if (prefs.preRecord && target != null &&
            CaptureController.state.value is CaptureController.State.Idle &&
            canCapture
        ) {
            CaptureController.startPassive(target)
        }

        // AI 接入开关也该是「开一次就一直有效」。原来只有进 AI 接入页拨开关才会拉起服务，
        // 重启 App 后开关看着是开的，端口却没人在听——和预录那条是同一个毛病。
        val appCtx = context.applicationContext
        val mcpOn = runCatching { McpConfig(appCtx).enabled }.getOrDefault(false)
        if (mcpOn) {
            McpService.start(appCtx)
            // 前台服务在某些 ROM 上会被直接拦掉（实测过：连异常都不留）。
            // 给它 2.5 秒，还没进监听就在本进程里补一个，至少当下是能连的。
            withContext(Dispatchers.IO) {
                var waited = 0
                while (waited < 2_500 && !McpServer.isRunning) {
                    delay(500L)
                    waited += 500
                }
                if (!McpServer.isRunning) {
                    val c = McpConfig(appCtx)
                    runCatching {
                        McpServer.start(appCtx, c.port, c.lanReachable, c.token)
                    }
                }
            }
        }
    }

    // 点击开始后，等引擎真正跑起来再进日志页，失败则留在首页看原因
    LaunchedEffect(state, pendingStart) {
        if (!pendingStart) return@LaunchedEffect
        when (state) {
            is CaptureController.State.Capturing -> {
                pendingStart = false
                screen = Screen.Logs
            }

            is CaptureController.State.Failed -> {
                pendingStart = false
                CaptureService.stop(context)
            }

            else -> Unit
        }
    }

    // 采集目标一变（包括 AI 通过 MCP 换的应用），首页那张「目标应用」卡片跟着换。
    // 原来它只认启动时 resolve 出来的 selected：AI 换了应用，卡片还停在老应用上，
    // 看上去就是「不管 AI 选什么，主页永远是同一个」。
    LaunchedEffect(state) {
        val s = state
        if (s is CaptureController.State.Capturing) {
            val pkg = s.target.packageName
            if (selected?.packageName != pkg) {
                selected = withContext(Dispatchers.IO) { AppRepository.resolve(context, pkg) }
            }
        }
    }

    // AI 通过 MCP 动了手，就把人带到对应的页面去——「AI 在干什么」得让人看得见。
    // 只在 AI 真操作时跳，用户自己点来点去不受影响。
    LaunchedEffect(Unit) {
        AiActivity.nav.collect { where ->
            when (where) {
                AiActivity.Where.Logs -> screen = Screen.Logs
                AiActivity.Where.Diag -> {
                    // 诊断页的包名是「采集目标 > 当前选择 > 上次选择」，AI 换过应用就得先把选择跟上，
                    // 否则跳过去看到的是上一个应用，比不跳更让人糊涂
                    val pkg = prefs.lastPackage
                    if (pkg.isNotBlank()) {
                        val app = withContext(Dispatchers.IO) { AppRepository.resolve(context, pkg) }
                        if (app != null) selected = app
                    }
                    screen = Screen.Diag
                }
                else -> Unit
            }
        }
    }

    // 二级页返回：从诊断/取证回来落回工具箱，其余一律回首页
    BackHandler(enabled = screen != Screen.Home) {
        screen = when (screen) {
            Screen.Diag, Screen.Forensic, Screen.Net, Screen.Resources, Screen.Feedback -> Screen.Tools
            Screen.Mcp -> mcpReturn
            else -> Screen.Home
        }
    }

    when (screen) {
        Screen.Home -> HomeScreen(
            prefs = prefs,
            selected = selected,
            state = state,
            onPickApp = { screen = Screen.Picker },
            onStart = {
                selected?.let { app ->
                    // 先置会话状态、后拉前台服务：反序会让服务主线程在 state 还是 Idle 时抢跑，
                    // 收摊返回却没 startForeground，5 秒后被系统以
                    // ForegroundServiceDidNotStartInTimeException 杀掉（与 MCP 侧同一处坑）。
                    CaptureController.start(
                        app = app,
                        saveToFile = prefs.saveToFile,
                        includeEvents = prefs.includeEvents,
                        globalMode = prefs.globalMode,
                        buffers = LogBuffer.parse(prefs.buffers)
                    )
                    if (CaptureController.state.value !is CaptureController.State.Failed) {
                        CaptureService.start(context)
                    }
                    pendingStart = true
                }
            },
            onStop = {
                CaptureController.stop()
                CaptureService.stop(context)
                // 服务那边只要有一环没走到，通知就会留成「残岛」，这里先兜底撤一次
                CaptureService.cancelSticky(context)
            },
            onOpenLogs = { screen = Screen.Logs },
            onOpenSettings = { screen = Screen.Settings },
            onOpenTools = {
                if (selected == null && prefs.lastPackage.isNotBlank()) {
                    selected = AppRepository.resolve(context, prefs.lastPackage)
                }
                screen = Screen.Tools
            },
            onSwitchForeground = { pkg ->
                runCatching { AppRepository.resolve(context, pkg) }.getOrNull()?.let { app ->
                    selected = app
                    AiActivity.clearTarget()
                    prefs.lastPackage = app.packageName
                    prefs.lastLabel = app.label
                }
            }
        )

        Screen.Picker -> AppPickerScreen(
            current = selected?.packageName ?: "",
            onBack = { screen = Screen.Home },
            onSelect = { app ->
                selected = app
                prefs.lastPackage = app.packageName
                prefs.lastLabel = app.label
                // 人自己选的，优先级最高：AI 那个目标作废
                AiActivity.clearTarget()
                screen = Screen.Home
            }
        )

        Screen.Settings -> SettingsScreen(
            prefs = prefs,
            selected = selected,
            onOpenMcp = {
                mcpReturn = Screen.Settings
                screen = Screen.Mcp
            },
            onBack = { screen = Screen.Home }
        )

        Screen.Tools -> ToolsScreen(
            prefs = prefs,
            selected = selected,
            onOpenDiag = {
                if (selected == null && prefs.lastPackage.isNotBlank()) {
                    selected = AppRepository.resolve(context, prefs.lastPackage)
                }
                screen = Screen.Diag
            },
            onOpenForensics = {
                if (selected == null && prefs.lastPackage.isNotBlank()) {
                    selected = AppRepository.resolve(context, prefs.lastPackage)
                }
                screen = Screen.Forensic
            },
            onOpenNet = {
                if (selected == null && prefs.lastPackage.isNotBlank()) {
                    selected = AppRepository.resolve(context, prefs.lastPackage)
                }
                screen = Screen.Net
            },
            onOpenResources = {
                if (selected == null && prefs.lastPackage.isNotBlank()) {
                    selected = AppRepository.resolve(context, prefs.lastPackage)
                }
                screen = Screen.Resources
            },
            onOpenMcp = {
                mcpReturn = Screen.Tools
                screen = Screen.Mcp
            },
            onOpenFeedback = { screen = Screen.Feedback },
            onBack = { screen = Screen.Home }
        )

        Screen.Mcp -> McpScreen(onBack = { screen = mcpReturn })

        Screen.Resources -> ResourceScreen(
            prefs = prefs,
            selected = selected,
            onBack = { screen = Screen.Tools }
        )
        Screen.Net -> NetScreen(
            selected = selected ?: prefs.lastPackage.takeIf { it.isNotBlank() }
                ?.let { AppRepository.resolve(context, it) },
            onBack = { screen = Screen.Tools }
        )

        Screen.Feedback -> FeedbackScreen(
            prefs = prefs,
            state = state,
            onBack = { screen = Screen.Tools }
        )

        Screen.Logs -> {
            val label = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.label
                is CaptureController.State.Preparing -> s.label
                else -> prefs.lastLabel
            }
            val pkg = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.packageName
                else -> prefs.lastPackage
            }
            LogScreen(
                prefs = prefs,
                targetLabel = label,
                targetPkg = pkg,
                state = state,
                onBack = {
                    screen = Screen.Home
                }
            )
        }

        Screen.Diag -> {
            val label = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.label
                is CaptureController.State.Preparing -> s.label
                else -> selected?.label ?: prefs.lastLabel
            }
            val pkg = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.packageName
                else -> selected?.packageName ?: prefs.lastPackage
            }
            DiagScreen(
                prefs = prefs,
                pkg = pkg,
                label = label.ifBlank { "未选择应用" },
                onBack = { screen = Screen.Tools }
            )
        }

        Screen.Forensic -> {
            val label = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.label
                is CaptureController.State.Preparing -> s.label
                else -> selected?.label ?: prefs.lastLabel
            }
            val pkg = when (val s = state) {
                is CaptureController.State.Capturing -> s.target.packageName
                else -> selected?.packageName ?: prefs.lastPackage
            }
            ForensicsScreen(
                prefs = prefs,
                pkg = pkg,
                label = label.ifBlank { "未选择应用" },
                onBack = { screen = Screen.Tools }
            )
        }
    }
}
