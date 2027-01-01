package dev.loglens.logcat

import dev.loglens.data.LogBuffer
import dev.loglens.data.LogEntry
import dev.loglens.data.LogLevel
import dev.loglens.data.CrashEpisodes
import dev.loglens.data.AppGraph
import dev.loglens.shizuku.ShellRunner
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 日志抓取引擎。
 *
 * 设计原则（按 logcat skill 规范）：
 * 1. **过滤尽量下沉到 logcat 层**：能拿到应用 uid 且设备接受 `--uid=` 时，由 logcat 服务端过滤
 *    （`logcat --uid=<uid>`，应用重启、多进程都自动覆盖，不依赖 tag 命名）；设备不支持或静默忽略
 *    时（荣耀/华为等魔改 logcat，探测见 ShellRunner.supportsUidFilter）自动退回客户端按 pid 过滤。
 *    服务端过滤生效时客户端仍按 pid 复核，双保险，避免被静默忽略后变成全量 dump。
 * 2. **绝不做 host 侧 grep 过滤日志**：日志行只在 logcat 参数或逐行 pid 比对里筛，不拼
 *    grep/sh 管道去过滤日志内容，避免 shell 引号与 glob（`*:S` 之类）在 Shizuku 的 sh -c 下失效。
 *    例外是 `dumpsys` / `ps` 这类一次性元数据查询（例如 ShellRunner.uidOf 取 userId 时用
 *    `grep -m 1`）：它们不掺日志内容，管道只用来省传输，包名按 sh 单引号转义后拼接。
 * 3. **缓冲区分流**：main/system/crash 一条流；events 单独一条流（其记录由 system_server 写入，
 *    pid 不是目标应用，混进 pid 过滤会被全部丢掉）。
 * 4. **pid 集合定时刷新**：应用重启、新开子进程（多进程应用）后自动跟上。
 * 5. **任何内部异常都不吞掉**：统一以 tag=LogLens 的诊断条目写进日志列表，
 *    用户截图即可看到命令、进程号、退出码、stderr。
 * 6. **读取线程死掉 / 长时间无输出自动重启**，避免卡在「实时」状态假死。
 */
class LogcatEngine(private val listener: Listener) : LogcatSource {

    interface Listener {
        fun onStarted(mode: String, command: String)
        fun onEntry(entry: LogEntry)
        fun onNotice(text: String)
        fun onFailure(message: String)
        fun onExit(code: Int)

        /** 判定为「系统在丢弃/加密日志」（荣耀华为 AP 日志未开）时回调，供界面弹引导 */
        fun onLogChannelBlocked(hint: String) {}

        /** 历史整段落盘完成：报告文件里属于本次目标、但没有进内存的条目数 */
        fun onHistory(total: Long) {}
    }

    private val running = AtomicBoolean(false)
    private val scanned = AtomicLong(0)
    private val matched = AtomicLong(0)

    /**
     * 读端取证。上一轮闭环实测：logd 的 main 里有 10 条完整 F/AndroidRuntime，
     * App 窗口却只有 5 行 I/LogLens 且 total_lines_read 卡在 5 不动。
     * 「读到了被过滤」和「压根没读到」在窗口上长得一模一样，必须分开量：
     *   scanned 涨、total 不涨 → 过滤丢的
     *   scanned 不涨、empty 一直涨 → logd 根本不往这个 socket 推
     * 这三个数直接进 loglens_status，不再靠窗口的行数反推。
     */
    /** 「可能是真的」的时间下界：2020-01-01 00:00:00 UTC，低于它的 sec 一律按解码错位处理 */
private val MIN_PLAUSIBLE_SEC = 1_577_836_800L
/** liblog 首读只取 logd 缓冲末尾这么多条；其余历史留在盘里，不进内存窗口 */
private val NATIVE_TAIL = 200

object Diag {
        @Volatile var scanned: Long = -1
        @Volatile var empty: Long = -1
        @Volatile var ageMs: Long = -1
        @Volatile var nativeHandle: Long = -1
        @Volatile var channel: String = "-"
        @Volatile var generation: Int = -1
        @Volatile var cmd: String = "-"
        /** reader 线程真正进入 readNative 的次数；0 = 线程根本没跑起来 */
        @Volatile var enter: Int = 0
        /** reader 退出的第一手原因（running/token/gen 的真实取值），空 = 还在跑 */
        @Volatile var exitWhy: String = ""
        /** 单应用模式下当前锁定的目标进程数；0 = 目标没在运行，窗口必然空 */
        @Volatile var pidCount: Int = -1
        /**
         * 直读条目里的 uid 分布（形如 `10081=412 1000=388 -1=90`）。
         *
         * 为什么要这个东西：1.6.100 让 native 把 logger_entry 头里的 euid 一起交上来、
         * 单应用模式按 uid 过滤，真机上 scanned 一秒涨 10 万行，窗口却一条对不上。
         * 「uid 到底读成了什么」必须能直接看见，否则只能靠猜（猜过头就又是一版错修）。
         * -1 = 这个帧的 hdr<24，头里没有 euid。
         */
        @Volatile var uidDiag: String = "-"
        /** 真正传给 logcat 的 -b 列表。用户点 kernel/radio 时，这里要能看出到底采没采 */
        @Volatile var readBuffers: String = ""
        /**
         * events 缓冲的实际状态。
         *
         * 原来是「起没起来没人知道」：spawnEvents 失败只写一行 diag，
         * 窗口里一条 evt 都没有，timeline 还说「窗口里还没有 events 行」，
         * 看着像 events 缓冲本来就是空的。真机上就是这么漏的。
         * 空 = 没有请求 events；running = 读线程在跑；failed = 起不来；dead = 起来过但没了。
         */
        @Volatile var eventsState: String = ""
        /** failed/dead 的第一手原因（logcat 的 stderr 或异常文案） */
        @Volatile var eventsWhy: String = ""
        /** events 读到过多少原始行、其中过了包名与白名单的有多少、解析失败多少 */
        @Volatile var eventsRaw: Long = 0
        @Volatile var eventsKept: Long = 0
        @Volatile var eventsBad: Long = 0
        /** events 原始行里落在 am_/wm_/audit 白名单的数量（不分包名） */
        @Volatile var eventsWhite: Long = 0
        /** 白名单行里提到目标包名的数量 */
        @Volatile var eventsPkg: Long = 0
        /** 本次采集有没有读到过一条「目标 uid 自己写的」条目（单应用模式的唯一硬证据） */
        @Volatile var targetUidSeen: Boolean = false
        /** 历史回填（开始捕获前的旧行）跳过了多少条：这些不进主窗口，只进前因环与落盘 */
        @Volatile var historicalRows: Long = 0
        /**
         * 时间戳落在不可能区间、被直接丢掉的条目数。
         * 真机实测（1.6.105，整机模式 main+events）窗口里出现过 1970-01-11 04:39:29 和
         * 2031-11-26 19:42:25 两行，直接把 window_oldest/newest/lag 全算崩
         * （window_lag_sec 报成 -154644635）。这种行对调用方毫无价值，只会毁掉窗口统计。
         */
        @Volatile var timeJunk: Long = 0
        fun eventsLine(): String =
            "state=${eventsState.ifBlank { "-" }} raw=$eventsRaw white=$eventsWhite pkg=$eventsPkg kept=$eventsKept bad=$eventsBad " +
                "why=${eventsWhy.ifBlank { "-" }}"
        fun line(): String =
            "channel=$channel gen=$generation scanned=$scanned empty=$empty " +
                "ageMs=$ageMs native=$nativeHandle cmd=$cmd enter=$enter pids=$pidCount why=${exitWhy.ifBlank { "-" }}"
    }


    /**
     * 「暂停」= 闸门关掉，**不杀 logcat 进程**。
     *
     * Android 13+ 里普通 app 每建一个 logd 会话，系统都要弹一次
     * 「允许访问所有设备日志吗」（LogcatManagerService 的护栏，只有「仅本次」可选）。
     * 原来的暂停是 `engine.stop()` 杀进程、继续时重新 spawn，等于每按一次暂停→继续
     * 就白弹一次授权框，而用户根本没在做任何需要权限的事。
     * 现在暂停只把闸门关上：读线程继续消费管道（不消费会让 logcat 堵住），
     * 但不入缓冲、不落盘、不计命中，继续时立刻接着读，不新建会话。
     */
    @Volatile
    private var gateClosed = false

    /** 暂停采集时关闸门；恢复时开。不改变进程与通道状态。 */
    override fun suspendReading(closed: Boolean) {
        gateClosed = closed
    }

    private companion object {
        /** pid 集合轮询间隔：从 4s 放宽到 15s，配合 pidof 快路径把常驻 shell 调用压下来 */
        const val PID_POLL_MS = 15_000L

        /** 完整 ps 兜底间隔：快路径只能说明「主进程还在」，子进程增减交给这条兜底 */
        const val PID_FULL_SCAN_MS = 40_000L

        /** 历史落盘后回读进内存窗口的条数（界面看的就是这一段，往前留在文件里） */
        const val HISTORY_TAIL = 5_000

        /** 历史文件单次落盘上限：再大就截断，避免一次占满存储 */
        const val HISTORY_MAX_BYTES = 512L * 1024 * 1024

    }

    private var process: Process? = null
    private var outThread: Thread? = null
    private var errThread: Thread? = null
    private var pidThread: Thread? = null
    private var watchThread: Thread? = null

    /** events buffer 单独一条流：它的记录由 system_server 写，pid 不是目标应用，混在 pid 过滤里会被全部丢弃 */
    private var eventProcess: Process? = null
    private var eventThread: Thread? = null

    @Volatile
    private var eventRestart: Int = 0

    @Volatile
    private var generation = 0

    /**
     * 每次 spawn 递增。看门狗自愈重启时会先 destroy 旧进程，旧进程的 exit 线程随后醒来；
     * 如果它仍按 generation 判断，就会把刚恢复的新会话当作「日志流结束」清掉（并泄漏新进程）。
     */
    private val spawnToken = AtomicLong(0)

    /** 设备 logcat 接受 `--uid=` 时走服务端过滤（客户端仍按 pid 复核，双保险） */
    @Volatile
    private var serverUidFilter: Boolean = false
    /** 直读条目的 uid 分布（诊断用，容量固定，不做无界增长） */
    private val uidHist = java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()
    private fun uidHistLine(): String = uidHist.entries
        .sortedByDescending { it.value.get() }
        .take(8)
        .joinToString(" ") { "${it.key}=${it.value.get()}" }

    /** `--uid` 的真实出数能力只实测一次，免得每次看门狗轮转都重启 */
    private var uidFilterChecked: Boolean = false

    /** 当前读端是 liblog 直读：它没有服务端 uid 过滤能力，pidSet 空时不能据此全收 */
    private var nativeMode: Boolean = false

    @Volatile
    private var pidSet: Set<Int> = emptySet()

    /** liblog 直读的句柄；0 表示当前没走这条通道 */
    @Volatile
    private var nativeHandle: Long = 0L

    /**
     * 直读一旦被证明不可用（符号缺失、ROM 拒绝、读中途报错），本次进程内就不再重试，
     * 免得每次看门狗重启都白试一遍。
     */
    @Volatile
    private var nativeDisabled: Boolean = false

    /**
     * 全局开关：强制不启用 liblog 直读。
     *
     * 为什么需要它：真模拟器（android-33 google_apis）实测，直读通道会「静默空转」——
     * channel=NATIVE、native=1、engine 在跑，但 Diag.scanned 恒为 -1、窗口十几秒只涨十几行、
     * 崩溃保留区永远空；同一台机器上 recheck_channel 用 logcat 子进程却能实读通过。
     * 这种「不报错的空转」原来的 `readBatch<0 才回退` 抓不到，所以留一个显式开关，
     * 既能在 CI 里把通道锁死成子进程（验证 MCP 内容层），也能在真机上做对照。
     */
    // 进程级策略在 NativeReadPolicy 里；这里只读不写
    private val disableNative: Boolean get() = NativeReadPolicy.disabled

    /** 「为什么没走直读」只提示一次，不跟着看门狗重启刷屏 */
    private var nativeSkipLogged: Boolean = false

    /**
     * 子进程是否用 `logcat -B` 吐二进制条目。
     *
     * 默认改成 false。真机实测（HONOR AAP-AN00 / Android 17 / 自授权 READ_LOGS）：
     * 单应用模式用 `logcat -b main -b system -b crash -B --uid=10220` 建了进程，
     * status 里 channel=BIN、engine 在跑，但窗口十几秒只涨自家诊断行，一条目标行都没有；
     * 同一时刻用 `-v threadtime` 的探针能读到整机 80 行、整机模式 12 秒 96 万行。
     * 也就是「-B 这条路上一个字节都没拿到」，而它不会报错、也不 EOF，
     * readBinary 的「零帧回退」于是永远等不到——只能把这条路从默认里摘掉。
     */
    @Volatile
    private var binaryLogcat: Boolean = false

    /** 历史整段落盘的目标目录；为 null 时不做直通，退回逐条解码 */
    @Volatile
    private var historyDir: java.io.File? = null

    /** 历史直通是一次性的：看门狗重启不再重来 */
    @Volatile
    private var historyDone: Boolean = false

    /** 本会话的历史文件（原始 logger_entry 序列，进程内没解过） */
    @Volatile
    private var historyFile: java.io.File? = null

    /** 跟随起点：历史最后一条的时间，换算成 `-T`，补上 dump 与跟随之间的空档 */
    @Volatile
    private var followFromNanos: Long = 0L

    /** 最近一条被接受条目的时间；重启时用它刷新 `-T`，避免重放一大段 */
    @Volatile
    private var lastEntryNanos: Long = 0L

    /** 直读用的直接缓冲：每条 log_msg 解码后写进来，一批一次 JNI */
    private val nativeBuf: java.nio.ByteBuffer by lazy {
        java.nio.ByteBuffer.allocateDirect(256 * 1024)
            .also { it.order(java.nio.ByteOrder.LITTLE_ENDIAN) }
    }

    @Volatile
    private var stderrTail: String = ""
    /** 子进程拉起时刻，用于区分「启动即退出」和「跑了一阵才退出」 */
    @Volatile private var spawnAt: Long = 0L

    @Volatile
    private var lastDataAt: Long = 0L
    /**
     * 本次会话的墙钟起点。用来在 emit 这个唯一入口把「时间早于开始采集」的行统一认成历史回放。
     *
     * 为什么必须有这一道：events 流（`logcat -b events` 子进程）会先把缓冲里存着的旧事件
     * 从头上整段吐出来，那批行不走 emitNative、不经过 liblog 的 tail 逻辑，于是全都当成实时行
     * 进了内存窗口。真机实测（1.6.106 单应用 systemui）：窗口 560 行里有 2 行是 14:24 的
     * am_proc_start，window_oldest 被拉到 8 小时前、window_span_sec 报成 31713 秒，
     * search 的输出也跟着写「这 560 行只覆盖约 31713 秒」。
     */
    @Volatile private var sessionStartMs: Long = 0L

    @Volatile
    private var lastIdleWarnAt: Long = 0L

    /**
     * 读取线程重启计数。
     *
     * 它是三个线程共用的：看门狗线程读+自增（判断「3 次就放弃」），读取线程 `emit()` 写 0。
     * 原来是普通 `Int`，`++` 不是原子操作——读到脏值时行为是「该重启的不重启」或
     * 「该放弃的不放弃」，正好落在这条自愈链最要紧的判断上。改成 [AtomicInteger]。
     */
    private val restartCount = AtomicInteger(0)

    @Volatile
    private var pidLockedLogged: Boolean = false

    /** 日志通路是否被系统限制（荣耀/华为 AP 日志未开时的典型状态） */
    @Volatile
    private var apBlocked: Boolean = false

    @Volatile
    private var lastProbeAt: Long = 0L

    fun isLogChannelBlocked(): Boolean = apBlocked

    /**
     * 指定历史整段落盘的目录。
     *
     * 整段直通的前提是有地方能放：把几十万到上百万条原始条目写进这个目录下的文件，
     * 进程内一条都不解码，只数条目、回读尾部。没有目录就退回老的「全部解码」路径。
     */
    override fun attachHistory(dir: java.io.File?) {
        historyDir = dir
    }

    private var packageName: String = ""
    private var targetUid: Int = 0
    private var includeEvents: Boolean = true

    /** 用户选择的 logcat 缓冲区集合（events 仍单独起一条流） */
    private var buffers: Set<LogBuffer> = LogBuffer.DEFAULT

    /** 全量模式：不按 uid/pid 过滤，连 events 一起抓（含事件缓冲，等于整机镜像） */
    private var globalMode: Boolean = false

    // 年份推断状态按日志流分开：主日志流与 events 流是两个线程同时解析，
    // 共用一份时 events 的日期会把 main 的 lastMonth 顶来顶去，跨年判断整段错位
    private val stdoutClock = LogcatParser.Clock()
    private val eventsClock = LogcatParser.Clock()

    fun isRunning(): Boolean = running.get()

    override fun start(
        packageName: String,
        uid: Int?,
        pid: Int?,
        includeEvents: Boolean,
        globalMode: Boolean,
        buffers: Set<LogBuffer>
    ) {
        stop()

        // 年份推断状态是进程级缓存的，重启会话时清一次：
        // 设备时间被手动改过（跨年）时，不清会把去年的日志按今年解析
        runCatching {
            LogcatParser.resetClock()
            stdoutClock.reset()
            eventsClock.reset()
        }

        this.packageName = packageName
        this.sessionStartMs = System.currentTimeMillis()
        this.targetUid = uid ?: 0
        this.buffers = buffers.ifEmpty { LogBuffer.DEFAULT }
        this.includeEvents = includeEvents && LogBuffer.hasEvents(this.buffers)
        // 上一会话的 events 状态会残留：这次 buffers 里根本没写 events，
        // status 却还报 state=running、raw 一大堆，调用方没法判断这一轮到底采没采。
        // 每次 start 一律先清空，由 spawnEvents 重新置位。
        Diag.eventsState = ""
        Diag.eventsWhy = ""
        Diag.eventsRaw = 0
        Diag.eventsKept = 0
        Diag.eventsBad = 0
        Diag.eventsWhite = 0
        Diag.eventsPkg = 0
        Diag.targetUidSeen = false
        Diag.historicalRows = 0
        Diag.timeJunk = 0
        // 上一次会话的 exitWhy 不能留到下一次：timeline / status 会把它当成本次会话的原因
        Diag.exitWhy = ""
        this.globalMode = globalMode
        this.restartCount.set(0)
        this.pidLockedLogged = false
        this.apBlocked = false
        dev.loglens.data.AppGraph.logChannelBlockHint = null
        this.lastProbeAt = 0L
        this.stderrTail = ""
        this.lastIdleWarnAt = 0L
        this.historyDone = false
        this.historyFile = null
        this.followFromNanos = 0L
        this.lastEntryNanos = 0L
        scanned.set(0)
        matched.set(0)

        val gen = ++generation
        running.set(true)
        // 新会话开始先把诊断字段清空：不清的话，换目标后的头几秒 read_diag 里
        // 还挂着上一个会话的命令行（比如已经改成抓快手了，还显示 --uid=1000），
        // 看着像「抓错了应用」。真命令由 spawn 里再写。
        Diag.cmd = ""
        Diag.channel = "-"
        Diag.nativeHandle = -1
        Diag.exitWhy = ""
        Diag.enter = 0
        // 引擎看门狗：native 直读是可选优化，绝不能挡住主路。
        // 5 秒内一条都没读到，就当作这条通道不可用，强制切到 logcat 子进程。
        // 之前没有这层兜底，native 静默空转时窗口只能停在 App 自己的几行上，
        // 上层却一直报 capturing —— 这就是 get_context / list_crashes 连挂多轮的现场。
        Thread({
            var waited = 0
            while (waited < 5000) {
                if (!running.get() || generation != gen) return@Thread
                // 只盯 native：scanned 只有 liblog 直读会更新。
                // 之前这里不看通道就判 scanned==0，而子进程通道根本不写 scanned，
                // 于是子进程刚被拉起来 5 秒后就被当成「没数据」重新 spawn 一次，
                // spawn() 里 spawnToken.incrementAndGet() 又把刚建立的读取线程打断
                // ——窗口永远停在 App 自己的 7 行，正是实测现象。
                if (Diag.channel != "NATIVE") return@Thread
                if (scanned.get() > 0) return@Thread
                Thread.sleep(250)
                waited += 250
            }
            if (!running.get() || generation != gen) return@Thread
            if (Diag.channel != "NATIVE" || scanned.get() > 0) return@Thread
            diag("5 秒没有读到任何日志（${Diag.line()}），弃用 liblog 直读，改用 logcat 子进程")
            nativeDisabled = true
            spawn(gen)
        }, "loglib-watchdog").apply { isDaemon = true; start() }

        // ① 先拿到目标进程集合（客户端过滤的唯一依据）
        //
        // 全量模式不需要它：下面明确把 serverUidFilter 置 false，客户端也不按 pid 过滤，
        // 抓的就是整机镜像。但这里原来是无条件跑一次 `ps` —— 真机上 `ps` 是起一个
        // app_process 冷启动，实测 12 秒才回（logd 里能看到 ps 那个进程的 avc 记录），
        // 于是 start_capture 早就回了「已开始采集」，内存窗口却要再等十几秒才有第一行，
        // 调用方看到的就是「窗口是空的」。真机实测就是这么复现的：04:59:13 报开始采集，
        // 04:59:25 才在 logd 里开出真正的读句柄。全量模式下这一趟纯属白跑。
        val pids: List<Int> = if (globalMode) {
            emptyList()
        } else {
            runCatching { ShellRunner.pidsFor(packageName, targetUid) }.getOrDefault(emptyList())
        }
        pidSet = pids.toSet()
        Diag.pidCount = pidSet.size

        diag(
            "开始捕获 $packageName（uid=${if (targetUid > 0) targetUid.toString() else "未知"}）" +
                "，进程=${if (pids.isEmpty()) "未找到" else pids.toString()}"
        )

        // ② 全量模式直接跳过服务端过滤，抓整机镜像（判断问题在系统层还是应用层时用）
        if (globalMode) {
            serverUidFilter = false
            diag("全量模式：不按 uid/pid 过滤，抓 main+system+crash+events 全部日志")
        } else {
        // 服务端过滤优先：设备 logcat 支持 `--uid=` 时交给 logcat 自己筛（省掉整机日志的搬运与解析），
        //    不支持（荣耀/华为等魔改 logcat 常见）才退化为全量输出 + 客户端 pid 过滤。
        //    两种模式下客户端都会再按 pid 复核一遍，避免 ROM「接受参数但静默忽略」时把整机日志刷出来。
        serverUidFilter = targetUid > 0 && runCatching {
            ShellRunner.supportsUidFilter(targetUid)
        }.getOrDefault(false)
        diag(
            if (serverUidFilter) "logcat 支持 --uid 服务端过滤，按 uid=$targetUid 抓取（多进程与重启自动覆盖）"
            else "logcat 不支持 --uid 过滤，改为全量输出 + 客户端按 pid 过滤"
        )
        }

        // ③ 注意：这里绝不能调用 `logcat -G 16M`。
        //    -G 重新配置环形缓冲区会**清空全部历史日志**，导致刚点「开始捕获」时列表里
        //    只剩自己写的几条诊断，看上去像「系统不给日志」，实测踩过一次。
        //    实时场景有客户端 5000 条环形缓冲兜底，不需要靠改系统缓冲大小。

        // ④ 拉起 logcat（服务端能过滤时带 --uid，否则全量输出后由客户端筛）
        if (!spawn(gen)) return

        // ⑤ 通路自检：设备档案 → 「写入即读回」探针 → 荣耀/华为专属结论
        Thread({
            val profile = runCatching { DeviceLogGuard.probe() }.getOrNull()
            if (profile != null) {
                diag("设备档案：${profile.describe()}")
                if (profile.isHonorHuawei) diag(DeviceLogGuard.GUIDE)
            }

            val sample = runCatching {
                val probe = ShellRunner.exec("logcat -d -t 200 -v threadtime 2>&1", 12_000)
                (probe.stdout + probe.stderr).trim()
            }.getOrDefault("")
            val sampleLines = sample.lineSequence().count { it.isNotBlank() }
            diag(
                if (sample.isEmpty()) "自检：logcat -d 读不到任何内容"
                else "自检：logcat 可读（采样 $sampleLines 行）"
            )

            // 先确认 shell 通道本身有输出，再谈「日志通道是否被系统限制」。
            // 通道异常时绝不能报「AP 日志未开」，否则会把用户往工程菜单上白跑。
            val shellOk = runCatching { DeviceLogGuard.getprop("ro.product.brand").isNotBlank() }
                .getOrDefault(false)
            if (!shellOk) {
                diag("自检：shell 通道无回显，跳过日志通道判定（与 AP 日志开关无关）")
            } else {
                val test = runCatching { DeviceLogGuard.selfTest() }.getOrNull()
                if (test != null) {
                    diag("通路自检：${test.detail}")
                    if (!test.ok) markBlocked(profile?.isHonorHuawei == true)
                }
            }
            lastProbeAt = System.currentTimeMillis()
        }, "logcat-guard").apply { isDaemon = true; start() }

        if (pids.isEmpty()) {
            diag("目标应用当前没有运行中的进程，已开始监听，打开该应用后会自动接上")
        }

        // ⑥ 进程集合刷新（应用重启 / 多进程）
        //
        // 以前这里每 4 秒跑一次完整 `ps -A`。Shizuku 的每条命令尾部都挂着 `sleep 0.6` 保活
        // （见 ShellRunner 的口径），稳定采集时等于一直在创建 shell 进程——评价里算的那笔账
        // （「15%-25% 的时间在创建 shell 进程」）就是这条路径。放兜里挂两小时，烧的是电和 binder。
        //
        // 现在分两层：
        // 1. 每 [PID_POLL_MS] 先问一次 `pidof -s 包名`：一行输出、一个 pid，解析成本远低于 ps 全表；
        // 2. 只要包还有进程在跑，就认为集合大概率没变，这轮不跑 ps；
        // 3. 包没进程了（被杀 / 正在重启）、或距上一次完整 ps 超过 [PID_FULL_SCAN_MS]，才落回
        //    [ShellRunner.pidsFor] 的完整解析——它读 ARGS 列，能区分 `包名:子进程`，不会漏子进程。
        // pidof 在个别 ROM 上可能不存在，此时 `pidsOf` 返回空，直接落回完整 ps，不会卡在快路径。
        pidThread = Thread({
            var lastFullScanAt = System.currentTimeMillis()
            while (running.get() && generation == gen) {
                try {
                    Thread.sleep(PID_POLL_MS)
                } catch (t: InterruptedException) {
                    break
                }
                if (!running.get() || generation != gen) break
                val quick = runCatching { ShellRunner.pidsOf(packageName) }.getOrDefault(emptyList())
                val now = System.currentTimeMillis()
                val needFull = quick.isEmpty() || pidSet.isEmpty() ||
                    now - lastFullScanAt >= PID_FULL_SCAN_MS
                if (!needFull) continue
                val fresh = runCatching { ShellRunner.pidsFor(packageName, targetUid).toSet() }
                    .getOrDefault(emptySet())
                lastFullScanAt = now
                if (fresh != pidSet) {
                    pidSet = fresh
                    Diag.pidCount = fresh.size
                    if (fresh.isNotEmpty()) {
                        if (!pidLockedLogged) {
                            pidLockedLogged = true
                            diag(
                                if (serverUidFilter) "目标 uid=$targetUid 已由 logcat 服务端过滤；本地 pid 名单 ${fresh.sorted()} 仅供参考（不含也算正常）"
                                else "已锁定目标进程 ${fresh.sorted()}，开始输出该应用的日志"
                            )
                        }
                    } else if (pidLockedLogged) {
                        diag("目标进程已退出，继续监听等待其重新启动")
                    }
                }
            }
        }, "logcat-pids").apply { isDaemon = true; start() }

        // ⑦ 看门狗：读取线程挂掉或长时间无输出时自愈
        watchThread = Thread({
            while (running.get() && generation == gen) {
                try {
                    Thread.sleep(5_000)
                } catch (t: InterruptedException) {
                    break
                }
                if (!running.get() || generation != gen) break

                val reader = outThread
                if (reader == null || !reader.isAlive) {
                    if (restartCount.get() < 3) {
                        val n = restartCount.incrementAndGet()
                        diag("读取线程已退出（重启 $n/3）${stderrNote()}")
                        if (!spawn(gen)) return@Thread
                    } else {
                        diag("读取线程反复退出，停止重试${stderrNote()}")
                        running.set(false)
                        listener.onFailure(
                            "日志流反复中断：${stderrTail.trim().take(300).ifBlank { "未知原因" }}"
                        )
                        return@Thread
                    }
                    continue
                }

                // events 流单独看护：它挂掉不影响主日志，但不能静默失联
                if (includeEvents) {
                    val ev = eventThread
                    // 只在本该有 events 通道时才管它的死活。
                    // 整机模式（globalMode）压根不起 events 进程，eventProcess 永远是 null，
                    // 原来的判断 ev == null 会一直成立，于是每轮都无条件 spawnEvents(gen)，
                    // 把 events 读线程拉起来往同一个内存窗口灌 evt/ 前缀的行。
                    // 真机实测整机模式窗口 I=18 全是 evt/auditd、evt/am_foreground_service_start，
                    // main 里的 F 级 AndroidRuntime 一条都进不来，
                    // list_crashes / get_context / search_logs 于是全空。
                    if (includeEvents && (ev == null || !ev.isAlive)) {
                        if (eventRestart < 3) {
                            eventRestart++
                            diag("events 读取线程已退出（重启 $eventRestart/3）")
                            runCatching { eventProcess?.destroy() }
                            eventProcess = null
                            spawnEvents(gen)
                        }
                    }
                }

                val now = System.currentTimeMillis()

                // 「收下 --uid 参数」不等于「真按 uid 出数」。开局 8 秒做一次实测：
                // 单应用模式、开着 --uid，却一行目标日志都没进来（lastDataAt 还停在拉起那一刻），
                // 那就关掉 --uid，改全量输出 + 客户端按 pid 过滤，并把原因写进窗口。
                if (!globalMode && serverUidFilter && !uidFilterChecked &&
                    now - spawnAt > 8_000 && lastDataAt <= spawnAt
                ) {
                    uidFilterChecked = true
                    serverUidFilter = false
                    diag(
                        "这台机器的 logcat 收下了 --uid=$targetUid，但 8 秒里一条日志都没吐" +
                            "（历史落盘同样零字节）。改走全量输出 + 客户端按 pid 过滤。"
                    )
                    if (!spawn(gen)) return@Thread
                    continue
                }

                // 通路被限制时每 30s 复检：用户在工程菜单开完 AP 日志，本 App 会自动接上
                if (apBlocked && now - lastProbeAt > 30_000) {
                    lastProbeAt = now
                    val retest = runCatching { DeviceLogGuard.selfTest() }.getOrNull()
                    // 复检失败时也要看证据：只要引擎还在收日志，就不能继续挂着「被系统限制」
                    // 那块提示条——它会一直把人往工程菜单上带，而通道其实是好的。
                    val stillFlowing = matched.get() >= 50 || Diag.scanned >= 5_000
                    if (retest != null && retest.ok || stillFlowing) {
                        apBlocked = false
                        dev.loglens.data.AppGraph.logChannelBlockHint = null
                        lastDataAt = now
                        diag("日志通道已恢复（${retest?.detail ?: "引擎已在收日志"}），继续输出目标应用日志")
                        listener.onNotice("日志通道已恢复，继续输出日志")
                    }
                }

                if (lastDataAt > 0 && now - lastDataAt > 20_000 && now - lastIdleWarnAt > 20_000) {
                    lastIdleWarnAt = now
                    if (apBlocked && matched.get() == 0L) {
                        diag("日志通道被系统限制（AP 日志未开），打开后会自动恢复，无需重启本 App")
                    } else {
                        diag(
                            "已 ${(now - lastDataAt) / 1000} 秒没有新的日志输出（logcat 进程存活）" +
                                "——本次读流共收到 ${scanned.get()} 行，窗口里累计命中 ${matched.get()} 行" +
                                "（累计值含更早的行，不是这一轮扫到的，两者不矛盾）"
                        )
                    }
                }
            }
        }, "logcat-watch").apply { isDaemon = true; start() }
    }

    /** 拉起 logcat 进程及其读线程。返回 false 表示彻底失败。 */
    private fun spawn(gen: Int): Boolean {
        nativeMode = false
        // 本进程自己直读只在「我们有 READ_LOGS 权限位」时成立；
        // root / Shizuku 换的是子进程的身份，换不到我们身上，所以它们走下面的 -B 二进制流，
        // 那同样省掉文本格式化这一层。
        if (!nativeDisabled && !disableNative) {
            val permits = ShellRunner.readLogsGranted()
            // 这里原来还有一项 `&& !hasBetter`（有 root 或 Shizuku 就不走直读）。
            // 它把「有 Shizuku」当成「有更好的读日志通道」，实际换的是**子进程**的身份，
            // 换不到本进程身上：一旦开了 Shizuku 就降级成 `logcat --uid=…` 文本流，
            // 而 threadtime 文本**不带 uid 字段**——真机 1.6.113 实测 uid_diag 整条变成 "-"、
            // target_uid_seen=false、`package:com.android.systemui` 0 命中，
            // 同一份代码在 Shizuku 关着时 49/49。也就是说「开 Shizuku」本身就会把 uid 采集弄坏。
            // 本进程只要有 READ_LOGS 权限位，liblog 直读始终是最优：无子进程、能拿到 euid。
            if (permits) {
                // 设备 logcat 支持 --uid 时优先走子进程 + 服务端 uid 过滤，放弃 liblog 直读：
                // native 读的是 logd 原始流，没有任何 uid 过滤能力，只能客户端按 pid 筛；
                // 而自授权通道下 ps 只看得见本应用，别的应用 pidSet 恒为空 ——
                // 单应用模式就等于一条都抓不到。真机实测（HONOR AAP-AN00 / Android 16）：
                // 抓 com.adguard.android 时 pids=0、窗口空；抓 dev.loglens 才有 pids=1。
                // liblog 直读优先，而且现在它自己就能按 uid 筛（1.6.100 起 native 把
                // logger_entry 头里的 euid 一起交上来）。原来这里是「设备支持 --uid 就
                // 让给 logcat 子进程」，真机实测两头都空：`--uid` 子进程在这台荣耀上
                // 一条都不吐（历史落盘零字节），而直读其实在 2 秒里扫了 104 万行、
                // 只因 pidSet 空被全丢掉。既然直读能拿到 uid，就别再去求 logcat 了。
                if (LiblogReader.probe() && spawnNative(gen)) {
                    return true
                } else if (!nativeSkipLogged) {
                    nativeSkipLogged = true
                    diag("本机 liblog 没有导出读日志的符号，改用 logcat 子进程（文本流，按 uid/pid 过滤）")
                }
            } else if (!nativeSkipLogged) {
                nativeSkipLogged = true
                diag("本进程还没有 READ_LOGS 权限位：先授权一次；这次先用 logcat 读")
            }
        }
        val mySpawn = spawnToken.incrementAndGet()
        runCatching { process?.destroy() }
        process = null
        runCatching { eventProcess?.destroy() }
        eventProcess = null
        // 新一次拉起之前先作废旧读数：不能让 status / timeline 读到
        // 「state=dead + 上一次会话的 why」，那会被误读成本次会话的故障。
        Diag.eventsState = ""
        Diag.eventsWhy = ""
        // read_diag 同理：真机实测 stop 之后 status 仍然回
        // 「channel=BIN … cmd=logcat -b main -b system -b crash -B -T … --uid=10482」，
        // 而当时 engine_running=false——一条已经停掉的命令还在描述「现在的读取方式」，
        // 而且 channel=BIN 与那条 logcat 子进程命令本身自相矛盾。
        Diag.readBuffers = ""
        Diag.cmd = "-"
        Diag.pidCount = -1
        Diag.uidDiag = "-"
        uidHist.clear()

        // events buffer 不并入主命令：它的记录由 system_server 写入，pid 永远是 1000 一类系统进程，
        // 与被采集应用无关。混在一起做 pid 过滤会把 am_* / wm_* 事件全部丢光（等于开关失效）。
        // events 缓冲是另一套二进制协议（不是 prio+tag\0msg），混进来会让 -B 的帧解析误判，
        // 所以二进制模式只用于「跟随单个应用」；全局模式仍走文本，保住 events 那些 am_*/wm_* 事件。
        val useBin = binaryLogcat && !globalMode
        // 历史先整段写盘：这一步不建任何对象，百万条的「卡一下」从源头消失。
        // 必须在起跟随进程之前做，否则跟随进程会把同一段历史再吐一遍。
        if (useBin && !historyDone) dumpHistory()
        val args = buildList {
            add("logcat")
            // 整机模式不要 events：events buffer 里全是 evt/notification_enqueue 这类
            // 系统事件通知，刷得比任何应用日志都密，级别又都是 I。
            // 真机实测（ATD / Android 13）整机模式跑起来，内存窗口 50 行清一色
            // 「I/evt/notification_*」，真正的 E 级 avc、F 级 AndroidRuntime 一条都挤不进来，
            // 于是 search_logs / list_crashes / get_context 全查不到东西 —— 看起来像采集坏了。
            // native 直读那条路的 mask 本来就只开 main/system/crash（不含 events），
            // 这里跟它对齐。
            // 每个 buffer 单独一个 -b，不要写成 `-b main,system,crash`。
            // 逗号串起来是 AOSP 版 logcat 的语法；toybox 版（ATD / 部分 ROM）不认，
            // 会把它当成一个名叫 "main,system,crash" 的缓冲，直接报错退出。
            // 现场证据：同一台机器上 events 流用的是单个 -b events，它读到了 54 条
            // 系统事件（含 am_proc_start）；而主线用逗号串接，readNative/readStdout
            // 一个字节都拿不到，窗口只剩下 App 自己的几行。
            // probe 侧独立复核也一致：`logcat -b main -d -t 1` 能出 2 行。
            val baseBufs = if (globalMode) "main,system,crash" else LogBuffer.mainSources(buffers)
            val extraBufs = buffers.filter { it.id == "kernel" || it.id == "radio" }
                .joinToString(",") { it.id }
            val bufNames = (if (extraBufs.isEmpty()) baseBufs else "$baseBufs,$extraBufs")
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            for (b in bufNames) {
                add("-b")
                add(b)
            }
            Diag.readBuffers = bufNames.joinToString(",")
            if (useBin) {
                // 二进制输出：logcat 不再拼 "12-29 19:40:01.123 1234 5678 I Tag: msg" 这行文本
                add("-B")
            } else {
                add("-v"); add("threadtime")
            }
            // 历史已经写进文件，跟随只接续它之后，否则同一段会再吐一遍
            val from = followFrom()
            if (useBin && from > 0L) {
                add("-T")
                add(EpochClock.format(from))
            }
            if (serverUidFilter && targetUid > 0) add("--uid=$targetUid")
        }.toTypedArray()
        val command = args.joinToString(" ")

        val proc = runCatching { ShellRunner.spawn(args) }.getOrNull()
        if (proc == null) {
            running.set(false)
            listener.onFailure("启动 logcat 失败：Shizuku 拒绝创建进程，请确认服务在运行且已授权。")
            return false
        }

        process = proc
        stderrTail = ""
        spawnAt = System.currentTimeMillis()
        lastDataAt = spawnAt

        listener.onStarted(
            when {
                useBin -> "BIN"
                globalMode -> "GLOBAL"
                serverUidFilter -> "UID"
                else -> "PID"
            },
            command
        )
        Diag.channel = if (useBin) "BIN" else "LOGCAT"
        Diag.generation = gen
        Diag.cmd = command
        diag(
            "logcat 已启动：$command（" +
                when {
                    globalMode -> "全量，不做任何过滤）"
                    serverUidFilter -> "服务端按 uid 过滤 + 客户端 pid 复核）"
                    else -> "客户端按 pid 过滤）"
                }
        )

        // 既没有服务端 uid 过滤、又拿不到目标应用 pid（自授权下 ps 只看得见自己）——
        // 这是一条注定读不到内容的通道。不静默空转，直接说清原因，别让人以为是目标没打日志。
        if (!globalMode && !serverUidFilter && pidSet.isEmpty()) {
            diag(
                "服务端 --uid 过滤不可用，且当前授权下看不到目标应用的进程号：" +
                    "单应用模式读不到它的日志。改用整机模式（能读到全部日志），" +
                    "或给到 DUMP / Shizuku 让本应用看见目标进程。"
            )
        }

        outThread = Thread({
            if (useBin) readBinary(proc, gen, mySpawn) else readStdout(proc, gen, mySpawn)
        }, if (useBin) "logcat-binary" else "logcat-stdout").apply {
            isDaemon = true
            start()
        }
        errThread = Thread({ readStderr(proc, mySpawn) }, "logcat-stderr").apply {
            isDaemon = true
            start()
        }

        Thread({
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            // 看门狗重启后旧进程的 exit 回调必须被忽略，否则会把新会话清成 Idle
            if (mySpawn != spawnToken.get() || !running.get() || generation != gen) return@Thread
            running.set(false)
            diag("logcat 进程已退出（exit=$code）${stderrNote()}")
            // 参数写错时 logcat 是「秒退」：exit!=0、活着不到 3 秒、stderr 有字。
            // 原来一律走 onExit，界面上只显示「日志流已结束（exit=1）」，看起来像目标应用没打日志。
            // 真机实证：logcat: Unknown -b buffer '-b' 就是这么被咽掉的，
            // 单应用模式因此从头到尾一条日志都没抓到，却一直报「已开始采集」。
            val lived = System.currentTimeMillis() - spawnAt
            if (code != 0 && lived < 3_000 && stderrTail.isNotBlank()) {
                runCatching {
                    listener.onFailure(
                        "logcat 启动即退出（exit=$code，存活 ${lived}ms），命令被系统拒绝：" +
                            stderrTail.trim().lineSequence().take(3).joinToString(" / ")
                    )
                }
                return@Thread
            }
            runCatching { listener.onExit(code) }
        }, "logcat-exit").apply { isDaemon = true; start() }

        if (includeEvents) spawnEvents(gen)

        return true
    }

    /**
     * 跟随起点：历史最后一条 / 最近一条的时间 + 1ms。
     *
     * 加 1ms 是为了不和历史文件里的最后一条重复；用 max 是因为看门狗重启时
     * 已经跟随了一段，这时起点应该往后挪，不然重启一次就重放一大段。
     */
    private fun followFrom(): Long {
        val a = if (lastEntryNanos > 0L) lastEntryNanos + 1_000_000L else 0L
        val b = if (followFromNanos > 0L) followFromNanos + 1_000_000L else 0L
        return maxOf(a, b)
    }

    /**
     * 把整块环形缓冲以原始二进制条目整段写进文件，进程内一条都不解码。
     *
     * 为什么必须这么做：历史动辄几十万到上百万条，逐条解成 LogEntry 要 1~2 秒满载 CPU
     * 和上百 MB 的临时分配，这才是「点一下开始捕获就卡住」的真正来源。整段直通是纯字节搬运，
     * 百万条约 150MB，手机上几百毫秒，且一个对象都不产生。
     *
     * 写完之后只扫帧头数个数（同样不解码），再把尾部一段回读进内存窗口——界面要显示的就是那段。
     */
    private fun dumpHistory() {
        historyDone = true
        val dir = historyDir ?: return
        val sources = LogBuffer.mainSources(buffers)
        val args = buildList {
            add("logcat")
            add("-d")
            // 每个缓冲单独一个 -b：toybox 版 logcat（荣耀/部分 ROM）不认 `-b main,system,crash`
            // 这种逗号串法，会当成一个不存在的缓冲名直接报错退出、输出零字节。
            // 真机实测：这条历史落盘命令回「没有输出（logcat -d -b main,system,crash -B --uid=10220）」，
            // 而同一时刻整机模式 12 秒读了 96 万行——零字节是命令行的问题，不是历史没数据。
            for (b in sources.split(",").map { it.trim() }.filter { it.isNotEmpty() }) {
                add("-b")
                add(b)
            }
            if (binaryLogcat) add("-B") else { add("-v"); add("threadtime") }
            if (serverUidFilter && targetUid > 0) add("--uid=$targetUid")
        }.toTypedArray()
        val command = args.joinToString(" ")
        val proc = runCatching { ShellRunner.spawn(args) }.getOrNull()
        if (proc == null) {
            diag("历史未落盘：拿不到 shell 通道，退回逐条解码（历史会照常读全）")
            return
        }
        dir.mkdirs()
        val f = java.io.File(dir, "history-" + System.currentTimeMillis() + ".bin")
        var bytes = 0L
        runCatching {
            java.io.BufferedInputStream(proc.inputStream, 256 * 1024).use { ins ->
                java.io.BufferedOutputStream(java.io.FileOutputStream(f), 256 * 1024).use { out ->
                    val b = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(b)
                        if (n <= 0) break
                        out.write(b, 0, n)
                        bytes += n
                        if (bytes >= HISTORY_MAX_BYTES) {
                            diag("历史超过 ${HISTORY_MAX_BYTES / 1024 / 1024} MB，本次截断")
                            runCatching { proc.destroy() }
                            break
                        }
                    }
                }
            }
        }.onFailure { diag("历史落盘失败：${it.message ?: it.javaClass.simpleName}") }
        runCatching { proc.waitFor() }
        if (bytes <= 0L) {
            f.delete()
            diag("历史落盘：没有输出（$command）")
            return
        }

        val acceptAll = globalMode || (serverUidFilter && !nativeMode)
        val scan = runCatching {
            LogcatBinaryFrames.scan(f, HISTORY_TAIL) { pid -> acceptAll || pidSet.contains(pid) }
        }.getOrNull()
        if (scan == null || scan.count <= 0L) {
            f.delete()
            diag("历史落盘：${bytes / 1024 / 1024} MB 里没有目标进程的条目，按跟随读")
            return
        }
        historyFile = f
        followFromNanos = scan.lastNanos
        diag(
            "历史已整段落盘：" + scan.count + " 条 / " + (bytes / 1024 / 1024) + " MB，" +
                "进程内未解码（" + f.name + "）"
        )

        // 尾部一段解进内存窗口，其余留在文件里
        var tailEmitted = 0L
        runCatching {
            java.io.FileInputStream(f).use { raw ->
                raw.channel.position(scan.tailOffset)
                LogcatBinaryFrames.decode(raw) { prio, pid, tid, nanos, tag, msg ->
                    if (!running.get()) return@decode
                    tailEmitted++
                    // 这一段是「开始捕获之前」的历史：显示、可筛，但不进会话崩溃统计
                    emitNative(prio, pid, tid, nanos, tag, msg, historical = true)
                }
            }
        }.onFailure { diag("历史尾部回读失败：${it.message ?: it.javaClass.simpleName}") }
        // 窗口里已经有的那部分会照常进入内存与计数，基数只报剩下的
        runCatching { listener.onHistory(scan.count - tailEmitted) }
    }

    /** 用 logd 的二进制读接口直读：省掉 logcat 子进程与文本格式化两层 */
    private fun spawnNative(gen: Int): Boolean {
        // liblog 直读拿到的是 logd 的原始流，没有任何服务端 uid 过滤能力
        //（LiblogReader.open 只吃 buffer mask）。但 serverUidFilter 是按 `logcat --uid` 的能力
        // 检测出来的，走 native 时它仍然为 true，于是 emitNative 里
        //   acceptAll = globalMode || (serverUidFilter && pidSet.isEmpty())
        // 在「目标应用当前没在运行、pidSet 为空」时成立，把整机日志全收进窗口。
        // 真机实测：单应用 target=com.adguard.android（没在跑），窗口里塞满
        // Advanced_Booster_Qoe(5629)、AdbDebuggingManager(3929) 的行，看起来像目标应用自己在打日志。
        // native 一旦选定，服务端过滤就是假的：置 nativeMode，acceptAll 里短路掉
        // 「服务端已过滤」这个假设，只走客户端 pid 复核。
        nativeMode = true
        var mask = 0
        if (globalMode) {
            mask = (1 shl 0) or (1 shl 3) or (1 shl 4)
            // 原来整机模式写死 main/system/crash：用户传 buffers=main,kernel,radio 时
            // 回包写「缓冲区：main,kernel,radio」，读出来的 cmd 却是 main,system,crash，
            // kernel/radio 一行都没采过。显式点了就真的加进 mask。
            for (b in buffers) {
                when (b) {
                    LogBuffer.KERNEL -> mask = mask or (1 shl 5)
                    LogBuffer.RADIO -> mask = mask or (1 shl 1)
                    else -> Unit
                }
            }
        } else {
            val sel = LogBuffer.mainSources(buffers)
            for (b in LogBuffer.entries) {
                if (!sel.contains(b.id)) continue
                mask = mask or when (b) {
                    LogBuffer.MAIN -> 1 shl 0
                    LogBuffer.RADIO -> 1 shl 1
                    LogBuffer.SYSTEM -> 1 shl 3
                    LogBuffer.CRASH -> 1 shl 4
                    LogBuffer.KERNEL -> 1 shl 5
                    LogBuffer.EVENTS -> 0
                }
            }
            if (mask == 0) mask = 1 shl 0
        }
        // tail=0 是「从缓冲区头开始整段读」：logd 里此刻存着的那一小时历史会全部灌进来，
        // 真机实测 start_capture 后 25 秒 total_lines_read 就 2 万、窗口最早一行是 21:44（当时 22:50），
        // 5000 行窗口被前 55 分钟的行填死，实时行反而进不来。
        // 只取末尾 NATIVE_TAIL 条，下面的 readNative 会把这一批标成历史、不进主窗口。
        val handle = LiblogReader.open(mask, NATIVE_TAIL)
        if (handle == 0L) return false
        nativeHandle = handle
        lastDataAt = System.currentTimeMillis()
        val readBufs = buildList {
            if (mask and (1 shl 0) != 0) add("main")
            if (mask and (1 shl 1) != 0) add("radio")
            if (mask and (1 shl 3) != 0) add("system")
            if (mask and (1 shl 4) != 0) add("crash")
            if (mask and (1 shl 5) != 0) add("kernel")
        }.joinToString(",")
        Diag.readBuffers = readBufs
        listener.onStarted("NATIVE", "liblog 直读 -b $readBufs")
        diag("已改用 liblog 直读：跳过 logcat 子进程与 threadtime 文本格式化")
        Diag.channel = "NATIVE"
        // 原来这里只写 channel，不写 cmd，于是 status 的 read_diag 会一直显示
        // 上一次「单应用 logcat 子进程」那条旧命令行（带 --uid、带 -T），
        // 真机上整机模式里看到 cmd 里挂着 --uid=10482，看起来像整机模式还在被 uid 过滤。
        Diag.cmd = "liblog 直读（无子进程）-b $readBufs"
        Diag.generation = gen
        Diag.nativeHandle = handle
        val mySpawn = spawnToken.incrementAndGet()
        outThread = Thread({ readNative(gen, handle, mySpawn) }, "loglib-reader").apply {
            isDaemon = true
            start()
        }
        if (includeEvents) spawnEvents(gen)
        return true
    }

    private fun readNative(gen: Int, handle: Long, mySpawn: Long) {
        val buf = nativeBuf
        // 失效判定统一用 spawnToken：它是「这一次 spawn」的唯一凭证，
        // 和子进程路径（readStdout/readBinary）完全一致。
        // 原来这里用 generation != gen，而 stop() 也会 ++generation，
        // 于是任何一次 stop 都会让刚起来的 reader 立刻退出且不回退。
        Diag.enter++
        val spawnAtMs = System.currentTimeMillis()
        var firstBatch = true
        fun stale() = !running.get() || spawnToken.get() != mySpawn
        try {
            while (true) {
                if (stale()) {
                    Diag.exitWhy = "stale:running=${running.get()} tok=${spawnToken.get()} my=$mySpawn gen=$gen cur=$generation"
                    break
                }
                val n = LiblogReader.readBatch(handle, buf)
                if (n == 0) {
                    // 静默看门狗：native 直读「一次都没读到过，且已经空转 6 秒」时，
                    // 不再当它是「恰好没日志」，直接判这条通道不可用、切回 logcat 子进程。
                    //
                    // 为什么必须有这条：CI 的真模拟器上（aosp_atd 和 google_apis 都一样）实测
                    // channel=NATIVE、native=1、engine 在跑，可 Diag.scanned 一直是 -1、
                    // 窗口十几秒只涨了几行、崩溃保留区永远空；而同一台机器上
                    // recheck_channel 用 logcat 子进程探针却能「实读通过」。
                    // 也就是说 native 这条路会「安静地空转」——它不是报错，所以原来的
                    // `n < 0 才回退` 永远不触发，采集看起来在跑、实际没数据。
                    if (lastDataAt == 0L && scanned.get() == 0L && System.currentTimeMillis() - spawnAtMs > 6000L) {
                        Diag.exitWhy = "native-silent:6s 无任何条目"
                        diag("liblog 直读 6 秒零条目（通道静默），切回 logcat 子进程")
                        break
                    }
                    // logd 暂时没有新条目：短睡等下一轮，别空转烧 CPU
                    Diag.empty++
                    Diag.scanned = scanned.get()
                    Diag.nativeHandle = handle
                    Diag.channel = "NATIVE"
                    Diag.generation = gen
                    Diag.ageMs = if (lastDataAt == 0L) -1L else System.currentTimeMillis() - lastDataAt
                    Thread.sleep(15)
                    continue
                }
                if (n < 0) {
                    diag("liblog 直读中断（code=$n），改用 logcat 子进程继续")
                    break
                }
                lastDataAt = System.currentTimeMillis()
                // 首读那一批是「开始采集之前就已经在 logd 缓冲里」的行：可以落盘、可以进前因环，
                // 但不进主窗口——否则窗口统计（oldest/newest/lag）全被旧行带偏。
                val first = firstBatch
                firstBatch = false
                LiblogReader.decode(buf, n) { prio, pid, tid, nanos, tag, msg, uid ->
                    emitNative(prio, pid, tid, nanos, tag, msg, uid, historical = first)
                }
            }
        } catch (t: Throwable) {
            if (running.get() && generation == gen) {
                diag("liblog 直读异常：${t.message ?: t.javaClass.simpleName}，改用 logcat 子进程")
            }
        }
        // 走到这里说明直读这条通道不行了：关句柄、标记不再试，并立刻把 logcat 拉起来
        runCatching { LiblogReader.close(handle) }
        nativeHandle = 0L
        // 直读这条路挂了就必须有人接上：只要引擎还在跑（不是被主动 stop），
        // 无条件标记 native 不可用并立刻切回 logcat 子进程。
        // 原来这里要求 !stale()，而 stale 也可能只是「被新的 spawn 抢了 token」，
        // 结果两边都不干活，窗口永远空着。
        if (Diag.exitWhy.isEmpty()) Diag.exitWhy = "loop-end:running=${running.get()} tok=${spawnToken.get()} my=$mySpawn gen=$gen"
        if (running.get()) {
            nativeDisabled = true
            diag("liblog 直读退出（${Diag.exitWhy}），切回 logcat 子进程")
            spawn(gen)
        }
    }

    private fun emitNative(
        prio: Int,
        pid: Int,
        tid: Int,
        nanos: Long,
        tag: String,
        msg: String,
        uid: Int = -1,
        historical: Boolean = false
    ) {
        scanned.incrementAndGet()
        // 每条都刷：原来只在空读分支刷，结果「一直在正常读」和「一次没读」在 status 上
        // 长得一模一样（全是 -1），据此下的结论会错。
        Diag.scanned = scanned.get()
        Diag.ageMs = if (lastDataAt == 0L) -1L else System.currentTimeMillis() - lastDataAt
        if (Diag.channel != "NATIVE" && Diag.channel != "BIN") Diag.channel = "LOGCAT"
        Diag.generation = generation
        // 服务端已经按 uid 过滤过，这里不能再叠一层本地 pid 名单：
        // 自授权通道下 ps 只能看到本应用的进程，而 logcat 子进程本身也是本应用 uid，
        // 于是 pidsFor 常给出一份「只有 shell/logcat 子进程、没有目标应用」的名单
        // （真机实测：target=dev.loglens(pid 25545)，名单却是 [1697, 1902]）。
        // 叠加过滤会把目标应用真正打出来的行全部丢掉——窗口里只剩 App 自己直插的诊断行，
        // 看起来就是「单应用模式一条日志都抓不到」。
        val acceptAll = globalMode || (serverUidFilter && !nativeMode)
        // liblog 直读拿得到条目的 logged uid（v2+ 帧头的 euid），所以在单应用模式下
        // 不必知道目标进程号也能筛：uid 对上就收。这是自授权通道能工作的唯一判据——
        // 真机实测（HONOR AAP-AN00 / Android 17）只有本进程 READ_LOGS 时 `ps` 看不见别的应用，
        // pidSet 恒空，于是直读 2 秒扫了 104 万行、窗口里一条目标行都没有。
        val uidMatch = targetUid > 0 && uid == targetUid
        if (historical) Diag.historicalRows++
        if (uidMatch && !historical) Diag.targetUidSeen = true
        // 非 liblog 直读（logcat 子进程的 threadtime 文本 / -B 二进制帧解析）拿不到条目自带的 uid，
        // 每行 uid 都是 -1，于是 uidMatch 恒 false、target_uid_seen 恒 false，
        // 看起来像「目标应用一次都没出现过」。真机 1.6.113 实测就是这样。
        // 这种通道下唯一可靠的判据是 pid 归属：pid 在目标 pid 名单里就算见过目标。
        if (!nativeMode && !uidMatch && !historical && targetUid > 0 && pidSet.contains(pid)) {
            Diag.targetUidSeen = true
        }
        // uid 分布采样：只统计、不参与过滤，状态里能直接读出「读到的 uid 长什么样」。
        // 整机模式原来整块跳过，于是 status 的 uid_diag 是「-」，排查时没有任何分布可看
        //（实测整机 20 秒 141924 行、uid_diag 却只有一个横杠）。
        // 非直读通道没有 uid 可统计，直接写明原因，别让 uid_diag 一直是一个横杠。
        run {
            if (nativeMode) {
                uidHist[uid]?.incrementAndGet() ?: runCatching { uidHist[uid] = java.util.concurrent.atomic.AtomicInteger(1) }
                val n = scanned.get()
                if (n % 200L == 0L || n == 1L) Diag.uidDiag = uidHistLine()
            } else if (Diag.uidDiag == "-") {
                Diag.uidDiag = "无（logcat 文本/二进制通道不带 uid 字段，按 pid 判归属）"
            }
        }

        // 时间戳值域闸门：sec 落在 2020 之前或比现在还晚一天以上，就是解码错位/别的缓冲结构混进来的行，
        // 直接丢。留它们的话窗口统计会变成 1970 / 2031 这种不可能值，调用方据此判断必然错。
        val sec = nanos / 1_000_000_000L
        if (sec < MIN_PLAUSIBLE_SEC || sec > System.currentTimeMillis() / 1000L + 86_400L) {
            Diag.timeJunk++
            return
        }
        // pid<=0 的条目一律丢：pid 为 0 说明这条要么是内核侧写的、要么解析没拿到 pid，
        // 两种情况下都无法确认它属于目标应用。原来是 `pid > 0 && !contains` 才丢，
        // 于是 pid=0 的条目全部绕过过滤 —— 真机 ver1.6.72 抓未运行的应用时 pids=0、
        // 窗口却残留 8 行 I/LogLens，就是这个漏洞漏进来的。
        if (!acceptAll && !uidMatch && !pidSet.contains(pid)) return

        lastEntryNanos = nanos
        val level = when (prio) {
            2 -> LogLevel.VERBOSE
            3 -> LogLevel.DEBUG
            4 -> LogLevel.INFO
            5 -> LogLevel.WARN
            6 -> LogLevel.ERROR
            7 -> LogLevel.FATAL
            else -> LogLevel.DEBUG
        }
        val time = EpochClock.format(nanos)

        // logd 里一行正文可能带换行（native crash / ANR 现场）：按文本路径的习惯拆成续行，
        // 不然一条会在列表里撑出多行，折叠与跳过逻辑都对不上
        val nl = msg.indexOf('\n')
        if (nl < 0) {
            emit(
                LogEntry(
                    id = AppGraph.logs.nextId(),
                    time = time,
                    pid = pid,
                    tid = tid,
                    level = level,
                    tag = tag,
                    message = msg,
                    isCrash = LogcatParser.isCrash(level, msg),
                    isHistorical = historical,
                    // 单行是最常见的一支：原来这里漏了 uid，窗口里 99% 的行 uid 恒为 -1，
                    // 于是 `package:` 按 uid 反查包名永远查不到 → 又是假否定。必须带上。
                    uid = uid
                )
            )
            return
        }
        msg.split('\n').forEachIndexed { idx, line ->
            if (idx == 0) {
                emit(
                    LogEntry(
                        id = AppGraph.logs.nextId(),
                        time = time,
                        pid = pid,
                        tid = tid,
                        level = level,
                        tag = tag,
                        message = line,
                        isCrash = LogcatParser.isCrash(level, line),
                        isHistorical = historical,
                        uid = uid
                    )
                )
            } else {
                emit(
                    LogEntry(
                        id = AppGraph.logs.nextId(),
                        time = time,
                        pid = 0,
                        tid = 0,
                        // 续行跟着上面那条的级别走：`FATAL EXCEPTION` 之后的 `at ...` 全是 E，
                        // 记成 RAW(·) 会让 level:e 一条堆栈都筛不到
                        level = level,
                        tag = tag,
                        message = line,
                        isCrash = LogcatParser.isCrash(line),
                        isContinuation = true,
                        isHistorical = historical,
                        uid = uid
                    )
                )
            }
        }
    }

    /** events buffer 单独一条流：只保留 payload 里出现目标包名的事件（am_proc_start / wm_* 等） */
    private fun spawnEvents(gen: Int) {
        val args = arrayOf("logcat", "-b", "events", "-v", "threadtime")
        val proc = runCatching { ShellRunner.spawn(args) }.getOrNull() ?: run {
            Diag.eventsState = "failed"
            Diag.eventsWhy = "拉不起 logcat 子进程（root / Shizuku / 自授权都没给出可用通道）"
            diag("events 缓冲读取失败：Shizuku 拒绝创建进程，已跳过该缓冲")
            return
        }
        eventProcess = proc
        Diag.eventsState = "running"
        Diag.eventsWhy = ""
        Diag.eventsRaw = 0
        Diag.eventsKept = 0
        Diag.eventsBad = 0
        Diag.eventsWhite = 0
        Diag.eventsPkg = 0
        eventThread = Thread({ readEvents(proc, gen) }, "logcat-events").apply {
            isDaemon = true
            start()
        }
        diag("events 缓冲已接入：${args.joinToString(" ")}（仅保留与目标包名相关的事件）")
    }

    private fun readEvents(proc: Process, gen: Int) {
        val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8), 16 * 1024)
        // 不能用 contains：包名互为前缀（com.a / com.abc）时会把别人的事件也捞进来，
        // 所以要求包名两侧不是「标识符字符」，而不是任意子串命中
        val pkgHit = Regex("(?<![A-Za-z0-9_.])" + Regex.escape(packageName) + "(?![A-Za-z0-9_.])")
        // stderr 单独收着：logcat 被 logd 拒掉时 stdout 是一个字都没有，
        // 只盯着 stdout 的读循环会安静退出，看上去像「events 本来就没内容」。
        val errTail = StringBuilder()
        val errThread = Thread {
            runCatching { proc.errorStream.bufferedReader().useLines { lines ->
                lines.forEach { l -> if (errTail.length < 600) errTail.append(l).append('\n') }
            } }
        }.apply { isDaemon = true; name = "logcat-events-err" }
        errThread.start()
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (!running.get() || generation != gen) break
                if (line.isEmpty()) continue
                Diag.eventsRaw++
                // events 的 payload 形如 [0,4321,com.tencent.mm,u0a123,activity]，按包名筛即可
                val pkgOk = pkgHit.containsMatchIn(line)
                if (pkgOk) Diag.eventsPkg++
                // 整机模式就是「把所有系统事件都读出来」，再按包名筛等于把整机模式阉掉；
                // 单应用模式才要求事件里出现目标包名（包名是唯一可核对的身份线索）。
                if (!pkgOk && !globalMode) continue
                // events 里真正有排查价值的只有进程 / 窗口 / 审计这一小类，timeline 也只吃这些。
                // sysui_multi_action、input_focus、notification_* 都是高频 UI 噪音：
                // 整机模式下实测窗口 26 行全是 evt/*（I=26），main 里的 E/F 一条都进不来。
                // 白名单以外的直接丢，别再往内存窗口里灌。
                if (!(line.contains("am_") || line.contains("wm_") || line.contains("audit"))) continue
                Diag.eventsWhite++
                lastDataAt = System.currentTimeMillis()
                val entry = runCatching {
                    LogcatParser.parse(line, eventsClock) { AppGraph.logs.nextId() }
                }.getOrNull()
                if (entry != null) {
                    Diag.eventsKept++
                    emit(entry.copy(tag = "evt/" + entry.tag))
                } else {
                    Diag.eventsBad++
                }
            }
        } catch (t: Throwable) {
            if (running.get() && generation == gen) {
                diag("events 流中断：${t.message ?: t.javaClass.simpleName}")
            }
        } finally {
            val why = errTail.toString().trim().ifBlank {
                when {
                    Diag.eventsBad > 0 && Diag.eventsKept == 0L ->
                        "读到 ${Diag.eventsRaw} 行，但一行都没解析成日志条目（格式和 threadtime 对不上）"
                    Diag.eventsRaw == 0L -> "logcat 进程一起就退出，stdout 一个字都没有"
                    else -> "读到 ${Diag.eventsRaw} 行 events，白名单（am_/wm_/audit）命中 ${Diag.eventsWhite} 行、" +
                        "其中提到目标包名 ${Diag.eventsPkg} 行——没有可用的事件行"
                }
            }
            if (Diag.eventsState == "running") {
                Diag.eventsState = if (running.get() && generation == gen) "dead" else ""
                Diag.eventsWhy = why.take(300)
                diag("events 读线程退出：${Diag.eventsWhy}")
            }
        }
    }

    /** `logcat -B` 的二进制读线程：拆帧后直接走与直读相同的条目落地逻辑 */
    private fun readBinary(proc: Process, gen: Int, spawn: Long) {
        var frames = 0L
        var alive = true
        try {
            alive = LogcatBinaryFrames.decode(proc.inputStream) { prio, pid, tid, nanos, tag, msg ->
                if (!running.get() || generation != gen || spawn != spawnToken.get()) return@decode
                frames++
                lastDataAt = System.currentTimeMillis()
                emitNative(prio, pid, tid, nanos, tag, msg)
            }
        } catch (t: Throwable) {
            alive = false
            if (running.get() && generation == gen) {
                diag("二进制流读取中断：${t.message ?: t.javaClass.simpleName}")
            }
        }
        if (!running.get() || generation != gen || spawn != spawnToken.get()) return

        // 一帧都没认出来，或者帧头不认识：这台机器的 logcat 不适合 -B，退回文本模式重来
        if (!alive || frames == 0L) {
            binaryLogcat = false
            diag(
                if (frames == 0L) "logcat -B 没有输出可识别的条目，回退到 threadtime 文本模式"
                else "logcat -B 的条目格式不可识别，回退到 threadtime 文本模式"
            )
            spawn(gen)
        }
    }

    private fun readStdout(proc: Process, gen: Int, spawn: Long) {
        val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8), 32 * 1024)
        var lastTime = ""
        var lastTag: String? = null
        // 续行（堆栈 `at ...` / `Caused by:`）本身没带级别，过去统一记成 RAW(·)，
        // 于是 `level:e` 筛不到堆栈行、级别统计里冒出一坨 `·`。
        // 续行天然属于它上面那条记录，级别跟着上一行走。
        var lastLevel = LogLevel.RAW
        var lastAccepted = false
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (!running.get() || generation != gen || spawn != spawnToken.get()) break
                if (line.isEmpty()) continue

                lastDataAt = System.currentTimeMillis()
                scanned.incrementAndGet()

                // 单行解析失败绝不允许打断整条流
                try {
                    val pid = fastPid(line)
                    // 服务端已按 uid 过滤、且拿不到进程表时不能再按 pid 掐掉，否则会把日志全丢；
                    // 全量模式同理：整机镜像，pid 过滤一律不生效
                    val acceptAll = globalMode || (serverUidFilter && !nativeMode)
                    if (pid > 0) {
                        val accept = acceptAll || pidSet.contains(pid)
                        lastAccepted = accept
                        if (!accept) continue
                        val entry = LogcatParser.parse(line, stdoutClock) { AppGraph.logs.nextId() }
                        if (entry != null) {
                            lastTime = entry.time
                            lastTag = entry.tag
                            lastLevel = entry.level
                            emit(entry)
                        } else {
                            // 解析失败也要把原始行吐出去，绝不吞日志
                            emit(
                                LogEntry(
                                    id = AppGraph.logs.nextId(),
                                    // 原来把整行前 18 个字符当时间塞进 time 字段，
                                    // 于是 `02:03:24` 这种半截串进了列表，还排在最老的一行上。
                                    // 行本身解析不出时间，就继承流里上一行的时间——它们在同一个流里，
                                    // 相差不会超过一跳；没有上一行才退回截取。
                                    time = lastTime.ifEmpty { line.take(18).trim() },
                                    pid = pid,
                                    tid = 0,
                                    level = LogLevel.RAW,
                                    tag = "",
                                    message = line,
                                    isCrash = LogcatParser.isCrash(line),
                                    isRaw = true
                                )
                            )
                        }
                        continue
                    }

                    // logcat 自己的分隔行
                    if (line.startsWith("---------") || line.startsWith("***")) {
                        lastAccepted = false
                        continue
                    }

                    val entry = LogcatParser.parse(line, stdoutClock) { AppGraph.logs.nextId() }
                    if (entry != null) {
                        if (entry.pid > 0 && pidSet.contains(entry.pid)) {
                            lastAccepted = true
                            lastTime = entry.time
                            lastTag = entry.tag
                            lastLevel = entry.level
                            emit(entry)
                        } else {
                            lastAccepted = false
                        }
                    } else if (lastAccepted) {
                        // 续行：带上一行的时间 / tag
                        emit(
                            LogEntry(
                                id = AppGraph.logs.nextId(),
                                time = lastTime,
                                pid = 0,
                                tid = 0,
                                level = lastLevel,
                                tag = lastTag ?: "",
                                message = line,
                                isCrash = LogcatParser.isCrash(line),
                                isContinuation = true
                            )
                        )
                    }
                } catch (t: Throwable) {
                    // 忽略单行异常
                }
            }
        } catch (t: Throwable) {
            if (running.get() && generation == gen) {
                diag("读取日志流中断：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun readStderr(proc: Process, spawn: Long) {
        runCatching {
            BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).useLines { lines ->
                for (line in lines) {
                    if (spawn != spawnToken.get()) break
                    stderrTail = (stderrTail + line + "\n").takeLast(1_500)
                }
            }
        }
    }

    private fun emit(raw: LogEntry) {
        // 闸门关着＝用户按了暂停：读线程照常从管道里取（否则 logcat 会因管道写满而卡死），
        // 但不入库、不落盘、不计命中。这样「继续」是瞬时的，也不需要新建 logd 会话（那个会弹授权框）。
        if (gateClosed) return
        // 唯一的「是不是回放」判定点：时间早于本次会话起点（留 2 秒容差）的行一律标历史。
        // 历史行照常落盘、进前因环、进 events/崩溃保留区，只是不进内存主窗口——
        // 否则窗口的 oldest/newest/span 会被几小时前的旧行带偏，而调用方正是拿这三个数判断采集是否正常。
        val entry = if (!raw.isHistorical && sessionStartMs > 0L) {
            val at = CrashEpisodes.parseTime(raw.time)
            if (at > 0L && at < sessionStartMs - 2000L) raw.copy(isHistorical = true) else raw
        } else {
            raw
        }
        matched.incrementAndGet()
        restartCount.set(0)
        listener.onEntry(entry)
    }

    /** 判定日志通路被封：把结论写进日志列表并通知界面给引导 */
    private fun markBlocked(honorHuawei: Boolean) {
        if (apBlocked) return
        // 先看引擎自己有没有在真的收日志。真机实测（HONOR AAP-AN00 / Android 17）：
        // 单应用模式下窗口按 uid 过滤、目标不打日志，窗口里只剩本应用写的几行诊断，
        // 此时「探针没读回来」根本不能推出「系统在丢日志」——同一时刻整机模式
        // 12 秒读了 96 万行。真被丢的时候 scanned 几乎不涨、matched 也不涨。
        val flowing = matched.get() >= 50 || Diag.scanned >= 5_000
        if (flowing) {
            diag(
                "通路自检没读回探针，但引擎已在正常收日志（已读 ${Diag.scanned} 行 / 入库 ${matched.get()} 行），" +
                    "按通道可用处理，不判为被系统限制"
            )
            return
        }
        apBlocked = true
        val hint = if (honorHuawei) {
            "检测到本机为荣耀/华为机型且日志通道被系统限制：请拨号输入 ${DeviceLogGuard.ENGINEER_CODE}" +
                " → 后台设置 → LOG设置 / AP LOG设置 → 打开 AP日志，然后重新开始捕获"
        } else {
            "日志通道被系统限制：写入的探针日志无法读回，系统正在丢弃或加密日志输出"
        }
        dev.loglens.data.AppGraph.logChannelBlockHint = hint
        diag(hint)
        runCatching { listener.onLogChannelBlocked(hint) }
    }

    /** 把引擎内部状态以日志条目形式暴露到界面上，便于用户反馈问题 */
    private fun diag(text: String) {
        // 这里原来只格式到秒：diag 写出来的行时间戳就是 `02:03:24`，
        // 无日期无毫秒，和正牌日志行（`2026-12-31 02:03:24.814`）不是一个格式。
        // 实测单应用模式窗口里最老那行正好是 diag，于是 status 的 window_oldest_time
        // 显示成 `02:03:24`，下游 parseTime 解析不出。产生点就该给全。
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        runCatching {
            listener.onEntry(
                LogEntry(
                    id = AppGraph.logs.nextId(),
                    time = stamp,
                    pid = 0,
                    tid = 0,
                    level = LogLevel.INFO,
                    tag = "LogLens",
                    message = text
                )
            )
        }
    }

    private fun stderrNote(): String {
        val err = stderrTail.trim()
        return if (err.isEmpty()) "" else " · stderr: ${err.take(300)}"
    }

    /**
     * 取 threadtime 行首的 pid：跳过「日期 时间」两个字段后紧跟的就是 pid。
     * 兼容 2 位年份（10-27）与 4 位年份（2026-10-27）两种格式。
     */
    private fun fastPid(line: String): Int {
        val n = line.length
        var i = 0
        // 跳过日期
        while (i < n && line[i] != ' ') i++
        while (i < n && line[i] == ' ') i++
        // 跳过时间
        while (i < n && line[i] != ' ') i++
        while (i < n && line[i] == ' ') i++
        var value = 0
        var digits = 0
        while (i < n && line[i] in '0'..'9') {
            value = value * 10 + (line[i] - '0')
            i++
            digits++
        }
        return if (digits in 1..8) value else 0
    }

    override fun stop() {
        running.set(false)
        // 这里不再 generation++：generation 是「启动新一代」的序号，而失效判定该用 spawnToken。
        // 两者混用的后果实测过——stop() 在 spawnNative 之后被执行一次，reader 手里那个 gen
        // 立刻过期，循环第一行就 break；回退条件 generation == gen 又不成立，
        // 于是既不读也不回退，引擎空转（status 里 channel=NATIVE native=1、
        // 但 scanned=-1 empty=-1，emitNative 一次没被调用）。
        // 让仍在读旧进程的线程和旧进程 exit 线程立刻失效
        spawnToken.incrementAndGet()
        runCatching { process?.destroy() }
        process = null
        runCatching { eventProcess?.destroy() }
        eventProcess = null
        val nh = nativeHandle
        nativeHandle = 0L
        // 先等 native 读线程从这一批里退出来再关句柄。
        // native 侧现在有槽锁兜底（读和关串行化），但 join 能保证关掉之后
        // 不会有线程再从这条流里取数据、也不会在下一次循环里撞上已关的句柄。
        // 排除自己：暂停可能就是从控制线程调过来的，别自己 join 自己。
        runCatching {
            outThread?.let { t -> if (t !== Thread.currentThread()) t.join(600) }
        }
        if (nh != 0L) runCatching { LiblogReader.close(nh) }
        runCatching { pidThread?.interrupt() }
        runCatching { watchThread?.interrupt() }
        pidThread = null
        watchThread = null
        outThread = null
        errThread = null
        eventThread = null
        eventRestart = 0
        // 停掉之后，Diag 里那套「这次是怎么读的」必须作废。
        // 原来这些字段只在 spawn() 里被重置，而 stop() 从来不清：于是真机实测
        // stop 之后 loglens_status 还回「channel=BIN … cmd=logcat -b main -b system -b crash
        // -B -T … --uid=10482 …」，同时 engine_running=false——
        // 一条已经不存在的命令还在描述「现在的读取方式」，而且 channel=BIN
        //（liblog 直读）跟那条 logcat 子进程命令本身就互斥。
        Diag.eventsState = ""
        Diag.eventsWhy = ""
        Diag.readBuffers = ""
        Diag.cmd = "-"
        Diag.pidCount = -1
        Diag.uidDiag = "-"
        uidHist.clear()
        Diag.channel = "-"
        Diag.generation = -1
        Diag.scanned = -1
        Diag.empty = -1
        Diag.ageMs = -1
        Diag.nativeHandle = -1
        Diag.enter = 0
        Diag.exitWhy = ""
    }
}
