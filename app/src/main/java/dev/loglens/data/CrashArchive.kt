package dev.loglens.data

/**
 * 崩溃存档：崩溃还在缓冲里时抄一份整段副本，滚出去之后仍然能分析。
 *
 * 为什么需要这一层：仓库是环形缓冲（只留最近几千行），日志一密，一次崩溃十几秒内就滚没了。
 * 此时顶部还写着「会话崩溃 3」，AI 却只在当前这几百行里找、找不到就说「没检测到崩溃」——
 * 用户看到的正是这两句自相矛盾的话。真实原因不是数据没有过，而是它已经滚出缓冲。
 *
 * 所以只要崩溃行还进过缓冲，就在当轮把它（含前置上下文）抄下来；AI 入口实时扫描落空时回落到这里。
 */
object CrashArchive {

    /** 留多少个事件。每个事件几十到几百行，20 个的量级对内存没有压力 */
    private const val MAX_EPISODES = 20

    /** 单次事件最多抄多少行：异常栈偶尔几千行，全抄进来会把整段上下文之外的内容也吞掉 */
    private const val MAX_EPISODE_LINES = 400

    private val lock = Any()
    private val hits = ArrayList<Hit>()

    /**
     * 一条存档。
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

    /** 把一次扫描结果抄进存档。重复扫描到同一次崩溃不会重复占位。 */
    fun offer(episodes: List<CrashEpisode>, lines: List<LogEntry>) {
        if (episodes.isEmpty() || lines.isEmpty()) return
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
            }
            while (hits.size > MAX_EPISODES) hits.removeAt(0)
        }
    }

    /** 最新的一条存档；没有就返回 null */
    fun latest(): Hit? = synchronized(lock) { hits.lastOrNull() }

    fun size(): Int = synchronized(lock) { hits.size }

    fun clear() {
        synchronized(lock) { hits.clear() }
    }
}
