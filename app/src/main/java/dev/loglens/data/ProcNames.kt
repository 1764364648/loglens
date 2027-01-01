package dev.loglens.data

import dev.loglens.shizuku.ShellRunner

/**
 * pid → 进程名快照。
 *
 * logcat 只给 pid/tid，不给进程名。要让 `package:` `process:` 这类查询有东西可比，
 * 就得先有一张 pid 表。这张表由 Shizuku shell 拉 `ps` 生成，几秒内过期也无所谓——
 * 过滤是给人看日志用的，不是拿来做进程审计。
 *
 * 普通 class，实例由 [AppGraph] 注入；`ps` 的取数方式从构造参数进（默认就是 Shizuku shell），
 * 测试里换成固定输出即可验证解析与过期逻辑，不必起设备。
 */
class ProcNames(
    private val exec: (String, Long) -> ShellRunner.Result = { cmd, timeout ->
        // 必须用「强制 shell 身份」的那条：普通 exec 先以 App 身份跑 ps，
        // 成功（退出码 0，只是**只列得出本应用**）就返回，永远退不到 Shizuku。
        // 那张表里没有一个别的应用，`package:` 过滤就恒为假否定。
        ShellRunner.execAsShell(cmd, timeout)
    }
) {

    @Volatile
    private var table: Map<Int, String> = emptyMap()

    /**
     * 本应用自己的 pid → 包名。
     *
     * 自授权通道下 `ps` 以本应用 uid 跑，Android 10+ 只列得出自己那一个进程，
     * 于是 `ps` 表要么只有自己、要么直接失败——`package:` / `process:` 这两个过滤项
     * 就恒为 false。实测 `package:dev.loglens` 0 命中，而同一时刻 `pid:20994` 有 4 行，
     * 属于「假否定」：查询条件本身是成立的，只是 pid→包名这张表是空的。
     * 本应用的 pid 和包名一定是知道的（不依赖任何权限），所以至少要把这一条钉进表里。
     */
    @Volatile
    private var selfMap: Map<Int, String> = emptyMap()

    @Volatile
    var updatedAt: Long = 0L
        private set

    /**
     * 钉住本应用某一代进程。pid 会随进程重建变化，**旧 pid 不丢**：
     * 重启之后内存窗口里还留着上一代进程写的行，那些行的 pid 是老的，
     * 只钉当前 pid 的话 `package:dev.loglens` 查不出它们，假否定照旧。
     */
    fun bindSelf(pid: Int, packageName: String) {
        if (pid <= 0 || packageName.isBlank()) return
        val cur = selfMap
        if (cur[pid] == packageName) return
        val next = LinkedHashMap<Int, String>(cur.size + 1)
        next.putAll(cur)
        next[pid] = packageName
        // 只留最近 64 代，防止长时间运行无限增长
        selfMap = if (next.size > 64) {
            next.entries.drop(next.size - 64).associate { it.key to it.value }
        } else {
            next
        }
    }

    /** ps 表加上本应用的每一代进程。表里有就不重复写。 */
    fun snapshot(): Map<Int, String> {
        val base = table
        val self = selfMap
        if (self.isEmpty()) return base
        val merged = HashMap<Int, String>(base.size + self.size)
        merged.putAll(base)
        // 本应用自己的名字以 bindSelf 为准（ps 表里可能是 truncated 的进程名）
        merged.putAll(self)
        return merged
    }

    /** 表里到底有多少条「不是本应用自己」的进程名。0 就说明 `package:` 只能匹配本应用。 */
    fun foreignCount(): Int {
        val self = selfMap
        return table.count { (k, _) -> !self.containsKey(k) }
    }

    fun nameOf(pid: Int): String? = snapshot()[pid]

    fun isStale(ttlMs: Long = 15_000L): Boolean =
        table.isEmpty() || System.currentTimeMillis() - updatedAt > ttlMs

    /** 拉一次 ps 表。失败保留旧表，不清空，避免过滤条件突然全空。 */
    fun refresh(): Boolean {
        val text = runCatching { exec("ps -A -o PID,NAME", 8_000L) }.getOrNull()
            ?.takeIf { it.code == 0 }
            ?.stdout
            ?.takeIf { it.isNotBlank() }
            ?: runCatching { exec("ps -A", 8_000L) }.getOrNull()
                ?.takeIf { it.code == 0 }
                ?.stdout
            ?: return false

        val parsed = parse(text)
        if (parsed.isEmpty()) return false
        table = parsed
        updatedAt = System.currentTimeMillis()
        return true
    }

    /** 兼容 `ps -A -o PID,NAME` 与老式 `ps -A`（USER PID PPID ... NAME）两种列序 */
    private fun parse(text: String): Map<Int, String> {
        val out = HashMap<Int, String>(256)
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("USER") || line.startsWith("PID")) continue
            val cols = line.split(Regex("\\s+"))
            if (cols.size < 2) continue
            val pid = cols[1].toIntOrNull() ?: cols[0].toIntOrNull() ?: continue
            val name = cols.last()
            if (name.isBlank()) continue
            out[pid] = name
        }
        return out
    }

    fun clear() {
        table = emptyMap()
        updatedAt = 0L
    }
}
