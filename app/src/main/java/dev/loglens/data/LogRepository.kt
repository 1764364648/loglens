package dev.loglens.data

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * 全局日志仓库：环形缓冲 + 增量待消费队列。
 *
 * UI 侧不要每次全量刷新，而是周期性 [drain] 拿新增条目后插入列表头部，
 * 这样 LazyColumn 只做增量 diff，高频日志也不会 ANR。
 *
 * 这里是普通 class 而不是 object：实例由 [AppGraph] 注入，测试里可以 new 一个干净的仓库，
 * 不必在用例之间手工清静态状态。
 */
class LogRepository(private val defaultCapacity: Int = 5000) {

    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>()
    private val pending = ArrayList<LogEntry>()

    /**
     * 崩溃段保留区：崩溃是这里最该留住的东西，不能跟普通行一起被环形缓冲滚掉。
     *
     * 实测到的坑：抓 160 万条时崩过 3 次，但崩溃段早在第 5000 行就被挤出 buffer，
     * 顶部写着「会话崩溃 3」，点「只看崩溃」却是 0 条——计数和列表两套口径互相打脸。
     * 所以崩溃头 + 它的续行单独留一份（只按崩溃量淘汰，与普通日志的滚动无关）。
     */
    private val crashKeep = ArrayDeque<LogEntry>()

    /**
     * events 缓冲单独留一份。
     *
     * 整机模式下主缓冲每秒几十万行，5000 行的滑动窗口只有几十毫秒的寿命：
     * 真机实测 events 线程 16 秒读到 651497 行、放进窗口 595 行，
     * 可窗口里一条 evt 都查不到——它们进来就被下一批 main 行冲掉了。
     * 于是 timeline 的「优先用窗口里的 evt 行」这条分支永远走不到，
     * 每次都退回实时 dump，`tag:evt/...` 也永远 0 命中。
     * 这里像崩溃保留区一样给 evt 一个自己的环，与主窗口的吞吐无关。
     */
    private val evtKeep = ArrayDeque<LogEntry>()

    /**
     * [crashKeep] 里已有行的**内容指纹**集合，用来挡住重复入队。
     *
     * 坑一：pause 再 resume、或者 stop 再 start 之后，logcat 会把同一段崩溃
     * 重新回放一遍。1.6.50 用「行 id」判重，实测证明这条判断是错的——
     * 回放出来的行是**重新解析出来的新条目，id 是新的**，于是同一段照样被再塞一次：
     * 暂停再继续一次，crash_rows_kept 201 → 402、crash_episodes 10 → 20，正好翻倍。
     * 判重键必须是行内容本身（时间 + 进程 + 线程 + tag + 消息），与 id 无关。
     */
    private val crashKeepFp = HashSet<Long>()

    /** 内容指纹：同一行无论被回放几次都算出同一个值 */
    private fun fpOf(e: LogEntry): Long {
        var h = 1125899906842597L
        h = 31 * h + e.time.hashCode()
        h = 31 * h + e.pid
        h = 31 * h + e.tid
        h = 31 * h + e.tag.hashCode()
        h = 31 * h + e.message.hashCode()
        return h
    }
    private var inCrash = false

    /**
     * 滚动前因环：不管界面看不看，最近 [PRE_RING_MAX] 行都留一份引用。
     *
     * 这里是为了崩溃时能往回捞「前因」。不能靠 [buffer] —— 熄屏/后台时 `uiVisible=false`
     * 根本不进 buffer，而崩溃恰恰常常发生在后台；也不能靠磁盘回读 —— 那要等分析时才 IO。
     * 只存引用不拷贝，200 条的量级可以忽略。
     */
    private val preRing = ArrayDeque<LogEntry>()

    /**
     * 崩溃上下文保留区：崩溃**前因**与崩溃之后紧接着的那一段。
     *
     * [crashKeep] 只有崩溃本体（头 + 堆栈），可模型判根因要的是「崩之前它走到哪一步」
     * 「崩之后系统做了什么」。这些原本是普通行，会跟 buffer 一起被挤出窗口，
     * 于是分析时只能发一个没有前因的裸堆栈。所以崩溃一出现就从 [preRing] 把前因捞出来固化，
     * 之后的 [TAIL_ROWS] 行也继续固化（ActivityManager 收尸、ANR 记录都紧跟在这段里）。
     */
    private val contextKeep = ArrayDeque<LogEntry>()
    private var tailLeft = 0

    /** 已固化到 [contextKeep] 的最大 id：连续崩溃时防止同一批前因重复入库 */
    private var contextHigh = 0L

    /**
     * 系统侧关键行保留区：真正的诱因常常不在被监控应用的 pid 里。
     *
     * ANR、被杀、内存不足这些证据都挂在 ActivityManager / lowmemorykiller 的 tag 上，
     * 抓一个刷屏应用时它们瞬间被淹掉。单独留一个小环，与应用的滚动无关。
     */
    private val sysKeep = ArrayDeque<LogEntry>()

    /**
     * 行号发号器。
     *
     * 原来走 `synchronized(lock) { ++seq }`：每一行日志在解析阶段就要拿一次仓库的全局锁，
     * 到 [add] 时再拿一次——两把锁串在热路径上，而 [add] 的锁里还在跑崩溃正则。
     * 发号本身只需要自增语义，用 [AtomicLong] 就够，且没有与其它字段的复合不变式。
     */
    private val seq = AtomicLong(0)

    private var totalValue = 0L

    /** 崩溃段最多留多少行：按崩溃量存，正常会话远达不到这个数 */
    private val CRASH_KEEP_MAX = 6000
    /** evt 保留区容量：events 已经过包名 + am_/wm_/audit 白名单，量很小，3000 条足够覆盖一段会话 */
    private val EVT_KEEP_MAX = 3000

    /** 前因环：崩溃时最多回头捞这么多行 */
    private val PRE_RING_MAX = 200
    private val CONTEXT_BEFORE = 40

    /** 崩溃之后还要固化多少行：够盖住堆栈体与紧随的收尸/ANR 记录 */
    private val TAIL_ROWS = 30
    private val CONTEXT_KEEP_MAX = 3000
    private val SYS_KEEP_MAX = 1200

    /**
     * 系统侧关键 tag。
     *
     * 只按 tag 判断、不扫 message：这是每行的热路径，160 万行时多次 substring 搜索
     * 是实打实的开销，而 ANR / 被杀 / 低内存的记录本来就都落在这几个 tag 上。
     */
    private val SYS_TAGS = hashSetOf(
        "ActivityManager", "ActivityTaskManager", "lowmemorykiller", "system_server",
        "Watchdog", "DEBUG", "libc", "Zygote", "InputDispatcher", "ANRHelper",
        "am_anr", "am_crash", "am_kill", "am_proc_died", "am_low_memory",
    )

    private var crashValue = 0

    @Volatile
    var capacity: Int = defaultCapacity

    data class Stats(val total: Long, val crashes: Int)

    fun nextId(): Long = seq.incrementAndGet()

    /**
     * 收一条日志。
     *
     * 这里刻意不写任何 StateFlow：每行都 `_version.value = ...` + `_stats.value = ...`
     * 等于每条日志两次并发原语写、两次收集器唤醒，而 UI 侧本来就是 160ms 批量取，
     * 中间值全被合并掉——纯浪费。计数只累加，UI 在自己的 tick 里读 [statsSnapshot]。
     *
     * 崩溃聚合（[CrashStats.record]，内部要跑 EXCEPTION 正则 + ConcurrentHashMap.compute）
     * 刻意放到锁**外**：缓冲区的锁是日志列队、UI 拉取的必经之路，正则不该占着它。
     * 代价是聚合与入队不再严格同序，但聚合只关心「同一签名累计了几次」，与顺序无关。
     */
    /**
     * @param uiVisible false = 只统计、只留崩溃段，不进 UI 缓冲（熄屏/后台时用）。
     *   落盘由调用方另外写，这里管的是「内存里有没有、界面要不要为它重组」。
     */
    fun add(entry: LogEntry, uiVisible: Boolean = true) {
        var crash = false
        synchronized(lock) {
            // 统计与 UI 无关：省电期间抓到的行照样要计入总数和崩溃次数
            totalValue++
            // 历史回放里的崩溃不算「会话崩溃」，否则一开始捕获就凭空多出几次
            if (entry.isLiveCrash) {
                crashValue++
                crash = true
            }
            if (uiVisible) {
                buffer.addLast(entry)
                while (buffer.size > capacity) buffer.removeFirst()
            }
            // 滚动前因环：与界面可见性无关，熄屏/后台也要能回头捞
            preRing.addLast(entry)
            while (preRing.size > PRE_RING_MAX) preRing.removeFirst()
            // evt 行单独留：主窗口再快也冲不掉它
            if (entry.tag.startsWith("evt/")) {
                evtKeep.addLast(entry)
                while (evtKeep.size > EVT_KEEP_MAX) evtKeep.removeFirst()
            }
            // 崩溃头开启一段，后面的续行（堆栈体）跟着一起留；遇到普通行就收尾
            if (crash) {
                tailLeft = TAIL_ROWS
                inCrash = true
                if (crashKeepFp.add(fpOf(entry))) crashKeep.addLast(entry)
                keepContextBeforeLocked(entry)
            } else {
                if (inCrash && entry.isContinuation) {
                    if (crashKeepFp.add(fpOf(entry))) crashKeep.addLast(entry)
                } else {
                    inCrash = false
                }
                // 崩溃之后紧跟的一段也算证据：堆栈末尾、收尸、ANR 记录都在这里
                if (tailLeft > 0) {
                    contextKeep.addLast(entry)
                    tailLeft--
                }
            }
            // 系统侧关键行单独留：跨进程诱因不看这些 tag 就永远看不到
            if (entry.tag in SYS_TAGS) {
                sysKeep.addLast(entry)
                while (sysKeep.size > SYS_KEEP_MAX) sysKeep.removeFirst()
            }
            while (crashKeep.size > CRASH_KEEP_MAX) {
                val gone = crashKeep.removeFirst()
                crashKeepFp.remove(fpOf(gone))
            }
            while (contextKeep.size > CONTEXT_KEEP_MAX) contextKeep.removeFirst()
            if (uiVisible) {
                pending.add(entry)
                if (pending.size > capacity) {
                    // 极端刷屏场景，丢弃待消费队列头部，避免内存膨胀
                    val drop = pending.size - capacity
                    pending.subList(0, drop).clear()
                }
            }
        }
        if (crash) CrashStats.record(entry)
    }

    fun drainPending(): List<LogEntry> = synchronized(lock) {
        if (pending.isEmpty()) return emptyList()
        val out = ArrayList(pending)
        pending.clear()
        out
    }

    /**
     * UI 初次挂载专用：在一次加锁内同时取走全量快照并清空待消费队列。
     *
     * 否则「seed = snapshot()」与「drainPending()」会返回同一批条目，
     * LazyColumn 的 key 重复会直接抛 IllegalArgumentException 把进程带走。
     *
     * @return 旧→新顺序（buffer 的写入顺序）
     */
    fun attach(): List<LogEntry> = synchronized(lock) {
        val out = ArrayList(buffer)
        pending.clear()
        out
    }

    fun snapshot(): List<LogEntry> = synchronized(lock) {
        ArrayList(buffer).also { it.reverse() }
    }

    /**
     * 最近 [limit] 条，按旧→新顺序返回。
     *
     * 注意 [snapshot] 返回的是新→旧；需要「最新 N 行」的调用方不要再用 takeLast，
     * 否则拿到的是缓冲区里最旧的一段（悬浮窗、崩溃快照曾因此显示错误内容）。
     */
    fun recent(limit: Int): List<LogEntry> = synchronized(lock) {
        if (limit <= 0 || buffer.isEmpty()) return emptyList()
        val n = minOf(limit, buffer.size)
        val out = ArrayList<LogEntry>(n)
        val it = buffer.descendingIterator()
        while (out.size < n && it.hasNext()) out.add(it.next())
        out.reverse()
        out
    }

    /**
     * 历史基数：整段落盘时那些「读过但没进内存」的条目数。
     *
     * 只加到 total 上，不进缓冲区——「总计」要反映真的读到过多少条，
     * 而内存里只保留最后几千行给界面。
     */
    fun primeBase(n: Long) {
        if (n <= 0L) return
        synchronized(lock) { totalValue += n }
    }

    fun statsSnapshot(): Stats = synchronized(lock) { Stats(totalValue, crashValue) }

    /** 内存里还留着的崩溃段（旧→新）。「只看崩溃」要能看到滚出主缓冲的那几次 */
    fun crashKept(): List<LogEntry> = synchronized(lock) { ArrayList(crashKeep) }

    /** evt 保留区（旧→新）。窗口被主缓冲冲掉后，timeline / search_logs 还能从这里看到事件行 */
    fun evtKept(): List<LogEntry> = synchronized(lock) { ArrayList(evtKeep) }

    /**
     * 给 AI 分析用的内存证据池（旧→新）：崩溃本体 + 崩溃前后上下文 + 系统侧关键行。
     *
     * 与 [crashKept] 分开：那个是「只看崩溃」列表的口径，必须只有崩溃行；
     * 这个是把前因、后果一起端给模型，混进列表反而会让界面失去过滤意义。
     */
    fun analysisPool(): List<LogEntry> = synchronized(lock) {
        if (crashKeep.isEmpty() && contextKeep.isEmpty() && sysKeep.isEmpty()) return emptyList()
        val map = LinkedHashMap<Long, LogEntry>(crashKeep.size + contextKeep.size + sysKeep.size)
        for (e in sysKeep) map[e.id] = e
        for (e in contextKeep) map[e.id] = e
        for (e in crashKeep) map[e.id] = e
        map.values.sortedBy { it.id }
    }

    /**
     * 崩溃前因固化：从 [preRing] 尾部往回取 [CONTEXT_BEFORE] 行。
     *
     * 用 [contextHigh] 水位去重，因为连续两次崩溃捞到的窗口会重叠；
     * id 是单调递增的，所以窗口内必然也是递增序，水位判断成立。
     */
    private fun keepContextBeforeLocked(head: LogEntry) {
        if (preRing.isEmpty()) return
        val picked = ArrayList<LogEntry>(CONTEXT_BEFORE)
        val it = preRing.descendingIterator()
        while (it.hasNext() && picked.size < CONTEXT_BEFORE) {
            val e = it.next()
            if (e.id == head.id) continue
            picked.add(e)
        }
        picked.reverse()
        for (e in picked) {
            if (e.id > contextHigh) {
                contextKeep.addLast(e)
                contextHigh = e.id
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            evtKeep.clear()
            pending.clear()
            crashKeep.clear()
            crashKeepFp.clear()
            contextKeep.clear()
            sysKeep.clear()
            preRing.clear()
            inCrash = false
            tailLeft = 0
            contextHigh = 0
            totalValue = 0
            crashValue = 0
        }
    }
}
