package dev.loglens.diag

import dev.loglens.shizuku.ShellRunner

/**
 * 资源分析：日志里看不出来的「谁在耗电、谁在占内存」。
 *
 * 全部走 `dumpsys`（shell 身份就够，不需要 root）：唤醒锁、Alarm、内存、电池、待机白名单。
 * 每一项都只在命中目标包名/uid 时才下结论，拿不到数据就直说拿不到，不编数字。
 */
object ResourceRepo {

    data class Section(
        val title: String,
        val found: Int,
        val conclusion: String,
        val body: String,
        /**
         * 这一段根本没取到（dumpsys 被权限挡了）。
         *
         * 必须和「取到了、命中 0 条」分开：原来只有 conclusion 里写「拿不到」，
         * 而标题照样打「命中 0 条」，读的人第一眼看到的是那个 0 —— 那就是把
         * 「不知道」当成「没有」。实测自授权通道下五个段全是这样。
         */
        val blocked: Boolean = false
    )

    /**
     * dumpsys 被权限挡掉时，stdout 里是错误文本而不是空串。
     *
     * 只看 `stdout.isBlank()` 会把「没有权限」当成「没有这条记录」——实测自授权下
     * `dumpsys deviceidle whitelist` 读不到，代码就断言「目标不在 Doze 白名单里
     * （息屏后会被限制后台）」，一个纯属编造的结论。
     */
    private fun blocked(r: ShellRunner.Result): Boolean {
        if (r.stdout.isBlank()) return true
        val t = r.stdout + "\n" + r.stderr
        return DENIED.any { t.contains(it, ignoreCase = true) }
    }

    private val DENIED = listOf(
        "Permission Denial", "can't dump", "not allowed to",
        "requires android.permission", "SecurityException",
        // SELinux 直接把 service_manager 的 find 掐掉时，dumpsys 打的是这两句，
        // 既不是 SecurityException 也不是 Permission Denial。实测（Android 13 ATD，
        // 自授权身份，pm grant DUMP 之后依然如此）：
        //   avc:  denied  { find } for name=meminfo ... tclass=service_manager
        //   Can't find service: meminfo
        // 漏掉它们，`blocked()` 就返回 false，于是把「拿不到」渲染成
        // 「唤醒锁 命中 0 条 · 当前没有目标的唤醒锁」——纯属编出来的结论。
        "Can't find service", "avc:  denied", "avc: denied", "denied {"
    )

    private const val BLOCKED_NOTE = "拿不到——当前通道没有 dumpsys 权限（自授权只能读日志），要这些数据需要 Shizuku 的 shell 身份或 root"

    fun snapshot(packageName: String, uid: Int): List<Section> {
        val appId = if (uid > 0) uid % 100_000 else -1
        val uidText = if (appId >= 0) "u0a$appId" else ""

        return listOf(
            wakeLocks(packageName, uidText),
            alarms(packageName),
            memory(packageName),
            battery(),
            doze(packageName)
        )
    }

    /**
     * 唤醒锁：`dumpsys power` 的 `Wake Locks: size=N` 段。
     * 行格式如 `PARTIAL_WAKE_LOCK  'xxx'  ACQ_CNT=12  PID=1234  UID=u0a321`，
     * 用包名或 uid 名去命中，拿不到就写「本次未命中」。
     */
    private fun wakeLocks(pkg: String, uidText: String): Section {
        val r = ShellRunner.exec("dumpsys power", 20_000)
        val body = StringBuilder()
        var found = 0
        var inBlock = false
        for (line in r.stdout.lineSequence()) {
            if (line.contains("Wake Locks: size=")) {
                inBlock = true
                body.append(line.trim()).append('\n')
                continue
            }
            if (inBlock) {
                if (line.isBlank()) break
                val hit = line.contains(pkg, ignoreCase = true) ||
                    (uidText.isNotBlank() && line.contains(uidText, ignoreCase = true))
                if (hit) {
                    found++
                    body.append("• ").append(line.trim()).append('\n')
                }
            }
        }
        val conclusion = when {
            blocked(r) -> BLOCKED_NOTE
            found > 0 -> "目标持有 $found 个唤醒锁，持有期间屏幕灭了也不睡"
            else -> "当前没有目标的唤醒锁（抓取那一刻）"
        }
        if (!blocked(r) && found == 0 && body.isEmpty()) body.append("（唤醒锁列表里没有目标包名/uid）")
        return Section("唤醒锁 Wake Locks", found, conclusion, body.toString().trim(), blocked(r))
    }

    /** Alarm：`dumpsys alarm` 里 Alarm Stats 段按包名过滤，看有没有高频唤醒 */
    private fun alarms(pkg: String): Section {
        val r = ShellRunner.exec("dumpsys alarm", 25_000)
        val body = StringBuilder()
        var found = 0
        var inStats = false
        for (line in r.stdout.lineSequence()) {
            if (line.contains("Alarm Stats") || line.contains("Pending alarm batches")) inStats = true
            if (!inStats) continue
            if (line.contains(pkg, ignoreCase = true)) {
                found++
                if (found <= 20) body.append("• ").append(line.trim()).append('\n')
            }
        }
        val conclusion = when {
            blocked(r) -> BLOCKED_NOTE
            found > 0 -> "统计段里命中 $found 条与目标相关的 alarm 记录（次数多说明被频繁唤醒）"
            else -> "本次统计段没有目标的 alarm 记录"
        }
        if (!blocked(r) && body.isEmpty()) body.append("（没有命中行）")
        return Section("定时唤醒 Alarm", found, conclusion, body.toString().trim(), blocked(r))
    }

    /** 内存：`dumpsys meminfo <pkg>` 头部 TOTAL PSS / Java Heap / Native Heap */
    private fun memory(pkg: String): Section {
        val r = ShellRunner.exec("dumpsys meminfo '$pkg'", 20_000)
        val keep = StringBuilder()
        var found = 0
        for (line in r.stdout.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("TOTAL PSS") || t.startsWith("TOTAL RSS") ||
                t.startsWith("Java Heap") || t.startsWith("Native Heap") ||
                t.startsWith("Code") || t.startsWith("Graphics") || t.startsWith("Views")
            ) {
                found++
                keep.append("• ").append(t).append('\n')
            }
            if (keep.length > 1600) break
        }
        val conclusion = when {
            blocked(r) -> BLOCKED_NOTE
            found > 0 -> "已取到目标的内存分段，重点看 TOTAL PSS 与 Java/Native Heap 是否持续涨"
            else -> "meminfo 里没有目标进程"
        }
        if (!blocked(r) && keep.isEmpty()) keep.append("（没有内存分段）")
        return Section("内存占用", found, conclusion, keep.toString().trim(), blocked(r))
    }

    /** 电池：温度/电量/充电状态，判断是不是发热降频引起的卡顿 */
    private fun battery(): Section {
        val r = ShellRunner.exec("dumpsys battery", 12_000)
        val keep = r.stdout.lineSequence()
            .map { it.trim() }
            .filter { l -> l.startsWith("level:") || l.startsWith("temperature:") || l.startsWith("status:") || l.startsWith("health:") }
            .joinToString("\n") { "• $it" }
        val conclusion = when {
            blocked(r) -> BLOCKED_NOTE
            keep.isBlank() -> "电池接口有输出，但没有 level/temperature 字段（可能机型不支持）"
            else -> "温度字段单位是 0.1℃，比如 380 是 38℃"
        }
        // 没通道时不能补「（无输出）」：那读起来像「读到了，是空的」，实际根本没读到
        val body = when {
            blocked(r) -> ""
            keep.isBlank() -> "（dumpsys battery 有输出，但没有 level/temperature/status/health 字段，可能这台机型换了格式）"
            else -> keep
        }
        return Section("电池与温度", if (keep.isBlank()) 0 else 1, conclusion, body, blocked(r))
    }

    /** 待机白名单：目标是否被系统 Doze 限制 */
    private fun doze(pkg: String): Section {
        val r = ShellRunner.exec("dumpsys deviceidle whitelist", 12_000)
        if (blocked(r)) {
            return Section("待机限制 Doze", 0, BLOCKED_NOTE, "（没有读到白名单，不据此推断目标受不受限）", true)
        }
        val whitelisted = r.stdout.lineSequence().any { it.contains(pkg, ignoreCase = true) }
        val body = if (whitelisted) "• 目标在 Doze 白名单里" else "• 目标不在 Doze 白名单里（息屏后会被限制后台）"
        return Section(
            "待机限制 Doze",
            if (whitelisted) 1 else 0,
            if (whitelisted) "不在省电限制内" else "受 Doze 限制，后台任务会被推迟或杀掉",
            body
        )
    }
}
