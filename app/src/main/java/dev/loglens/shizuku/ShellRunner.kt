package dev.loglens.shizuku

import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 以 Shizuku 提供的 shell 身份执行一次性命令。
 */
object ShellRunner {

    data class Result(val code: Int, val stdout: String, val stderr: String)

    /** 读日志的权限通道。顺序即优先级，越靠前越独立于 Shizuku 存活 */
    enum class Backend { ROOT, SELF_GRANT, SHIZUKU, NONE }

    private const val PERM_READ_LOGS = "android.permission.READ_LOGS"

    @Volatile
    private var appCtx: android.content.Context? = null

    @Volatile
    private var rootProbe: Boolean? = null

    /** 由 Application 调用。没有 context 时一切判断都退回「只用 Shizuku」 */
    fun init(context: android.content.Context) {
        appCtx = context.applicationContext
    }

    /** 本应用自己是否已拿到 READ_LOGS（用 Shizuku/root 跑过一次 `pm grant` 之后为 true） */
    fun hasSelfReadLogs(): Boolean {
        val c = appCtx ?: return false
        return runCatching {
            c.checkSelfPermission(PERM_READ_LOGS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /** 设备是否给了 root（su 可用且真能取到 uid=0）。探测一次就缓存 */
    fun rootAvailable(): Boolean {
        rootProbe?.let { return it }
        val ok = runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            text.contains("uid=0")
        }.getOrDefault(false)
        rootProbe = ok
        return ok
    }

    /**
     * 当前能用的最高通道。
     *
     * 为什么要有「自授权」这一级：Shizuku 被系统杀掉或手机重启后，采集会直接断流，
     * 直到用户再去无线调试里重新激活一次。而 `READ_LOGS` 一旦授给本包就跟着包走，
     * 之后即使 Shizuku 不在，普通 app 进程也能自己读 logcat。
     */
    fun backend(): Backend = when {
        // root 下即便没有 READ_LOGS 也能抓，排最前
        rootAvailable() -> Backend.ROOT
        hasSelfReadLogs() -> Backend.SELF_GRANT
        ShizukuHelper.isPermissionGranted() -> Backend.SHIZUKU
        else -> Backend.NONE
    }

    fun backendLabel(): String = when (backend()) {
        Backend.ROOT -> "root"
        Backend.SELF_GRANT -> "自授权 READ_LOGS"
        Backend.SHIZUKU -> "Shizuku"
        Backend.NONE -> "未授权"
    }

    /** 能否不经 Shizuku 直接在本进程里跑命令 */
    fun canRunLocally(): Boolean = rootAvailable() || hasSelfReadLogs()

    /**
     * 借一次 Shizuku（或 root）把 READ_LOGS 永久授给本包。
     *
     * 幂等：已授予直接返回 true。`pm grant` 对 development 权限有效，
     * Android 13+ 首次实际读日志时系统还会弹一次「允许访问所有设备日志」，
     * 同意之后就不再问。
     */
    fun selfGrantReadLogs(packageName: String): Boolean {
        if (hasSelfReadLogs()) return true
        val cmd = "pm grant '$packageName' $PERM_READ_LOGS"
        if (rootAvailable()) localExec("su -c \"$cmd\"", 15_000)
        shizukuExec(cmd, 15_000)
        return hasSelfReadLogs()
    }

    /**
     * 一次性命令。
     *
     * 关键修复（2026-10-27）：Shizuku 的 ShizukuRemoteProcess 在命令**毫秒级退出**时，
     * stdout 管道会在读线程真正调度起来之前就失效，读取抛 Bad file descriptor 被吞掉，
     * 结果是 `getprop` / `ps` / `logcat -d` / `logcat -g` 这类短命令**全部读到空串**。
     * 实测对照：耗时 1~3 秒的 `pm list packages` 输出正常，其余短命令全空；
     * 由此曾误判成「荣耀 AP 日志未开、系统在丢弃日志」，把用户往工程菜单上引，方向完全跑偏。
     *
     * 修法两条并用：
     * 1. 命令尾部挂 `sleep 0.6` 保活，保证进程存活到读线程读完（退出码原样透传）；
     * 2. 不先 waitFor，而是**以读线程读到 EOF 为准**，读完再取退出码，避免提前 destroy 把管道一起关掉。
     *
     * 包装方式用换行而不是 `{ cmd ; }`：`{}` 分组遇到命令里出现 `}` 会被提前闭合，
     * 整条命令静默跑成半截。换行拼接下，`$?` 取到的仍是上面那条命令的退出码，语义不变。
     * 调用方仍需保证命令自身不以换行结尾、不中途 `exit`。
     */
    fun exec(command: String, timeoutMs: Long = 12_000L): Result {
        if (canRunLocally()) return localExec(command, timeoutMs)
        return shizukuExec(command, timeoutMs)
    }

    /**
     * 本地执行：走本进程自己的 shell（root 或已自授 READ_LOGS 时可用）。
     * 不需要 Shizuku 那套「尾部 sleep 保活」的补丁，短命令直接读。
     */
    private fun localExec(command: String, timeoutMs: Long): Result {
        val process = runCatching {
            if (command.startsWith("su -c ")) {
                // root 通道：交给 su 再套一层 sh
                ProcessBuilder("su", "-c", command.removePrefix("su -c ").trim('"')).start()
            } else {
                ProcessBuilder("sh", "-c", command).start()
            }
        }.getOrNull() ?: return Result(-1, "", "本地 shell 启动失败")

        val out = StringBuilder()
        val err = StringBuilder()
        val outDone = CountDownLatch(1)
        val errDone = CountDownLatch(1)
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { it.forEach { l -> out.append(l).append('\n') } }
            } catch (t: Throwable) {
            } finally { outDone.countDown() }
        }.apply { isDaemon = true }.start()
        Thread {
            try {
                process.errorStream.bufferedReader().useLines { it.forEach { l -> err.append(l).append('\n') } }
            } catch (t: Throwable) {
            } finally { errDone.countDown() }
        }.apply { isDaemon = true }.start()

        var code = -1
        try {
            if (outDone.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                if (process.waitFor(2, TimeUnit.SECONDS)) code = process.exitValue()
            } else {
                runCatching { process.destroy() }
            }
        } catch (t: Throwable) {
            runCatching { process.destroy() }
        }
        runCatching { errDone.await(1, TimeUnit.SECONDS) }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        return Result(code, out.toString(), err.toString())
    }

    private fun shizukuExec(command: String, timeoutMs: Long): Result {
        val wrapped = "$command\n__sl_rc=\$?\nsleep 0.6\nexit \$__sl_rc"
        val process = ShizukuProcess.newProcess(arrayOf("sh", "-c", wrapped), null, null)
            ?: return Result(-1, "", "无法通过 Shizuku 创建进程")
        val out = StringBuilder()
        val err = StringBuilder()
        val outDone = CountDownLatch(1)
        val errDone = CountDownLatch(1)

        val outThread = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { out.append(it).append('\n') }
                }
            } catch (t: Throwable) {
                // 管道已关闭是正常收尾，不吞真实数据以外的异常
            } finally {
                outDone.countDown()
            }
        }.apply { isDaemon = true; name = "cmd-stdout" }

        val errThread = Thread {
            try {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { err.append(it).append('\n') }
                }
            } catch (t: Throwable) {
                // 同上
            } finally {
                errDone.countDown()
            }
        }.apply { isDaemon = true; name = "cmd-stderr" }

        outThread.start()
        errThread.start()

        var code = -1
        try {
            if (outDone.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                if (process.waitFor(2, TimeUnit.SECONDS)) code = process.exitValue()
            } else {
                runCatching { process.destroy() }
            }
        } catch (t: Throwable) {
            runCatching { process.destroy() }
        }

        runCatching { errDone.await(1, TimeUnit.SECONDS) }

        // 超时/中途异常时 out/err 读线程可能仍阻塞在管道上；显式关流让它们退出并释放 fd，
        // 否则 Shizuku 断连时会累积远端进程、文件描述符和读线程
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        runCatching { process.destroy() }
        runCatching { outThread.join(200) }
        runCatching { errThread.join(200) }

        return Result(code, out.toString(), err.toString())
    }

    /**
     * 直接拉起一个长驻子进程（stdout 由调用方读取）。
     *
     * 有 root 或已自授 READ_LOGS 时走本进程的 ProcessBuilder —— 这条通道不依赖
     * Shizuku 存活，Shizuku 被系统杀掉后采集仍能继续；否则退回 Shizuku。
     */
    fun spawn(args: Array<String>): Process? {
        if (canRunLocally()) {
            runCatching { ProcessBuilder(*args).start() }.getOrNull()?.let { return it }
        }
        return ShizukuProcess.newProcess(args, null, null)
    }

    /** 解析 `pm list packages -U` 得到 包名 -> uid */
    fun listPackageUids(): Map<String, Int> {
        val result = exec("pm list packages -U --user 0", 20_000)
        if (result.stdout.isEmpty()) return emptyMap()
        val map = HashMap<String, Int>(512)
        result.stdout.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("package:")) return@forEach
            val body = trimmed.removePrefix("package:")
            val parts = body.split(' ')
            val pkg = parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@forEach
            val uidPart = parts.firstOrNull { it.startsWith("uid:") } ?: return@forEach
            uidPart.removePrefix("uid:").toIntOrNull()?.let { map[pkg] = it }
        }
        return map
    }

    /**
     * 单包 uid，失败返回 null。
     *
     * 这里的 `| grep` 与 LogcatEngine 原则二「不做 host 侧 grep」不冲突：那条原则管的是
     * **日志行过滤**（怕 shell 引号和 `*:S` 这类 glob 在 sh -c 下失效），一次性 dumpsys
     * 元数据查询不在此列，管道在这里只是省传输量。
     * 包名一律按 sh 单引号包裹：合法包名里不会有引号，但拼命令时该有的边界要有。
     */
    fun uidOf(packageName: String): Int? {
        val r = exec("dumpsys package '$packageName' | grep -m 1 userId=", 10_000)
        val m = Regex("userId=(\\d+)").find(r.stdout)
        return m?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * 目标应用主进程 pid。按 skill 的取法用 `pidof -s`（-s 只取一个 pid，避免多开时拿到一串
     * 无法区分主从进程的 pid）；它只认主进程名，`包名:子进程` 取不到，所以仅作兜底，
     * 正式路径走 [pidsFor] 的 ps 表解析。
     */
    fun pidsOf(packageName: String): List<Int> {
        val r = exec("pidof -s '$packageName'", 6_000)
        val text = r.stdout.ifBlank { r.stderr }
        return text.split(' ', '\n')
            .mapNotNull { it.trim().toIntOrNull() }
            .distinct()
    }

    private val WHITESPACE = Regex("\\s+")
    private val PS_UID_NAME = Regex("^u(\\d+)_a(\\d+)$")

    /** 依次尝试能从 ps 拿到「完整进程名」的列组合，`NAME` 列会被 toybox 截断，故 ARGS 优先 */
    private fun psTable(): String {
        for (cmd in listOf("ps -A -o PID,UID,ARGS", "ps -A -o PID,UID,NAME", "ps -A")) {
            val text = exec(cmd, 8_000).stdout
            if (text.lineSequence().any { it.contains("PID") }) return text
        }
        return ""
    }

    /**
     * ps 的 UID 列可能给数字，也可能给用户名（u0_a123）。用户名换算式：
     * uid = userId * 100000 + 10000 + appId。
     */
    private fun parseUidColumn(text: String): Int? {
        text.toIntOrNull()?.let { return it }
        val m = PS_UID_NAME.find(text) ?: return null
        val user = m.groupValues[1].toIntOrNull() ?: return null
        val appId = m.groupValues[2].toIntOrNull() ?: return null
        return user * 100_000 + 10_000 + appId
    }

    /** 进程名匹配：`包名` 或 `包名:子进程`；ARGS 可能带路径与参数，先取首段再去目录 */
    private fun matchesProcessName(name: String, packageName: String): Boolean {
        val head = name.substringBefore(' ').substringAfterLast('/')
        return head == packageName || head.startsWith("$packageName:")
    }

    /**
     * 目标应用当前所有进程 pid，兼容多进程应用（微信、QQ 等）。
     *
     * 命中条件：进程名精确/前缀匹配，或 UID 与目标一致（同一 uid 的子进程全收）。
     * 名称来源优先 ARGS（不被截断），避免 `com.tencent.mm:push` 被 `NAME` 列截成 `com.tencent.mm:` 后漏判。
     */
    fun pidsFor(packageName: String, uid: Int): List<Int> {
        val out = LinkedHashSet<Int>(parsePsTable(psTable(), packageName, uid))
        if (out.isEmpty()) out.addAll(pidsOf(packageName))
        return out.toList()
    }

    /**
     * 纯解析：只吃 ps 的文本输出，不碰 Shizuku、不执行命令。
     * 抽出来是为了能在 JVM 单测里喂固定的 ps 输出——两种列格式的兼容、u0_a123 换算、
     * `包名:子进程` 的前缀匹配，这些逻辑一旦写错就是「日志一条都收不到」，不该只靠真机验。
     */
    internal fun parsePsTable(text: String, packageName: String, uid: Int): List<Int> {
        val out = LinkedHashSet<Int>()
        for (raw in text.lineSequence()) {
            val t = raw.trim().split(WHITESPACE)
            if (t.size < 2) continue

            val first = t[0].toIntOrNull()
            val pid: Int
            var uidCol: Int? = null
            val nameText: String
            if (first != null) {
                // 期望格式：PID UID NAME/ARGS
                pid = first
                uidCol = parseUidColumn(t.getOrNull(1).orEmpty())
                nameText = t.drop(2).joinToString(" ")
            } else {
                // 兜底格式：USER PID PPID ... NAME
                pid = t[1].toIntOrNull() ?: continue
                uidCol = parseUidColumn(t[0])
                nameText = t.last()
            }
            if (pid <= 1) continue

            val nameHit = nameText.isNotBlank() && matchesProcessName(nameText, packageName)
            val uidHit = uidCol != null && uid > 0 && uidCol == uid
            if (nameHit || uidHit) out.add(pid)
        }
        return out.toList()
    }

    /**
     * 探测设备 logcat 是否支持服务端 `--uid` 过滤。
     *
     * 只判断「选项是否被接受」，不做静默忽略判定：即使 ROM 接受参数却不生效，
     * 客户端仍会再按 pid 过滤一遍，等于双保险，不会把整机日志刷出来。
     */
    fun supportsUidFilter(uid: Int): Boolean {
        if (uid <= 0) return false
        val r = exec("logcat -d --uid=$uid -t 1 2>&1", 15_000)
        val text = (r.stdout + "\n" + r.stderr).lowercase()
        if (text.isBlank()) return false
        val rejected = listOf(
            "unknown option", "unrecognized option", "invalid option",
            "unexpected argument", "usage: logcat", "not supported"
        )
        return rejected.none { text.contains(it) }
    }
}
