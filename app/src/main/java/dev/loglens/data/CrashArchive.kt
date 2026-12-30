package dev.loglens.data

import java.io.File
import java.util.concurrent.Executors

/**
 * 崩溃存档：崩溃还在缓冲里时抄一份整段，滚出缓冲、甚至 App 重启之后仍然能分析。
 *
 * 为什么需要这一层：仓库是环形缓冲（只留最近几千行），日志一密，一次崩溃十几秒内就滚没了。
 * 此时顶部还写着「会话崩溃 3」，AI 却只在当前这几百行里找、找不到就说「没检测到崩溃」——
 * 用户看到的正是这两句自相矛盾的话。真实原因不是数据没有过，而是它已经滚出缓冲。
 *
 * 两层：内存里留最近几次（点 AI 立刻可用，不用读盘），同时每条崩溃单独落一个文件
 * （`filesDir/crash-archive/`），App 重启后还在，能单独拿出来看、发给别人、交给 AI。
 */
object CrashArchive {

    const val DIR_NAME = "crash-archive"

    /** 内存里留多少个事件。每个事件几十到几百行，20 个的量级对内存没有压力 */
    private const val MAX_EPISODES = 20

    /** 磁盘上留多少个文件：一条崩溃一个文件，超出删最旧的 */
    const val MAX_FILES = 50

    /** 单次事件最多抄多少行：异常栈偶尔几千行，全抄进来反而冲淡上下文 */
    private const val MAX_EPISODE_LINES = 400

    private val lock = Any()
    private val hits = ArrayList<Hit>()

    /** 落盘走单线程：这条路径在 160ms 刷新循环里，不能做同步 IO */
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "crash-archive-writer").apply { isDaemon = true }
    }

    /** 已经写过盘的事件键，避免同一崩溃被重复扫描时反复写文件 */
    private val written = HashSet<String>()

    /**
     * 一条内存存档。
     *
     * [lines] 与 [episode] 是同一坐标系：episode 的 from/to/headIdx 已经平移成相对 [lines] 的下标，
     * 这样交给 `LogSegment.buildEpisode` 时不必再关心它原本来自哪份列表。
     */
    data class Hit(
        val sig: String,
        val title: String,
        val time: String,
        val pid: Int,
        val lines: List<LogEntry>,
        val episode: CrashEpisode
    )

    /** 磁盘上的一条存档，只带元信息，行内容按需再读 */
    data class Snapshot(
        val file: File,
        val sig: String,
        val time: String,
        val lineCount: Int,
        val sizeBytes: Long
    )

    /**
     * 把一次扫描结果抄进存档。
     *
     * @param dir 不为空时同时落盘（一条崩溃一个文件）；传 null 只留内存
     */
    fun offer(episodes: List<CrashEpisode>, lines: List<LogEntry>, dir: File? = null) {
        if (episodes.isEmpty() || lines.isEmpty()) return
        val toWrite = ArrayList<Pair<String, List<LogEntry>>>()
        synchronized(lock) {
            for (ep in episodes) {
                if (ep.from < 0 || ep.to > lines.lastIndex || ep.headIdx !in ep.from..ep.to) continue
                if (hits.any { it.sig == ep.sig && it.time == ep.time && it.pid == ep.pid }) continue
                val to = minOf(ep.to, ep.from + MAX_EPISODE_LINES - 1)
                if (to < ep.headIdx) continue
                val slice = lines.subList(ep.from, to + 1).toList()
                if (slice.isEmpty()) continue
                val local = ep.copy(
                    from = 0,
                    to = slice.lastIndex,
                    headIdx = (ep.headIdx - ep.from).coerceIn(0, slice.lastIndex)
                )
                hits.add(Hit(ep.sig, ep.title, ep.time, ep.pid, slice, local))
                val key = "${ep.sig}|${ep.time}|${ep.pid}"
                if (dir != null && written.add(key)) toWrite.add(key to slice)
            }
            while (hits.size > MAX_EPISODES) hits.removeAt(0)
        }
        if (dir != null && toWrite.isNotEmpty()) {
            writer.execute { toWrite.forEach { (key, slice) -> runCatching { writeOne(dir, key, slice) } } }
        }
    }

    /**
     * 清掉历史版本「把 `Force finishing activity` 当崩溃」写下的存档。
     *
     * 那条已经不是崩溃头了（AM 主动结束 Activity，切后台就可能出现），但旧文件留在磁盘上，
     * 会让「今日崩溃」永远比实际多几次。样本 + 内存记录一起清。
     */
    fun purgeForceFinishing(dir: File) {
        synchronized(lock) { hits.removeAll { it.sig.contains("Force finishing activity", true) } }
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return
        for (f in all) {
            val head = runCatching { f.useLines { it.firstOrNull() } }.getOrNull() ?: continue
            if (head.contains("Force finishing activity", ignoreCase = true)) {
                runCatching { f.delete() }
            }
        }
    }

    /** 最新的一条内存存档；没有就返回 null */
    fun latest(): Hit? = synchronized(lock) { hits.lastOrNull() }

    fun size(): Int = synchronized(lock) { hits.size }

    /** 清掉内存与磁盘两边的存档 */
    fun clear(dir: File? = null) {
        synchronized(lock) {
            hits.clear()
            written.clear()
        }
        dir?.listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** 磁盘上已有的存档，新的在前 */
    fun files(dir: File): List<Snapshot> {
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return emptyList()
        return all.sortedByDescending { it.name }
            .mapNotNull { f ->
                val head = runCatching { f.useLines { it.firstOrNull() } }.getOrNull() ?: return@mapNotNull null
                if (!head.startsWith("# ")) return@mapNotNull null
                val meta = head.removePrefix("# ").split('\u0001').associate {
                    val i = it.indexOf('=')
                    if (i <= 0) "" to "" else it.substring(0, i) to it.substring(i + 1)
                }
                Snapshot(
                    file = f,
                    sig = meta["sig"].orEmpty().ifBlank { "崩溃" },
                    time = meta["time"].orEmpty(),
                    lineCount = meta["lines"]?.toIntOrNull() ?: 0,
                    sizeBytes = f.length()
                )
            }
    }

    /** 把一条存档读回成行；解析不出来就返回空列表，不抛给界面 */
    fun load(file: File): List<LogEntry> = try {
        var id = 0L
        val out = ArrayList<LogEntry>()
        file.useLines { seq ->
            for (raw in seq) {
                if (raw.startsWith("# ") || raw.isBlank()) continue
                // time|level|pid|tag|message，message 里允许出现 |
                val p = raw.split('|', limit = 5)
                if (p.size < 5) continue
                // 旧存档里的时间戳可能是无年份的 MM-dd（liblog 直读路径曾经丢年份），
                // 读回时补齐，免得回放出来的行和现采的行格式不一样、排序/比较错位。
                val t0 = p[0].trim()
                val time = if (t0.length > 18) t0 else {
                    val ms = CrashEpisodes.parseTime(t0)
                    if (ms > 0) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                        .format(java.util.Date(ms)) else t0
                }
                out.add(
                    LogEntry(
                        id = ++id,
                        time = time,
                        pid = p[2].toIntOrNull() ?: 0,
                        tid = 1,
                        level = LogLevel.fromChar(p[1].firstOrNull() ?: 'I'),
                        tag = p[3],
                        message = p[4],
                        isCrash = out.isEmpty()
                    )
                )
            }
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }

    /** 由一条存档行构成「整段都是这次崩溃」的事件，直接可交给 buildEpisode */
    fun episodeOf(lines: List<LogEntry>, sig: String, time: String, pid: Int): CrashEpisode =
        CrashEpisode(
            from = 0,
            to = (lines.size - 1).coerceAtLeast(0),
            headIdx = 0,
            sig = sig.ifBlank { "崩溃" },
            kind = CrashEpisode.Kind.UNKNOWN,
            pid = pid,
            bodyLines = lines.size,
            repeats = 1,
            time = time
        )

    private fun writeOne(dir: File, key: String, slice: List<LogEntry>) {
        dir.mkdirs()
        val head = slice.firstOrNull() ?: return
        val stamp = System.currentTimeMillis()
        val safe = key.substringBefore('|').replace(Regex("[^A-Za-z0-9._$-]"), "_").take(60)
        val file = File(dir, "%013d-%s.log".format(stamp, safe))
        file.bufferedWriter().use { w ->
            // 头一行是元信息：标题、时间、行数都在这里一次读完，列表不必打开整个文件
            w.write(
                "# sig=${key.substringBefore('|')}\u0001kind=UNKNOWN\u0001pid=${head.pid}" +
                    "\u0001time=${head.time}\u0001lines=${slice.size}\n"
            )
            for (e in slice) {
                w.write(
                    listOf(
                        e.time,
                        e.level.letter,
                        e.pid.toString(),
                        e.tag.replace('|', '/'),
                        e.message.replace('\n', ' ')
                    ).joinToString("|")
                )
                w.write("\n")
            }
        }
        prune(dir)
    }

    private fun prune(dir: File) {
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return
        if (all.size <= MAX_FILES) return
        all.sortedBy { it.name }.take(all.size - MAX_FILES).forEach { runCatching { it.delete() } }
    }
}
