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
    private var inCrash = false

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
            // 崩溃头开启一段，后面的续行（堆栈体）跟着一起留；遇到普通行就收尾
            if (crash) {
                inCrash = true
                crashKeep.addLast(entry)
            } else if (inCrash && entry.isContinuation) {
                crashKeep.addLast(entry)
            } else if (inCrash) {
                inCrash = false
            }
            while (crashKeep.size > CRASH_KEEP_MAX) crashKeep.removeFirst()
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

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            pending.clear()
            crashKeep.clear()
            inCrash = false
            totalValue = 0
            crashValue = 0
        }
    }
}
