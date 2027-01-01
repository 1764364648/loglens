package dev.loglens.capture

import android.content.Context
import dev.loglens.data.AppRepository
import dev.loglens.data.LogBuffer
import dev.loglens.data.LogEntry
import dev.loglens.data.Prefs
import dev.loglens.data.UiPresence
import dev.loglens.diag.SelfLog
import dev.loglens.logcat.CrashNotifier
import dev.loglens.logcat.FileLogWriter
import dev.loglens.logcat.LogSink
import dev.loglens.logcat.LogcatEngine
import dev.loglens.logcat.LogcatSource
import dev.loglens.service.CaptureService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import dev.loglens.capture.CaptureController.StartArgs
import dev.loglens.capture.CaptureController.State
import dev.loglens.capture.CaptureController.Target

/**
 * 一次采集会话的全部可变状态与状态机。
 *
 * 之前这些字段挂在 `CaptureController` 这个 object 上——全进程一份、单测只能靠
 * `init(context)` + `CaptureHooks` 静态开关硬塞。抽成实例之后，一个 `CaptureSession`
 * 就是一份独立会话：内部状态（引擎、写入器、令牌、暂停/预录标志）都归它自己，
 * 外部能力全部经 [CaptureDeps] 注入。`CaptureController` 只剩门面委托。
 */
internal class CaptureSession(private val deps: CaptureDeps) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 下面这几个字段都是「一个线程写、另一个线程读」，必须 @Volatile：
    //  - engine / writer：主线程的 stop()/位置写入，logcat 读线程与看门狗在 onEntry/onStarted/onExit 里读，
    //    归属校验 `engine !== self` 就是靠读这个字段判断「回调是不是我这条流的」；
    //  - restarting：写的人可能是主线程（start/stop），读的人是读线程（onExit 里判断要不要收摊）；
    //  - passive：isPassive() 可能被任意线程调用，升级预录时又要在主线程改。
    // 没有内存屏障时，读线程可能永远看到旧值，于是「旧流已停、新流没认出来」这种错会偶发。
    // LogcatEngine 里 restartCount 从 Int 改成 AtomicInteger 的注释说的是同一件事，这里补上。
    @Volatile
    private var engine: LogcatSource? = null

    @Volatile
    private var writer: LogSink? = null

    /** 预录模式：在跑但没落盘，随时可以升级成正式采集 */
    @Volatile
    private var passive = false

    /** 预录是否真的在跑。设置页开关读这个，而不是读偏好：偏好开着但预录没跑过就是假开。 */
    private val _passive = MutableStateFlow(false)
    val passiveState: StateFlow<Boolean> = _passive

    private fun setPassive(v: Boolean) {
        passive = v
        _passive.value = v
    }

    /** 正在换代：主动停旧引擎时 onExit 不能把新会话的状态清掉 */
    @Volatile
    private var restarting = false

    /**
     * 会话令牌：start/resume/stop 都会递增。启动协程里有多处 Shizuku 往返，
     * 用户可能在「正在启动」时从通知点停止；令牌对不上就让旧启动流程自行退出，
     * 否则会出现「服务已停、采集却复活且没有前台服务」的残局。
     */
    private val session = AtomicLong(0)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    @Volatile
    private var lastArgs: StartArgs? = null

    /** 暂停开关：为 true 时 logcat 已停止读取，但会话、文件写入器与前台通知都保留 */
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    private val _logFile = MutableStateFlow<String?>(null)
    val logFile: StateFlow<String?> = _logFile

    /** 日志通路被系统限制（荣耀/华为 AP 日志未开）时为 true，界面据此常驻展示引导 */
    private val _logChannelBlocked = MutableStateFlow(false)
    val logChannelBlocked: StateFlow<Boolean> = _logChannelBlocked

    fun dismissChannelBlocked() {
        _logChannelBlocked.value = false
    }

    fun isCapturing(): Boolean = _state.value is State.Capturing

    fun consumeNotice(): String? {
        val n = _notice.value
        _notice.value = null
        return n
    }

    fun start(
        app: AppRepository.AppItem,
        saveToFile: Boolean,
        includeEvents: Boolean,
        globalMode: Boolean = false,
        buffers: Set<LogBuffer> = LogBuffer.DEFAULT,
        force: Boolean = false
    ) {
        // 正在预录时点「开始捕获」＝升级为正式采集：不打断流、保留已抓到的内容、只把落盘接上
        val upgrading = passive && saveToFile && _state.value is State.Capturing
        val running = _state.value is State.Capturing || _state.value is State.Preparing
        // MCP 的 start_capture 是明确指令，已有会话在跑时必须按新参数重来。
        // 否则旧会话带着旧的 globalMode / buffers 继续跑，调用方却拿到「已开始采集」——
        // 闭环实测：请求 global_mode=true，logd 的 main 里 F/AndroidRuntime 有整整 10 条
        //（含完整栈帧），窗口里却只有 5 行 I/LogLens，因为旧会话 globalMode=false 在
        // emitNative 里按 pidSet 过滤，别的进程写的日志全被 return 掉。
        // 上层先 stop() 再等状态落回 Idle 不可靠：stop 是异步收尾，等不到就照样被下面那行吃掉。
        // 同样的参数已经在跑，就别再重启一次。
        //
        // 这是「引擎空转」的真因：MCP 的 start_capture 带 force=true，每次都强制换代；
        // 再叠加「跟随前台应用」和预录的自动触发，就变成抢占风暴——
        // launchEngine 里 eng.start() 刚把 reader 线程拉起来，紧接着
        // `if (session.get() != sid) eng.stop()` 就把它按掉，reader 第一行
        // `!running.get()` 成立立刻退出且按设计不回退，窗口只剩 App 自己那几行。
        // 现场证据：channel=NATIVE gen=1 native=1 scanned=-1 empty=-1，句柄有效、
        // 线程已创建、却一次没读。
        val nextArgs = StartArgs(app, saveToFile, includeEvents, globalMode, buffers)
        val sameRun = lastArgs?.let {
            it.app.packageName == nextArgs.app.packageName &&
                it.saveToFile == nextArgs.saveToFile &&
                it.includeEvents == nextArgs.includeEvents &&
                it.globalMode == nextArgs.globalMode &&
                it.buffers == nextArgs.buffers
        } ?: false
        if (running && !upgrading && sameRun) return
        // 参数变了就必须重启。原来这里是 `force && running && !upgrading && !sameRun`，
        // 于是 MCP 传了 global_mode:true 而没传 force 时，走下面那条 return 静默返回，
        // 调用方收到「已经在采…没有重复启动」，status 里 mode 还是 package——
        // 真机实测就撞上了：整机模式怎么点都是单应用。force 只用于「参数没变也强制重开」。
        val forcing = running && !upgrading && (force || !sameRun)
        if (running && !upgrading && !forcing) return
        if (upgrading || forcing) {
            restarting = true
            engine?.stop()
            engine = null
            setPassive(false)
        } else {
            // 上一次换代若被中途停止，restarting 可能还挂着；新会话必须清掉
            restarting = false
        }

        val args = nextArgs
        lastArgs = args
        _paused.value = false
        if (!upgrading) _state.value = State.Preparing(app.label)
        SelfLog.i(
            "capture",
            "开始 target=${app.packageName} uid=${app.uid} save=$saveToFile events=$includeEvents " +
                "global=$globalMode buffers=${buffers.joinToString(",")} upgrade=$upgrading"
        )
        launchEngine(args, clearFirst = !upgrading, sid = session.incrementAndGet())
    }

    /**
     * 预录：不落盘、只在内存里滚动保留最近若干行。
     * 用户还没决定要正式录制时，崩溃也能靠快照把「崩溃前发生了什么」留下来。
     */
    fun startPassive(app: AppRepository.AppItem) {
        if (_state.value is State.Capturing || _state.value is State.Preparing) return
        setPassive(true)
        start(
            app = app,
            saveToFile = false,
            includeEvents = false,
            globalMode = false,
            buffers = LogBuffer.DEFAULT
        )
        // 预录也要走前台服务：否则切后台被系统回收，等真崩溃时上文早就没了
        deps.startService?.invoke() ?: deps.appContext?.let { CaptureService.start(it) }
        SelfLog.i("capture", "预录开始 target=${app.packageName}")
    }

    fun isPassive(): Boolean = passive

    /** 暂停：停掉 logcat 读取，保留会话参数、文件写入器与前台通知，随时可继续 */
    fun pause() {
        if (_state.value !is State.Capturing || _paused.value) return
        // 先置位：engine.stop() 会回调 onExit，用该标记区分「主动暂停」与「日志流意外结束」
        _paused.value = true
        val e = engine
        if (e != null) {
            // 只关闸门，不杀 logcat。Android 13+ 每新建一个 logd 会话系统就弹一次
            // 「允许访问所有设备日志吗」，而原本的暂停是杀进程、继续时重建会话——
            // 用户按一次暂停+继续就要被问一次授权，可他只是不想看了。
            e.suspendReading(true)
        }
        // 暂停后引擎线程全停，进程进入「一点活都没有」的状态。前台服务必须还在，
        // 否则系统会把进程当缓存进程冻结——实测 MCP 端口 8765 在 pause 之后直接不通，
        // 必须手动打开 App 才能恢复。这里补一枪，保证暂停期间前台身份不丢。
        deps.startService?.invoke() ?: deps.appContext?.let { CaptureService.start(it) }
        _notice.value = "已暂停（读取通道还占着，点「继续」是瞬时的，不会重新弹授权）"
        SelfLog.i("capture", "暂停")
    }

    /** 继续：开闸门接着读；只有引擎真的死了才重新拉起 logcat */
    fun resume() {
        val args = lastArgs ?: return
        if (!_paused.value) return
        _paused.value = false
        val e = engine
        if (e != null && _state.value is State.Capturing) {
            e.suspendReading(false)
            _notice.value = null
            SelfLog.i("capture", "继续（复用原读取会话）")
            return
        }
        _notice.value = "继续采集（读取会话已结束，重新拉起一次）"
        SelfLog.i("capture", "继续 target=${args.app.packageName}")
        launchEngine(args, clearFirst = false, sid = session.incrementAndGet())
    }

    fun isPaused(): Boolean = _paused.value

    /**
     * 当前会话参数（暂停/准备中也有效，stop 后为 null）。
     * status 要靠它无条件报出「在采谁、什么模式」——之前只从 State.Capturing 里取，
     * 于是 preparing/idle 时 target 整段消失，调用方以为工具没暴露目标。
     */
    fun currentArgs(): StartArgs? = lastArgs

    /** 当前会话代号。每次 start/stop 自增；服务侧的 ACTION_STOP 靠它避免误杀刚起的新会话。 */
    fun sessionId(): Long = session.get()

    private fun launchEngine(args: StartArgs, clearFirst: Boolean, sid: Long) {
        val app = args.app
        val ctx = deps.appContext

        if (!deps.canStart()) {
            if (session.get() != sid) return
            restarting = false
            // 保留原来那两条更具体的提示：有 Shizuku 但没授权，和一条通道都没有，是两种病
            _state.value = State.Failed(
                if (deps.binderAlive() && !deps.permissionGranted()) {
                    "Shizuku 服务在运行，但本应用还没被授权。请在 Shizuku 里允许本应用，再回来重试。"
                } else {
                    "一条可用的读取通道都没有（root / Shizuku / 自授权）。" +
                        "先去「更多设置 → 读取通道与符号化」授一条，再回来重试。"
                }
            )
            SelfLog.w("capture", "启动中止：没有任何可用通道 target=${app.packageName}")
            return
        }

        // pid → 进程名表：`package:` / `process:` 这类查询全靠它，之前全仓没人调用 refresh，
        // 表永远是空的。会话期间每 10 秒刷一次，退出循环的唯一条件是令牌换代。
        deps.procRefresh?.let { refresh ->
            scope.launch {
                var lastCount = -1
                var lastFailAt = 0L
                while (isActive && session.get() == sid) {
                    val n = runCatching { refresh() }.getOrNull()
                    if (n == null) {
                        // Shizuku 忙时 ps 会偶发超时；表会沿用上一次的，日志里一分钟最多记一条
                        val now = System.currentTimeMillis()
                        if (now - lastFailAt > 60_000L) {
                            SelfLog.w("procs", "ps 表刷新失败（沿用上一次，Shizuku 可能忙或已断）")
                            lastFailAt = now
                        }
                    } else {
                        if (n != lastCount) {
                            SelfLog.i("procs", "ps 表就绪，${n} 个进程")
                            lastCount = n
                        }
                        lastFailAt = 0L
                    }
                    delay(10_000L)
                }
            }
        }

        scope.launch {
            var createdWriter: LogSink? = null
            try {
                if (session.get() != sid) return@launch
                if (clearFirst) {
                    deps.logs().clear()
                    _logFile.value = null
                }
                _logChannelBlocked.value = false

                // uid 优先用 PackageManager 给出的真实 uid；异常时回退 shell 查询
                val uid = app.uid.takeIf { it > 0 } ?: deps.uidOf(app.packageName) ?: 0
                val target = Target(app.packageName, app.label, uid)

                val pids = deps.pidsFor(app.packageName, uid)
                // 这些 shell 调用可能耗时几百毫秒，期间用户可能已经从通知点了停止
                if (session.get() != sid) return@launch

                if (args.saveToFile && writer == null) {
                    val w = deps.newSink?.invoke() ?: run {
                        val c = ctx ?: return@launch
                        FileLogWriter(c)
                    }
                    // 落盘失败（存储满 / 存储被卸载）要让人看见：之前只写 SelfLog，界面一直显示「落盘中」
                    w.onFatal = { msg ->
                        _notice.value = msg
                        _logFile.value = null
                        SelfLog.w("capture", "落盘已停止：$msg")
                    }
                    createdWriter = w
                    w.start(app.packageName)
                    writer = w
                    _logFile.value = w.currentFile?.absolutePath
                }
                if (session.get() != sid) {
                    if (writer === createdWriter) writer = null
                    createdWriter?.stop()
                    return@launch
                }

                // 旧引擎的线程可能晚于新会话才回调 onExit，用归属校验挡住，
                // 否则它会把刚建好的 writer 一起 stop 掉（表现：采集跑一会儿就不再写文件）
                var self: LogcatSource? = null
                val listener = object : LogcatEngine.Listener {
                    override fun onStarted(mode: String, command: String) {
                        if (engine !== self || session.get() != sid) return
                        restarting = false
                        _state.value = State.Capturing(
                            target = target,
                            mode = mode,
                            command = command,
                            startedAt = System.currentTimeMillis()
                        )
                        SelfLog.i("capture", "日志流就绪 target=${target.packageName} mode=$mode cmd=$command")
                    }

                    override fun onEntry(entry: LogEntry) {
                        if (engine !== self) return
                        val c = ctx
                        // 内存窗口是 MCP 的全部数据来源：手机揣兜里（熄屏 / 本应用在后台）时
                        // 照样得喂，否则 search_logs / get_context 拿到的是上一段冻结的窗口，
                        // 而 read_diag 显示 scanned 还在涨——两边打架，看起来就是"采集坏了"。
                        // 真机 1.6.103 实测：熄屏采集 85 秒，scanned 583184→595406，窗口最新一行
                        // 却停在 22:03（滞后 1344 秒）。省电档现在只影响界面刷新（UI 自己按
                        // UiPresence.visible() 决定要不要每 160ms 重组），不再影响采集内容。
                        //
                        // 历史回填（开始捕获之前就躺在 logd 缓冲里的行）不进主窗口：
                        // 它们会把 5000 行窗口整段占满（实测窗口被 20:53–22:03 的旧行填死），
                        // 还会把别人的进程行一起带进来（实测单应用采京东时窗口里出现
                        // GamesAware(28188) 的小时前旧行）。历史仍进滚动前因环与落盘，可回溯。
                        deps.logs().add(entry, uiVisible = !entry.isHistorical)
                        writer?.enqueue(entry)
                        c ?: return
                        // 历史回放里的崩溃不通知、不写现场快照：那是开始捕获之前的事
                        if (!entry.isLiveCrash) return
                        // 快照要带「崩溃前 200 行」，这一步是内存读取（微秒级），留在读线程；
                        // 写盘不是：几百 KB 的 bufferedWriter 压在 logcat 读线程上，
                        // 写那 200 行的瞬间整条日志流是停的。所以拆成「读线程取快照 + IO 线程写盘」。
                        val snapshot = beginCrashSnapshot(c)
                        if (snapshot != null) {
                            scope.launch {
                                runCatching { writeCrashSnapshot(snapshot, entry) }
                                    .onFailure {
                                        _notice.value = "崩溃快照失败：${it.message ?: it.javaClass.simpleName}"
                                    }
                            }
                        }
                        runCatching {
                            CrashNotifier.notifyCrash(
                                c,
                                entry,
                                runCatching { Prefs(c).crashNotify }.getOrDefault(true)
                            )
                        }.onFailure { _notice.value = "崩溃通知失败：${it.message ?: it.javaClass.simpleName}" }
                    }

                    override fun onNotice(text: String) {
                        if (engine !== self) return
                        _notice.value = text
                    }

                    override fun onHistory(total: Long) {
                        if (engine !== self) return
                        // 这些条目已经落在文件里、没有进内存：只把数目记进「总计」
                        deps.logs().primeBase(total)
                    }

                    override fun onFailure(message: String) {
                        if (engine !== self) return
                        // 主 logcat 失败时 events 流、看门狗线程还活着，必须一起收掉，否则会泄漏进程
                        self?.stop()
                        setPassive(false)
                        _state.value = State.Failed(message)
                        SelfLog.e("capture", "采集失败 target=${target.packageName} msg=$message")
                        writer?.stop()
                        writer = null
                    }

                    override fun onExit(code: Int) {
                        if (engine !== self) return
                        // logcat 自然退出时 events 子流不会自己结束；先做一次完整收摊
                        self?.stop()
                        SelfLog.i("capture", "日志流结束 exit=$code paused=${_paused.value} restarting=$restarting")
                        // 主动暂停 / 预录升级换代引发的退出：保留写入器与参数，别把新会话清掉
                        if (_paused.value || restarting) return
                        setPassive(false)
                        writer?.stop()
                        writer = null
                        engine = null
                        _paused.value = false
                        lastArgs = null
                        if (_state.value is State.Capturing) {
                            _state.value = State.Idle
                            _notice.value = "日志流已结束（exit=$code），可重新开始捕获"
                        }
                    }

                    override fun onLogChannelBlocked(hint: String) {
                        if (engine !== self) return
                        // 引擎已经在持续读到大量行时，不能把「探针没读回来」解释成系统在丢日志：
                        // 真被丢的时候 scanned 几乎不涨。真机实测（HONOR AAP-AN00 / Android 17）
                        // 单应用模式 36 秒 scanned=146 万行，窗口却因 uid 过滤为空、探针被
                        // 回读窗口冲掉，于是整机明明正常却报「通道被限制」，还让用户去拨号盘
                        // 开 AP 日志 —— 这是错的方向。
                        val scanned = LogcatEngine.Diag.scanned
                        if (scanned >= 5000) {
                            _notice.value = "通道自检没读回探针，但引擎已在正常收日志（已读 $scanned 行），按通道可用处理"
                            SelfLog.w("capture", "探针自检失败但 scanned=$scanned，不判为通道被限制 hint=$hint")
                            return
                        }
                        _logChannelBlocked.value = true
                        _notice.value = "日志通道被系统限制，点日志页上方的提示条查看解决办法"
                        SelfLog.w("capture", "日志通道被限制 hint=$hint")
                    }
                }
                val eng = deps.newSource(listener)
                self = eng
                engine = eng
                // 历史整段落盘目录：有了它，百万条历史就不再逐条解码成对象
                ctx?.let { c ->
                    val base = c.getExternalFilesDir(null) ?: c.filesDir
                    runCatching { eng.attachHistory(java.io.File(base, "history")) }
                }
                if (session.get() != sid) {
                    eng.stop()
                    if (engine === eng) engine = null
                    if (writer === createdWriter) writer = null
                    createdWriter?.stop()
                    return@launch
                }
                eng.start(
                    packageName = app.packageName,
                    uid = uid.takeIf { it > 0 },
                    pid = pids.firstOrNull(),
                    includeEvents = args.includeEvents,
                    globalMode = args.globalMode,
                    buffers = args.buffers
                )
                // start() 内部还要跑几次 shell；期间被停止时把刚拉起的进程再收掉
                if (session.get() != sid) {
                    eng.stop()
                    if (engine === eng) {
                        engine = null
                        // 收掉可能被 onStarted 抢写回的 Capturing 残状态
                        if (_state.value is State.Capturing) _state.value = State.Idle
                    }
                    if (writer === createdWriter) writer = null
                    createdWriter?.stop()
                }
            } catch (t: Throwable) {
                // 换代或首次启动失败：必须复位 restarting，否则旧引擎的 onExit 会被永久吞掉
                restarting = false
                SelfLog.e("capture", "启动协程失败 target=${args.app.packageName}", t)
                if (session.get() == sid) {
                    _state.value = State.Failed("启动失败：${t.message ?: t.javaClass.simpleName}")
                }
                // 只清理本协程创建的对象，避免把新会话的 writer 一起关掉
                if (writer === createdWriter) writer = null
                createdWriter?.stop()
            }
        }
    }

    fun stop() {
        session.incrementAndGet()
        restarting = false
        engine?.stop()
        engine = null
        // FileLogWriter.stop() 内部会 join 写线程（最多 1.5s）；本方法从 UI / 服务命令
        // 调用时在主线程，不能同步等文件收尾，否则点「停止」会卡住界面。
        val toClose = writer
        writer = null
        setPassive(false)
        _paused.value = false
        lastArgs = null
        // fromState 必须在改状态之前取：改完再取，日志里永远是 Idle，
        // 「从哪个状态停的」这个排查线索就没了
        val fromState = _state.value.javaClass.simpleName
        if (_state.value !is State.Failed) {
            _state.value = State.Idle
        }
        SelfLog.i("capture", "停止（含收尾写盘）fromState=$fromState")
        scope.launch { runCatching { toClose?.stop() } }
    }

    fun dismissFailure() {
        if (_state.value is State.Failed) _state.value = State.Idle
    }

    // ───────────────────────── 崩溃现场快照 ─────────────────────────

    @Volatile
    private var lastSnapshotAt = 0L

    /**
     * 崩溃快照里「必须先取出来」的部分：目录、时间戳、目标应用、崩溃前 200 行。
     * 全是内存操作，可以在 logcat 读线程上做。
     */
    private class CrashSnapshot(
        val dir: java.io.File,
        val stamp: String,
        val target: String,
        val recent: List<LogEntry>,
    )

    /**
     * 崩溃一发生就把「崩溃前 200 行 + 崩溃行」单独存一份。
     * 缓冲区本来会被后来的日志滚掉，这份快照是事后唯一还能翻到现场的东西。
     */
    private fun beginCrashSnapshot(ctx: Context): CrashSnapshot? {
        val prefs = runCatching { Prefs(ctx) }.getOrNull() ?: return null
        if (!prefs.crashSnapshot) return null
        val now = System.currentTimeMillis()
        // 同一波崩溃（SIGABRT 会连着刷十几行）只存一份；先占位再丢给 IO，
        // 避免同一波的十几个 onEntry 各自排队写一次
        if (now - lastSnapshotAt < 20_000L) return null
        lastSnapshotAt = now

        // 外部目录可能拿不到（存储已卸载/未挂载）：崩溃快照退回内部目录，别让功能静默失效
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date(now))
        val target = (_state.value as? State.Capturing)?.target?.label ?: "未指定应用"
        return CrashSnapshot(
            dir = java.io.File(base, "crash"),
            stamp = stamp,
            target = target,
            recent = deps.logs().recent(200),
        )
    }

    /** 快照的写盘部分：只从 IO 作用域调用，不占 logcat 读线程。 */
    private fun writeCrashSnapshot(s: CrashSnapshot, entry: LogEntry) {
        s.dir.mkdirs()
        runCatching {
            s.dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }
        }
        val f = java.io.File(s.dir, "crash_${s.stamp}.log")
        f.bufferedWriter().use { w ->
            w.write("===== 崩溃现场快照 ${s.stamp} =====")
            w.newLine()
            w.write("目标应用：${s.target}")
            w.newLine()
            w.write("崩溃行：${entry.level.letter} ${entry.tag}: ${entry.message.take(200)}")
            w.newLine()
            w.write("—— 崩溃前最近 ${s.recent.size} 行 ——")
            w.newLine()
            s.recent.forEach { e ->
                val line = if (e.isContinuation) {
                    "    ${e.message}"
                } else {
                    "${e.time}  ${e.pid}  ${e.tid}  ${e.level.letter} ${e.tag}: ${e.message}"
                }
                w.write(line)
                w.newLine()
            }
        }
        _notice.value = "已自动保存崩溃现场：${f.name}"
    }
}
