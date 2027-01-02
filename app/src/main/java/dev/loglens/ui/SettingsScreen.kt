package dev.loglens.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import dev.loglens.ui.mx.AlertDialog
import dev.loglens.ui.mx.OutlinedButton
import dev.loglens.ui.mx.TextButton
import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.theme.MiuixTheme
import dev.loglens.ui.theme.AppType
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.capture.CaptureController
import dev.loglens.data.AiConfig
import dev.loglens.data.AppRepository
import dev.loglens.data.AppGraph
import dev.loglens.data.Prefs
import dev.loglens.data.UiPresence
import dev.loglens.data.Symbolizer
import dev.loglens.shizuku.ShellRunner
import kotlinx.coroutines.launch
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.HorizontalDivider
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import dev.loglens.ui.theme.LocalLogPalette

/**
 * 设置页（应用唯一的一个设置入口）。
 *
 * 分五组：采集行为 → 日志显示 → 存储与落盘 → AI 分析 → 关于。
 * 首页只留三个高频采集开关，其余全部归到这里，日志页不再散落显示类开关。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    prefs: Prefs,
    selected: AppRepository.AppItem?,
    onOpenMcp: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current

    var includeEvents by remember { mutableStateOf(prefs.includeEvents) }
    var globalMode by remember { mutableStateOf(prefs.globalMode) }
    var highlightCrash by remember { mutableStateOf(prefs.highlightCrash) }
    // 预录开关显示运行时真实状态，不是偏好值：偏好开着但没在跑就是假开
    val preRecord by CaptureController.passiveState.collectAsState()
    val capturing = CaptureController.state.collectAsState()

    var compactRows by remember { mutableStateOf(prefs.compactRows) }
    var showTime by remember { mutableStateOf(prefs.showTime) }
    var showPid by remember { mutableStateOf(prefs.showPid) }
    var collapseStacks by remember { mutableStateOf(prefs.collapseStacks) }
    var showMinimap by remember { mutableStateOf(prefs.showMinimap) }
    var keepScreenOn by remember { mutableStateOf(prefs.keepScreenOn) }
    var fontSize by remember { mutableStateOf(prefs.fontSize) }
    var maxRows by remember { mutableStateOf(prefs.maxRows) }

    var saveToFile by remember { mutableStateOf(prefs.saveToFile) }
    var crashNotify by remember { mutableStateOf(prefs.crashNotify) }
    var powerSaveQuiet by remember { mutableStateOf(prefs.powerSaveQuiet) }
    var logFileMaxMb by remember { mutableStateOf(prefs.logFileMaxMb) }
    var logFileKeep by remember { mutableStateOf(prefs.logFileKeep) }
    var showPrivacy by remember { mutableStateOf(false) }

    // AI 是 BYOK：Key 和端点都在这儿配。设置页必须给稳定入口，
    // 不能只藏在日志页的多选栏里——用户没抓到崩溃之前根本碰不到。
    var aiSettingsOpen by remember { mutableStateOf(false) }
    // AiConfig 每次 get 都现读 SharedPreferences，重组本身不会察觉变化，
    // 弹窗保存后靠这个计数强制重算一次状态文案。
    var aiVersion by remember { mutableStateOf(0) }
    val aiCfg = remember { AiConfig(context) }

    // 版本号要查 PackageManager，别在组合里同步做
    var versionName by remember { mutableStateOf("—") }
    LaunchedEffect(Unit) {
        versionName = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: "—"
        }
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "设置",
                        style = AppType.titleLarge,
                        color = colors.onSurface
                    )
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
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(4.dp))

            // ── 1. 采集行为 ──────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    SectionHeader("采集行为")
                    SettingRow(
                        title = "读 events 缓冲",
                        subtitle = "含 ActivityManager 的启动与 ANR 事件",
                        checked = includeEvents
                    ) {
                        includeEvents = it
                        prefs.includeEvents = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "全量模式（不按应用过滤）",
                        subtitle = "main + system + crash + events 整机镜像，量大，别久开",
                        checked = globalMode
                    ) {
                        globalMode = it
                        prefs.globalMode = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "崩溃行高亮",
                        subtitle = "FATAL、ANR、信号崩溃标红",
                        checked = highlightCrash
                    ) {
                        highlightCrash = it
                        prefs.highlightCrash = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        // 原来写的是「（不落盘）」，但抓崩溃那一刻其实会写 crash/crash_时间.log
                        //（见 CaptureSession.writeCrashSnapshot，最多留 5 份），说法是半真的。
                        title = "崩溃前预录（平时不落盘，崩溃落快照）",
                        subtitle = "平时日志只在内存里滚动保留最近 200 行，不写日志文件；抓到崩溃时落一份 crash/ 快照，事后才看得到",
                        checked = preRecord
                    ) { on ->
                        val running = capturing.value is CaptureController.State.Capturing
                        if (on && running && !preRecord) {
                            // 正式采集占着唯一的会话，预录没有独立通路，别让开关假装打开
                            Toast.makeText(
                                context,
                                "正式采集中，预录不生效；停止采集后再开",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else if (on && selected == null && prefs.lastPackage.isBlank() && !running) {
                            Toast.makeText(context, "先选一个目标应用再开预录", Toast.LENGTH_SHORT).show()
                        } else {
                            prefs.preRecord = on
                            if (on) {
                                // 设置页进来时可能没带当前选择：回退到上一次用过的目标应用
                                val app = selected ?: AppRepository.resolve(context, prefs.lastPackage)
                                if (app != null) {
                                    CaptureController.startPassive(app)
                                } else {
                                    prefs.preRecord = false
                                    Toast.makeText(context, "找不到上次的目标应用，回首页重选后再开", Toast.LENGTH_SHORT).show()
                                }
                            } else if (CaptureController.isPassive()) {
                                CaptureController.stop()
                            }
                        }
                    }
                    if (preRecord) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "预录运行中：没有崩溃时，日志只在内存里滚，不写任何文件；" +
                                "一旦抓到崩溃，就把崩溃前 200 行落成 crash/crash_时间.log（最多留 5 份），" +
                                "否则事后没法回看现场。点「开始捕获」会升级为正式录制并全程落盘。",
                            color = palette.info,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }

            // ── 2. 日志显示 ──────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    SectionHeader("日志显示")
                    SettingRow(
                        title = "紧凑行",
                        subtitle = "单行塞更多信息，牺牲一点呼吸感",
                        checked = compactRows
                    ) {
                        compactRows = it
                        prefs.compactRows = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "显示时间",
                        subtitle = "每行带时间戳",
                        checked = showTime
                    ) {
                        showTime = it
                        prefs.showTime = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "显示 PID / TID",
                        subtitle = "排查多进程、多线程问题时有用",
                        checked = showPid
                    ) {
                        showPid = it
                        prefs.showPid = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "折叠连续堆栈",
                        subtitle = "调用栈行收成一行摘要，点一下再展开",
                        checked = collapseStacks
                    ) {
                        collapseStacks = it
                        prefs.collapseStacks = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "显示小地图",
                        subtitle = "列表右侧的密度条，快速跳到崩溃区",
                        checked = showMinimap
                    ) {
                        showMinimap = it
                        prefs.showMinimap = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "采集时屏幕常亮",
                        subtitle = "盯日志时不会被锁屏打断",
                        checked = keepScreenOn
                    ) {
                        keepScreenOn = it
                        prefs.keepScreenOn = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    StepperRow(
                        title = "字号",
                        subtitle = "9 – 20，等宽显示",
                        value = "$fontSize sp",
                        onMinus = {
                            if (fontSize > 9) {
                                fontSize -= 1
                                prefs.fontSize = fontSize
                            }
                        },
                        onPlus = {
                            if (fontSize < 20) {
                                fontSize += 1
                                prefs.fontSize = fontSize
                            }
                        }
                    )
                    HorizontalDivider(color = colors.dividerLine)
                    StepperRow(
                        title = "最大行数",
                        subtitle = "超出后丢最旧的",
                        value = "$maxRows",
                        onMinus = {
                            if (maxRows > 500) {
                                maxRows -= 500
                                prefs.maxRows = maxRows
                                AppGraph.logs.capacity = maxRows
                            }
                        },
                        onPlus = {
                            if (maxRows < 20000) {
                                maxRows += 500
                                prefs.maxRows = maxRows
                                AppGraph.logs.capacity = maxRows
                            }
                        }
                    )
                }
            }

            // ── 3. 存储与落盘 ────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    SectionHeader("存储与落盘")
                    SettingRow(
                        title = "日志落盘",
                        subtitle = "持续追加到本地 .log 文件，中途断开也不丢",
                        checked = saveToFile
                    ) {
                        saveToFile = it
                        prefs.saveToFile = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "熄屏 / 后台省电（界面不刷新）",
                        subtitle = "只停界面刷新：日志照常读、照常进内存、照常落盘，拖 MCP 查也不受影响",
                        checked = powerSaveQuiet
                    ) {
                        powerSaveQuiet = it
                        prefs.powerSaveQuiet = it
                        UiPresence.enabled = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    SettingRow(
                        title = "崩溃通知",
                        subtitle = "抓到 FATAL / ANR 时推一条通知，不用守着屏幕",
                        checked = crashNotify
                    ) {
                        crashNotify = it
                        prefs.crashNotify = it
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    StepperRow(
                        title = "单文件上限",
                        subtitle = "写满就切下一个文件",
                        value = "$logFileMaxMb MB",
                        onMinus = {
                            if (logFileMaxMb > 4) {
                                logFileMaxMb -= 4
                                prefs.logFileMaxMb = logFileMaxMb
                            }
                        },
                        onPlus = {
                            if (logFileMaxMb < 512) {
                                logFileMaxMb += 4
                                prefs.logFileMaxMb = logFileMaxMb
                            }
                        }
                    )
                    HorizontalDivider(color = colors.dividerLine)
                    StepperRow(
                        title = "保留份数",
                        subtitle = "超出份数自动删最旧",
                        value = "$logFileKeep 份",
                        onMinus = {
                            if (logFileKeep > 1) {
                                logFileKeep -= 1
                                prefs.logFileKeep = logFileKeep
                            }
                        },
                        onPlus = {
                            if (logFileKeep < 20) {
                                logFileKeep += 1
                                prefs.logFileKeep = logFileKeep
                            }
                        }
                    )
                }
            }

            // ── 4. AI 分析 ───────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SectionHeader("AI 分析")
                    val aiReady = remember(aiVersion) { aiCfg.isReady }
                    val aiOn = remember(aiVersion) { aiCfg.enabled && aiCfg.consented }
                    val aiModel = remember(aiVersion) { aiCfg.model }
                    val aiHost = remember(aiVersion) {
                        aiCfg.baseUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { aiSettingsOpen = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                "API Key 与模型",
                                style = AppType.bodySmall,
                                color = colors.onSurface
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                when {
                                    !aiReady -> "未配置：填端点、模型、Key 之后才能用"
                                    aiOn -> "已启用 · $aiModel @ $aiHost"
                                    else -> "填好了 $aiModel，开关还没开"
                                },
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary,
                                lineHeight = 17.sp
                            )
                        }
                        Text(
                            "去设置",
                            style = AppType.labelSmall,
                            color = colors.primary
                        )
                    }
                    HorizontalDivider(color = colors.dividerLine)
                    Text(
                        "Key 用 Android Keystore 加密后只存在本机；请求直接发到你填的端点，费用算你自己账号。" +
                            "不开的时候不联网。",
                        style = AppType.labelSmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 17.sp
                    )
                }
            }

            // ── 5. AI 接入（MCP） ─────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SectionHeader("AI 接入（MCP）")
                    Text(
                        "在手机上开一个本机端点，让你电脑上的 Claude Code / Cursor 直接读这份日志：" +
                            "问状态、看崩溃清单、取前因、按语法搜、跑诊断，没在采集时还能自己开。" +
                            "要 token、默认脱敏；会改状态的动作客户端会先问你。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    OutlinedButton(
                        onClick = onOpenMcp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开 AI 接入")
                    }
                }
            }

            // ── 5. 读取通道与符号化 ───────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    SectionHeader("读取通道与符号化")

                    var shellTick by remember { mutableStateOf(0) }
                    var symTick by remember { mutableStateOf(0) }
                    var granting by remember { mutableStateOf(false) }
                    var lastGrant by remember { mutableStateOf<String?>(null) }
                    val scope = rememberCoroutineScope()

                    // 这一屏的每个判定都要起进程（su -c id / logcat -d / dumpsys lastanr / su -v），
                    // 以前直接写在 composable 里，等于在主线程上同步等它们——首帧能冻好几秒。
                    // 现在统一扔进 IO，算完再落 state。
                    var backend by remember { mutableStateOf(ShellRunner.Backend.NONE) }
                    var readLogsOn by remember { mutableStateOf(false) }
                    var dumpOn by remember { mutableStateOf(false) }
                    var selfHealth by remember { mutableStateOf(ShellRunner.Health.UNKNOWN) }
                    var rootHintText by remember { mutableStateOf("") }
                    var rootFlavorText by remember { mutableStateOf<String?>(null) }
                    var probed by remember { mutableStateOf(false) }
                    var autoTried by remember { mutableStateOf(false) }

                    LaunchedEffect(shellTick) {
                        val snap = withContext(Dispatchers.IO) {
                            ChannelSnapshot(
                                backend = runCatching { ShellRunner.backend() }
                                    .getOrDefault(ShellRunner.Backend.NONE),
                                readLogs = runCatching { ShellRunner.readLogsGranted() }.getOrDefault(false),
                                dump = runCatching { ShellRunner.hasSelfDump() }.getOrDefault(false),
                                // deepCheck 才会真读一次 logcat：权限位在、但 ROM / 会话把它挡住时判 DEGRADED。
                                // 只在进这一页 / 点重新检测时跑，不挂轮询。
                                health = runCatching { ShellRunner.deepCheck() }
                                    .getOrDefault(ShellRunner.Health.UNKNOWN),
                                rootHint = runCatching { ShellRunner.rootHint() }.getOrDefault(""),
                                rootFlavor = runCatching { ShellRunner.rootFlavor() }.getOrNull()
                            )
                        }
                        backend = snap.backend
                        readLogsOn = snap.readLogs
                        dumpOn = snap.dump
                        selfHealth = snap.health
                        rootHintText = snap.rootHint
                        rootFlavorText = snap.rootFlavor
                        probed = true

                        // 自动自授权：只有 Shizuku 在位、且 READ_LOGS 还没落到本包时才做。
                        // 判断用「当前权限位」而不是「曾经授过」—— 权限被系统收回后，ever 仍是 true，
                        // 用它当门禁就会永远不重授，页面上还写着「已自授权」。
                        if (!autoTried && snap.backend == ShellRunner.Backend.SHIZUKU && !snap.readLogs) {
                            autoTried = true
                            granting = true
                            val report = withContext(Dispatchers.IO) {
                                ShellRunner.selfGrantReadLogs(context.packageName)
                            }
                            granting = false
                            lastGrant = if (report.ok) "已自授权：之后不再依赖 Shizuku 活着"
                            else "自动自授权没成功：${report.detail}"
                            if (report.ok) shellTick++
                        }
                    }

                    Text(
                        text = "当前通道：" + when (backend) {
                            ShellRunner.Backend.ROOT ->
                                rootFlavorText?.let { "root（$it）" } ?: "root"
                            ShellRunner.Backend.SELF_GRANT ->
                                if (ShellRunner.logAccessIsPerSession()) "自授权 READ_LOGS（每次启动需点一次允许）"
                                else "自授权 READ_LOGS"
                            ShellRunner.Backend.SHIZUKU -> "Shizuku"
                            ShellRunner.Backend.NONE -> if (!probed) "正在检测…" else "未授权"
                        },
                        style = AppType.bodyMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when (backend) {
                            ShellRunner.Backend.ROOT ->
                                "root 在位：logcat 直接在本进程里跑，不依赖 Shizuku 存活。"
                            ShellRunner.Backend.SELF_GRANT -> buildString {
                                append(
                                    if (readLogsOn && dumpOn)
                                        "READ_LOGS 与 DUMP 都在本包里：不用开着 Shizuku 也能采集和诊断。"
                                    else if (readLogsOn)
                                        "READ_LOGS 已在本包里（采集不用 Shizuku）。DUMP 不是「还在授」——它是系统签名权限，" +
                                            "只有 shell / root 身份持有，普通应用点多少次都拿不到；诊断页、资源分析、" +
                                            "进程表要的 dumpsys 因此只能借 Shizuku 或 root 的 shell 身份去跑。"
                                    else
                                        "权限位记着 grant，可真读一次被挡住了——采集现在拿不到日志。点下面「重试授权」或改用 Shizuku / root。"
                                )
                                if (ShellRunner.logAccessIsPerSession()) {
                                    append(
                                        "注意：Android 13 起系统要求每次会话在弹窗里点一次「允许访问一次」才放行全部日志，" +
                                            "这是系统限制，App 绕不过；想免弹窗只能开 root 或用 Shizuku。"
                                    )
                                }
                            }
                            ShellRunner.Backend.SHIZUKU ->
                                if (readLogsOn)
                                    "Shizuku 在位，READ_LOGS 也已授到本包：Shizuku 被杀掉后采集还能继续，只有诊断页要用它。"
                                else
                                    "现在只靠 Shizuku：它被系统杀掉或手机重启后采集会断流，得重新激活一次无线调试。"
                            ShellRunner.Backend.NONE ->
                                if (!probed) "正在检测通道…"
                                else "还没有可用通道。先在首页把 Shizuku 启动并授权，这一页会自动把 READ_LOGS 授到本包，不用你点。"
                        },
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary
                    )
                    if (backend == ShellRunner.Backend.SHIZUKU || backend == ShellRunner.Backend.NONE ||
                        backend == ShellRunner.Backend.SELF_GRANT
                    ) {
                        Spacer(Modifier.height(6.dp))
                        // 这里原来把两个 TextButton 并排放，第一个写着「已自授权 READ_LOGS + DUMP」，
                        // 文案一长就把「重新检测」压成 0 宽，汉字逐字竖排堆成一列碎字。
                        // 修法分两步：状态不再是按钮（它 disabled 时点不动，本来就不是按钮语义），
                        // 文字自己吃 weight 允许换行，按钮固定内容宽度、不参与压缩。
                        Text(
                            text = when {
                                granting -> "正在自授权…"
                                readLogsOn && dumpOn -> "已自授权 READ_LOGS + DUMP"
                                readLogsOn -> "已自授权 READ_LOGS；DUMP 拿不到（系统签名权限，诊断只能走 Shizuku / root）"
                                dumpOn -> "只授到 DUMP，READ_LOGS 还没到手"
                                selfHealth == ShellRunner.Health.DEGRADED ->
                                    "权限位在，但真读一次被挡住 —— 等于没授"
                                selfHealth == ShellRunner.Health.REVOKED ->
                                    "以前授过，现在被系统收回了"
                                else -> "还没自授权：采集暂时要靠 Shizuku 活着"
                            },
                            style = AppType.labelSmall,
                            color = if (readLogsOn) colors.onSurface else colors.onSurfaceSecondary,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!readLogsOn && !granting) {
                                TextButton(
                                    onClick = {
                                        if (granting) return@TextButton
                                        granting = true
                                        scope.launch {
                                            val report = withContext(Dispatchers.IO) {
                                                ShellRunner.selfGrantReadLogs(context.packageName)
                                            }
                                            granting = false
                                            lastGrant = if (report.ok) "已自授权：之后不再依赖 Shizuku 活着"
                                            else "没成功：${report.detail}"
                                            Toast.makeText(context, lastGrant, Toast.LENGTH_LONG).show()
                                            shellTick++
                                        }
                                    },
                                    enabled = !granting
                                ) {
                                    Text("重试授权")
                                }
                            }
                            TextButton(
                                onClick = {
                                    // 用户可能刚去面具里点了「允许」，清缓存重测，不必重启 App
                                    ShellRunner.resetProbes()
                                    shellTick++
                                    lastGrant = null
                                }
                            ) {
                                Text("重新检测")
                            }
                        }
                    }
                    if (readLogsOn && !dumpOn) {
                        Spacer(Modifier.height(6.dp))
                        // 这里原来一句话都不给，用户只能在「DUMP 未授予」这行字上反复点「重新检测」——
                        // 那个按钮只清探针缓存，永远不会把 DUMP 授进来。
                        val dumpCmd = "adb shell pm grant " + context.packageName + " android.permission.DUMP"
                        val shizukuInstalled = remember(shellTick) {
                            runCatching {
                                context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
                            }.isSuccess
                        }
                        Text(
                            text = "想让本包也持有 DUMP，只有两条路，都不在 App 里：\n" +
                                "· 电脑上跑一次（之后不再需要电脑；有些 ROM 会回 not a changeable permission type 直接拒绝，那就是授不了）：",
                            style = AppType.labelSmall,
                            color = colors.onSurfaceSecondary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = dumpCmd,
                                style = AppType.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurfaceSecondary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                val ok = runCatching {
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", dumpCmd))
                                }.isSuccess
                                Toast.makeText(
                                    context,
                                    if (ok) "命令已复制" else "复制失败，长按上面那行手动选",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }) { Text("复制") }
                        }
                        Text(
                            text = "· 或者走 Shizuku（" +
                                (if (shizukuInstalled) "你装了，但没在运行：打开它按提示用无线调试启动一次"
                                else "还没装：手机自己就能激活，开发者选项 → 无线调试 → 配对，不需要电脑") +
                                "）——Shizuku 在位时诊断直接用 shell 身份跑 dumpsys，根本不需要 DUMP 落进本包。" +
                                "采集也能免掉 Android 13 那个每次启动的弹窗。",
                            style = AppType.labelSmall,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    if (backend == ShellRunner.Backend.NONE) {
                        val hint = rootHintText
                        if (hint.isNotBlank()) {
                            Text(
                                text = hint,
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary
                            )
                        }
                    }
                    lastGrant?.let {
                        Spacer(Modifier.height(2.dp))
                        Text(it, style = AppType.labelSmall, color = colors.onSurfaceSecondary)
                    }

                    HorizontalDivider(color = colors.dividerLine)
                    Spacer(Modifier.height(8.dp))

                    // 这块只对「你自己构建的 release 包」有用，抓别人的 App 完全用不上，
                    // 所以默认收成一行：不再常驻一副「缺文件」的样子。
                    var symOpen by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { symOpen = !symOpen },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("崩溃符号化", style = AppType.bodyMedium)
                            Text(
                                text = remember(symTick) { Symbolizer.status(context) },
                                style = AppType.labelSmall,
                                color = colors.onSurfaceSecondary
                            )
                        }
                        Text(
                            text = if (symOpen) "收起" else "展开",
                            style = AppType.labelMedium,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    if (symOpen) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "只对你自己构建的 release 包有用。导入构建出的 mapping.txt，混淆堆栈会还原成" +
                            "真实类名/行号；导入未剥离的 .so 或 native-debug-symbols.zip，native 帧能补上函数名。" +
                            "抓别人的 App 时用不上：那些包没有对照表，堆栈本来是什么就是什么。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary
                    )

                    val pickMapping = rememberLauncherForActivityResult(
                        ActivityResultContracts.OpenDocument()
                    ) { uri ->
                        if (uri == null) return@rememberLauncherForActivityResult
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { Symbolizer.importMapping(context, uri) }
                            symTick++
                            Toast.makeText(
                                context,
                                if (r.isSuccess) "已导入 mapping.txt，之后生成的崩溃段会还原"
                                else "导入失败：${r.exceptionOrNull()?.message ?: "未知错误"}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    val pickNative = rememberLauncherForActivityResult(
                        ActivityResultContracts.OpenDocument()
                    ) { uri ->
                        if (uri == null) return@rememberLauncherForActivityResult
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { Symbolizer.importNative(context, uri) }
                            symTick++
                            Toast.makeText(
                                context,
                                if (r.isSuccess) "已导入 ${r.getOrNull()} 个 native 符号库"
                                else "导入失败：${r.exceptionOrNull()?.message ?: "未知错误"}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { pickMapping.launch(arrayOf("*/*")) }) {
                            Text("导入 mapping.txt")
                        }
                        TextButton(onClick = { pickNative.launch(arrayOf("*/*")) }) {
                            Text("导入 native 符号")
                        }
                        TextButton(
                            onClick = {
                                Symbolizer.clear(context)
                                symTick++
                                Toast.makeText(context, "已清除符号文件", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Text("清除")
                        }
                    }
                    }
                }
            }

            // ── 6. 关于 ──────────────────────────────────────
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SectionHeader("关于")
                    AboutRow("版本", versionName)
                    AboutRow("包名", context.packageName, mono = true)
                    HorizontalDivider(color = colors.dividerLine)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showPrivacy = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "隐私说明",
                            style = AppType.bodySmall,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "读了什么、有没有联网 · 查看",
                            style = AppType.labelSmall,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    Text(
                        "日志读取先借 Shizuku 的 shell 身份（uid 2000），启动时会自动把 READ_LOGS 授到本包；" +
                            "授过之后 Shizuku 被系统杀掉也不用再回来点一次。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                }
            }

            if (aiSettingsOpen) {
                AiSettingsDialog(
                    cfg = aiCfg,
                    onDismiss = { aiSettingsOpen = false },
                    onReady = {
                        aiSettingsOpen = false
                        aiVersion++
                    }
                )
            }

            if (showPrivacy) {
                PrivacyDialog(onDismiss = { showPrivacy = false })
            }

            Text(
                text = "改动立即写入。采集进行中改的项，要停止后重新开始才会带上。",
                style = AppType.labelSmall,
                color = colors.onSurfaceSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 16.dp)
            )
        }
    }
}

@Composable
private fun AboutRow(label: String, value: String, mono: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = AppType.bodySmall,
            color = colors.onSurfaceSecondary
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = AppType.bodySmall,
            color = colors.onSurface,
            fontFamily = if (mono) FontFamily.Monospace else null,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End
        )
    }
}

/** 数值项：− 值 + ，点一次立刻落盘，不做输入框 */
@Composable
private fun StepperRow(
    title: String,
    subtitle: String,
    value: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        ) {
            Text(
                title,
                style = AppType.bodyMedium,
                color = colors.onSurface
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = AppType.bodySmall,
                color = colors.onSurfaceSecondary
            )
        }
        StepButton("−", onMinus)
        Text(
            value,
            style = AppType.bodyMedium,
            color = colors.onSurface,
            modifier = Modifier.widthIn(min = 62.dp),
            textAlign = TextAlign.Center
        )
        StepButton("+", onPlus)
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .width(46.dp)
            .height(44.dp)
            .background(colors.primary.copy(alpha = 0.12f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = AppType.titleMedium,
            color = colors.primary
        )
    }
}

/**
 * 隐私说明：把清单里真正申请的敏感权限逐条摊开，说明读什么、写到哪、不读什么。
 * 用弹窗而不是独立页，是为了让用户从设置里点两下就能看到，不必再去翻网页。
 */
@Composable
private fun PrivacyDialog(onDismiss: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceVariant,
        title = { Text("隐私说明", style = AppType.titleSmall) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "LogLens 没有统计 SDK，不自动上传任何数据，日志默认只留在你这台手机上。" +
                        "唯一的联网动作是：你自己在设置里配好 AI 端点后，主动点「发送」的那一次。",
                    style = AppType.bodySmall,
                    color = colors.onSurface,
                    lineHeight = 19.sp
                )

                Text("读取了什么", style = AppType.labelMedium, color = colors.onSurface)
                PrivacyLine(
                    "应用列表（QUERY_ALL_PACKAGES）",
                    "只用来让你挑要抓日志的目标应用、把网络连接归到对应应用。只在内存里使用，不保存、不上传。"
                )
                PrivacyLine(
                    "日志（经 Shizuku 的 shell 身份执行 logcat）",
                    "只抓你选定的那个应用；全量模式由你主动开启。日志进入内存环形缓冲，超过设置的行数就丢最旧的。"
                )
                PrivacyLine(
                    "退出与 ANR 记录（PACKAGE_USAGE_STATS，可选）",
                    "如果你在系统设置里给了「使用情况访问」，诊断页可以直接读别的包的退出记录和 ANR 归因；不给就走 Shizuku 的 shell 通道，功能一样能用，只是慢一点。"
                )
                PrivacyLine(
                    "悬浮窗（SYSTEM_ALERT_WINDOW）",
                    "仅在你手动打开「悬浮窗」时使用，用来把日志浮在别的应用之上。关掉权限就不显示。"
                )
                PrivacyLine(
                    "落盘（可选）",
                    "开启后写入 Android/data/dev.loglens/files/，按你设置的单个文件上限与保留份数自动滚动删除。关闭即不再写入。"
                )
                PrivacyLine(
                    "联网（INTERNET，可选）",
                    "只在你填好 AI 端点、并在日志页主动点「发送」时使用。发出去的是预览里那几段片段，Key 加密存在本机，不经任何中转服务器。"
                )

                Text("不读取什么", style = AppType.labelMedium, color = colors.onSurface)
                Text(
                    "通讯录、短信、通话记录、相册、位置、账号信息一律不碰；也不采集设备标识符（IMEI / ANDROID ID / 序列号）。没有埋点，没有广告，没有崩溃上报。",
                    style = AppType.bodySmall,
                    color = colors.onSurfaceSecondary,
                    lineHeight = 19.sp
                )

                Text("导出与删除", style = AppType.labelMedium, color = colors.onSurface)
                Text(
                    "导出、存图、复制到 Download 全部由你手动触发，文件只落在本机。卸载 App 会删除应用私有目录里的全部落盘日志；Android/data 下的残留可以在系统文件管理里手动删。",
                    style = AppType.bodySmall,
                    color = colors.onSurfaceSecondary,
                    lineHeight = 19.sp
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("知道了", style = AppType.labelMedium)
            }
        }
    )
}

@Composable
private fun PrivacyLine(title: String, body: String) {
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            "· $title",
            style = AppType.bodySmall,
            color = colors.onSurface
        )
        Text(
            body,
            style = AppType.labelSmall,
            color = colors.onSurfaceSecondary,
            lineHeight = 17.sp
        )
    }
}

/**
 * 一次探测拿到的通道快照。
 *
 * 这些值以前是在 composable 里逐个现算的，等于把 su / logcat / dumpsys 的等待直接摊在主线程上。
 * 收成一个不可变快照之后，IO 线程算一次、UI 只读结果，也顺带保证了同一屏上的几个数字来自同一时刻。
 */
private data class ChannelSnapshot(
    val backend: ShellRunner.Backend,
    val readLogs: Boolean,
    val dump: Boolean,
    val health: ShellRunner.Health,
    val rootHint: String,
    val rootFlavor: String?
)
