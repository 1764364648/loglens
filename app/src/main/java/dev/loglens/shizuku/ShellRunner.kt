package dev.loglens.shizuku

import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 以 Shizuku / root / 自授权 READ_LOGS 三种身份执行命令。
 *
 * 三条通道的取舍见 [Backend]。这里的探测逻辑按各家 root 实现的真实行为写过一遍：
 * - Magisk：su 是 magisk 二进制的软链，走 socket 问 magiskd；v31.1 起**取消了授权弹窗**，
 *   没预先授权就立即拒绝（v30.7 及更早才会弹窗等你点）。
 * - KernelSU / APatch：su 由内核 hook `/system/bin/su`，**默认拒绝**，必须在管理器里授权，
 *   未授权时 execve 直接返回 ENOENT（表现为「没有 su」）。
 * 所以探测失败不能当终态缓存：用户去面具里点了允许，必须能马上重新测到。
 */
object ShellRunner {

    data class Result(val code: Int, val stdout: String, val stderr: String)

    /** 一次自授权的结果。detail 是给人看的原因，不是给程序判断用的 */
    data class GrantReport(val ok: Boolean, val via: Backend, val detail: String)

    /** 读日志的权限通道。顺序即优先级，越靠前越独立于 Shizuku 存活 */
    enum class Backend { ROOT, SELF_GRANT, SHIZUKU, NONE }

    private const val PERM_READ_LOGS = "android.permission.READ_LOGS"

    /**
     * DUMP：`dumpsys` 那一票命令（诊断页、资源分析）要的权限，和 READ_LOGS 是两条。
     * 同样是 `signature|privileged|development`，同样能被 `pm grant` 授予，
     * 所以一起授掉，诊断类功能也就不用再借 Shizuku。
     */
    private const val PERM_DUMP = "android.permission.DUMP"

    /** su 的候选位置：Magisk 在 /sbin 或 /debug_ramdisk（Android 11+），KernelSU/APatch 在 /system/bin，老 SuperSU 在 /system/xbin */
    private val SU_CANDIDATES = arrayOf(
        "su", "/system/bin/su", "/system/xbin/su", "/sbin/su",
        "/debug_ramdisk/su", "/su/bin/su"
    )

    @Volatile
    private var appCtx: android.content.Context? = null

    /** 探测结果。null 表示还没测过；失败也会缓存，但 [resetProbes] 或超时后会重测 */
    @Volatile
    private var rootProbe: Boolean? = null

    @Volatile
    private var rootProbeAt: Long = 0L

    /**
     * 上次探测时文件系统里到底有没有 su 二进制。
     * 这个区分决定失败后多久重测：连二进制都没有的机器，装 root 要重启或重挂 system，
     * 5 分钟内不可能冒出来；有二进制但被面具拒掉的，用户可能刚点了「允许」，60 秒就该再问。
     */
    @Volatile
    private var rootBinarySeen: Boolean = false

    /** 内存里这份 rootProbe 是否也落了盘（落了就能跨进程、跨重启复用） */
    @Volatile
    private var rootProbePersisted: Boolean = false

    /**
     * root 结果落盘，并绑「本次开机」。
     *
     * 依据是 Magisk 官方安装流程本身：patch image → flash → **重启**，
     * 模块也是刷入后重启才在 post-fs-data 挂载。也就是说 root 的有无只可能在重启后变，
     * 同一个开机周期内反复问纯属白耗电。
     *
     * 所以这里不再用 60 秒 / 5 分钟这类定时重测，而是「一次开机问一次」：
     * 重启后 bootKey 变了才会再探。另外留一个显式的「重新检测」入口给用户。
     */
    private val probePrefs: android.content.SharedPreferences?
        get() = appCtx?.getSharedPreferences("loglens_probe", android.content.Context.MODE_PRIVATE)

    private const val KEY_ROOT_OK = "root_ok"
    private const val KEY_ROOT_BOOT = "root_boot"

    /** 开机时刻的墙钟时间：开机后恒定，重启后变。不需要任何权限。 */
    private fun bootKey(): Long =
        System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()

    /** 探测成功时实际能用的那个 su 路径 */
    @Volatile
    private var rootSuPath: String? = null

    @Volatile
    private var rootFlavorCache: String? = null

    @Volatile
    private var selfProbe: Boolean? = null

    @Volatile
    private var selfProbeAt: Long = 0L

    @Volatile
    private var selfDumpProbe: Boolean? = null

    @Volatile
    private var selfDumpAt: Long = 0L

    /** 由 Application 调用。没有 context 时一切判断都退回「只用 Shizuku」 */
    fun init(context: android.content.Context) {
        appCtx = context.applicationContext
    }

    /** 清掉所有探测缓存：在用户去面具里授权、或在设置页点「重新检测」之后调用 */
    fun resetProbes() {
        rootProbe = null
        rootProbeAt = 0L
        rootBinarySeen = false
        rootProbePersisted = false
        runCatching {
            probePrefs?.edit()?.remove(KEY_ROOT_BOOT)?.remove(KEY_ROOT_OK)?.apply()
        }
        rootSuPath = null
        rootFlavorCache = null
        selfProbe = null
        selfProbeAt = 0L
        selfDumpProbe = null
        selfDumpAt = 0L
    }

    /** 本包是否拿到了某个权限（权限层面，不代表真的能用，见各自的探针） */
    private fun permissionGranted(perm: String = PERM_READ_LOGS): Boolean {
        val c = appCtx ?: return false
        if (runCatching {
                c.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        ) return true
        // READ_LOGS / DUMP 都是 signature|privileged 权限，普通应用 checkSelfPermission 永远 DENIED。
        // 自授权通道压根不走权限位，走的是 appops：logd 对 logdr 的准入、dumpsys 的准入都认 appops。
        // 只看权限位会让「自授权已生效」永远判成没授权 ——
        // spawn() 里 permits=false，于是 liblog 直读被永久跳过，一律退化成 logcat 子进程。
        // 实测后果：status 报 capturing / engine_running，但读端一次都没起（read_diag 全是 -1）。
        @Suppress("DEPRECATION")
        return runCatching {
            val ops = c.getSystemService(android.app.AppOpsManager::class.java) ?: return false
            val op = if (perm == PERM_READ_LOGS) "android:read_logs" else "android:dump"
            ops.checkOpNoThrow(op, android.os.Process.myUid(), c.packageName) ==
                android.app.AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    /** 公开版：诊断页文案要用 */
    fun readLogsGranted(): Boolean = permissionGranted(PERM_READ_LOGS)

    fun dumpGranted(): Boolean = permissionGranted(PERM_DUMP)

    /** 自授权通道的健康状态：用来在日志页挂「权限被收回」的提醒 */
    enum class Health { UNKNOWN, OK, DEGRADED, REVOKED }

    private val grantPrefs: android.content.SharedPreferences?
        get() = appCtx?.getSharedPreferences("loglens_selfgrant", android.content.Context.MODE_PRIVATE)

    /** 记一笔「这台机器上曾经授成功过」，之后权限位消失才能判成“被系统收回”而不是“没授过” */
    fun markSelfGrantEver(ever: Boolean = true) {
        runCatching { grantPrefs?.edit()?.putBoolean("ever", ever)?.apply() }
    }

    fun selfGrantEver(): Boolean = runCatching {
        grantPrefs?.getBoolean("ever", false) ?: false
    }.getOrDefault(false)

    /**
     * 定期复查自授权通道。
     *
     * - OK：权限在、探针也过；
     * - DEGRADED：权限位还在（checkSelfPermission 说 granted），但探针被挡——ROM 记了权限却不让读；
     * - REVOKED：以前授成功过，现在权限位没了——系统/ROM 收回了（卸载重装、清数据、闲置重置、OTA 都可能）；
     * - UNKNOWN：从没授过，或没初始化。
     */
    fun healthCheck(): Health {
        if (appCtx == null) return Health.UNKNOWN
        // 有 root / Shizuku 时采集不靠自授权，别去探它：Android 13 上探一次就弹一次系统弹窗
        if (rootAvailable() || shizukuReady()) {
            if (permissionGranted(PERM_READ_LOGS)) markSelfGrantEver(true)
            return Health.OK
        }
        // 只认权限位，不在这里跑 logcat：探针本身会触发 Android 13 的「允许访问一次」弹窗，
        // 而这条复查是每 20 秒一次的，跑了等于拿弹窗轰炸用户。权限位在就算通（会话级也算通），
        // 位没了才是真的被收回——这正是这提醒要抓的东西。
        val granted = permissionGranted(PERM_READ_LOGS)
        if (granted) {
            markSelfGrantEver(true)
            return Health.OK
        }
        return if (selfGrantEver()) Health.REVOKED else Health.UNKNOWN
    }

    /**
     * 用户主动点「重新检测」时才跑的深查：权限位在但真读一次被挡（会话没允许、ROM 拦）时判 DEGRADED。
     * 只在显式调用里用，不挂到轮询上。
     */
    fun deepCheck(): Health {
        val base = healthCheck()
        if (base != Health.OK) return base
        return if (hasSelfReadLogs()) Health.OK else Health.DEGRADED
    }

    /** 给界面用的短说明，不含技术词汇 */
    fun healthTitle(h: Health): String = when (h) {
        Health.REVOKED -> "日志权限被系统收回了"
        Health.DEGRADED -> "权限还在，但系统不让读日志"
        Health.OK -> "自授权正常"
        Health.UNKNOWN -> ""
    }

    fun healthDetail(h: Health): String = when (h) {
        Health.REVOKED ->
            "重装、清数据、ROM 闲置重置或系统升级都可能收回它。采集现在只能退回 Shizuku / root，点右边重新授权即可。"
        Health.DEGRADED ->
            "权限位是 granted，但真读一次还是被挡。Android 13 起多半是本次会话没在系统弹窗里点「允许访问一次」；也可能被国产 ROM 的权限监控挡住。点右边重试，仍不行就走 Shizuku / root。"
        Health.OK -> ""
        Health.UNKNOWN -> ""
    }

    /**
     * DUMP 是否**真能用**。
     *
     * 和 READ_LOGS 一样，只看 `checkSelfPermission` 会骗人：部分 ROM 记成 granted 但 dumpsys
     * 仍然回 `Permission Denial: can't dump`。探针跑一次最轻的 `dumpsys activity lastanr`。
     */
    fun hasSelfDump(): Boolean {
        if (!permissionGranted(PERM_DUMP)) return false
        selfDumpProbe?.let {
            if (it) return true
            if (System.currentTimeMillis() - selfDumpAt < 30_000L) return false
        }
        val r = runProcess(listOf("sh", "-c", "dumpsys activity lastanr"), 8_000)
        val ok = dumpProbeOk(r.code, r.stdout + '\n' + r.stderr)
        selfDumpProbe = ok
        selfDumpAt = System.currentTimeMillis()
        return ok
    }

    /** 纯文本判定，抽出来给单测：退出码 0 且没有 Permission Denial 才算这一级可用 */
    internal fun dumpProbeOk(code: Int, text: String): Boolean {
        if (code != 0) return false
        val low = text.lowercase()
        if (low.contains("permission denial")) return false
        if (low.contains("can't dump") || low.contains("cannot dump")) return false
        if (low.contains("requires android.permission")) return false
        return true
    }

    /**
     * 自授权通道是否**真能用**。
     *
     * 只查 `checkSelfPermission` 不够：不少 ROM（Flyme、部分 MIUI/ColorOS）会把权限记成 granted，
     * 但 logcat 照样被 logd 拒绝，采集会静默收不到任何行。所以这里再拿 `logcat -d` 探一次：
     * 退出码 0 且 stderr 里没有 denied/permission 才算通过。
     */
    /**
     * 上一次 READ_LOGS 实读探针的结论（给界面/自检直接用，别让调用方自己猜）。
     * 空串表示还没探过。
     */
    @Volatile
    private var selfProbeWhy: String = ""

    fun selfReadProbeWhy(): String = selfProbeWhy

    fun hasSelfReadLogs(): Boolean {
        if (!permissionGranted()) {
            selfProbeWhy = "权限位就不是 granted（appops 也不允许）"
            return false
        }
        selfProbe?.let {
            if (it) return true
            // 探针失败 30 秒内不重复跑：一次 logcat 探测要半秒到 6 秒，别在界面上反复触发
            if (System.currentTimeMillis() - selfProbeAt < 30_000L) return false
        }
        // 留一条痕：这个探针在 Android 13+ 上会触发系统的「允许访问所有设备日志」弹窗。
        // 以后用户再遇到「莫名其妙又要授权」，对一下自诊断日志里有没有这条，就能分清
        // 是「探针弹的」还是「真采集弹的」，不用猜。
        dev.loglens.diag.SelfLog.i("probe", "自授权 logcat 探针（Android 13+ 会过一次系统弹窗）")
        val r = runProcess(listOf("sh", "-c", "logcat -d -b main -t 1"), 6_000)
        val denied = r.stderr.lowercase().let {
            it.contains("denied") || it.contains("not allowed") || it.contains("permission")
        }
        // 只看「退出码 0 且没有 denied」是不够的：ROM 把日志全丢了的时候
        // logcat 照样安静退出 0、stderr 一个字都没有，输出是空的。
        // 真机现场就是这一条让界面同时写着「READ_LOGS 已授予 / 健康度正常」
        // 和「日志通道被系统限制」，自相矛盾到没法排查。空输出 = 没读到，一律不算通过。
        val hasLines = r.stdout.any { it.isLetterOrDigit() }
        val ok = r.code == 0 && !denied && hasLines
        selfProbeWhy = when {
            ok -> "实读探针通过（logcat 能读到行）"
            denied -> "logd 拒绝读取：" + (r.stderr.trim().take(160).ifBlank { "无 stderr" })
            r.code != 0 -> "logcat 退出码 ${r.code}：" + (r.stderr.trim().take(160).ifBlank { "无 stderr" })
            else -> "logcat 退出码 0，但一行都没读到（系统没在下发任何日志）"
        }
        selfProbe = ok
        selfProbeAt = System.currentTimeMillis()
        return ok
    }

    /**
     * 设备是否真给了 root：su 能起来且 `id` 输出 uid=0。
     *
     * 失败缓存 60 秒后自动重测——面具里刚点完「允许」不该还要重启 App 才认。
     * 每次探测都带超时：Magisk v30.7 及更早会弹授权框，用户不点就一直等。
     */
    fun rootAvailable(): Boolean {
        val boot = bootKey()
        // 本次开机已经问过并且落过盘：直接给答案，零探测。
        // 没有 root 的机器，整个开机周期就这一次也不会有——不存在「几分钟后接着问」。
        probePrefs?.let { p ->
            if (p.getLong(KEY_ROOT_BOOT, Long.MIN_VALUE) == boot) {
                val ok = p.getBoolean(KEY_ROOT_OK, false)
                rootProbe = ok
                return ok
            }
        }
        rootProbe?.let {
            // 「有 su 但没拿到 uid=0」的情况不落盘：面具可能刚弹框还没点，
            // 这时 60 秒后该再试一次；其余情况上面已经由 bootKey 兜住了。
            val age = System.currentTimeMillis() - rootProbeAt
            if (!it && rootBinarySeen && age <= 60_000L) return false
            if (it && rootProbePersisted) return true
        }

        // 第一段：只查文件在不在（RootBeer / OWASP MASTG 的标准做法），微秒级，不起进程。
        // 以前是拿 6 个候选路径挨个起 su 去撞，没 root 的机器每次白撞 6 个进程。
        val bins = existingSuBinaries()
        rootBinarySeen = bins.isNotEmpty()
        // 一个都没找到也留一次裸 "su"：su 可能不在常见路径，交给 PATH 去解析，
        // 解析不到时 ProcessBuilder 是毫秒级失败，比逐个超时轻得多。
        val candidates = if (bins.isEmpty()) listOf("su") else bins

        // 第二段：真起 su 验一次 uid=0。这一步才会被面具弹授权框，才是慢的那一步。
        for (path in candidates) {
            // 先用自适应语法确认到底哪条能拿到 uid=0，再拿它跑 id
            val style = detectSuStyle(path)
            val r = if (style != 0) runSu(path, "id", 8_000) else {
                // 三种语法都不通，多半是没授权；仍按第一种试一次，好把授权框弹出来
                runProcess(suArgv(path, "id", 1), 8_000)
            }
            if (r.code == 0 && r.stdout.contains("uid=0")) {
                rootProbe = true
                rootProbeAt = System.currentTimeMillis()
                rootSuPath = path
                persistRoot(true, boot)
                return true
            }
            // 有的 su 会在 stderr 打授权被拒，stdout 空；继续试下一个路径
        }
        rootProbe = false
        rootProbeAt = System.currentTimeMillis()
        rootSuPath = null
        // 只有「连 su 二进制都没有」才落盘：那是确定性的，重启前不会变。
        // 「有 su 但没拿到 uid=0」多半是面具授权框还没点，落盘会把它钉死。
        if (!rootBinarySeen) persistRoot(false, boot)
        return false
    }

    /** 把 root 结论绑到本次开机写盘 */
    private fun persistRoot(ok: Boolean, boot: Long) {
        rootProbePersisted = true
        runCatching {
            probePrefs?.edit()?.putBoolean(KEY_ROOT_OK, ok)?.putLong(KEY_ROOT_BOOT, boot)?.apply()
        }
    }

    /**
     * 按文件存在性列出真正存在的 su 二进制（不进 shell）。
     *
     * 两条来源：固定候选路径 + PATH 里的每一段目录。后者是 RootBeer 和 OWASP 都点名的做法，
     * 因为有些 root 方案不往经典目录落盘，只把 su 塞进 PATH 的某个目录。
     */
    private fun existingSuBinaries(): List<String> {
        val found = LinkedHashSet<String>()
        for (p in SU_CANDIDATES) {
            if (p.contains('/')) {
                val f = java.io.File(p)
                if (f.exists() && f.canExecute()) found.add(p)
            }
        }
        val pathDirs = System.getenv("PATH").orEmpty()
            .split(':')
            .filter { it.isNotBlank() }
        for (dir in pathDirs) {
            val f = java.io.File(dir, "su")
            if (f.exists() && f.canExecute()) found.add(f.absolutePath)
        }
        return found.toList()
    }

    /**
     * 识别 root 实现与版本，例如 `Magisk 31.1` / `KernelSU` / `APatch`。
     * `su -v` 是各家都认的版本查询：Magisk 输出形如 `31.1:MAGISKSU`。
     */
    fun rootFlavor(): String? {
        rootFlavorCache?.let { return it }
        val su = rootSuPath ?: return null
        val r = runProcess(listOf(su, "-v"), 6_000)
        val text = (r.stdout + "\n" + r.stderr).trim()
        if (text.isEmpty()) return null
        val first = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val flavor = when {
            first.contains("MAGISKSU", true) -> "Magisk " + first.substringBefore(':').trim()
            first.contains("KernelSU", true) -> "KernelSU"
            first.contains("APatch", true) -> "APatch"
            first.contains("SuperSU", true) -> "SuperSU"
            else -> first.take(24)
        }.trim()
        rootFlavorCache = flavor
        return flavor
    }

    /** 探测失败时给人看的下一步：不同面具的授权方式差得很远，不能只说「没有 root」 */
    fun rootHint(): String {
        if (rootAvailable()) return ""
        val flavor = rootFlavor()
        return when {
            flavor != null && flavor.startsWith("Magisk") -> {
                val v = flavor.removePrefix("Magisk").trim().substringBefore('.').toIntOrNull()
                if (v != null && v >= 31) {
                    "Magisk $v 起取消了 root 授权弹窗，请在 Magisk 的「超级用户」里先给 LogLens 授权，再回来点重新检测"
                } else {
                    "Magisk 会弹授权框，请在弹窗里选「允许」；没弹出来就去 Magisk 的「超级用户」里手动授权"
                }
            }
            flavor != null && (flavor.startsWith("KernelSU") || flavor.startsWith("APatch")) ->
                "KernelSU / APatch 默认拒绝 root 请求，请先在管理器里给 LogLens 打开 root"
            else ->
                "没探测到可用的 su。装了 Magisk / KernelSU / APatch 的话，先去管理器里给 LogLens 授权；没装的话这条通道用不上，走自授权或 Shizuku 即可"
        }
    }

    /**
     * 当前能用的最高通道。
     *
     * 为什么保留「自授权」这一级：它是没有 root、又不想常驻 Shizuku 的机器的唯一路子——
     * 一次 adb / pm grant 之后不用再接电脑。代价按系统版本不同：
     * Android 12 及以下基本是真永久；Android 13 起退化成一会话一次（系统每次会话都要
     * 你点「允许访问一次」，见 logAccessIsPerSession）。Shizuku 重启后要重新激活，
     * 这时自授权至少还能顶一次，不用去无线调试里重新配对。
     */
    fun backend(): Backend = when {
        rootAvailable() -> Backend.ROOT
        // Shizuku 排在自授权前面：Android 13 起，普通 app 读全部日志每次会话都要过一次系统弹窗，
        // 而 shell 身份（Shizuku / root）读 logcat 根本不弹。能弹一次也不弹，才是真的省事。
        shizukuReady() -> Backend.SHIZUKU
        permissionGranted(PERM_READ_LOGS) -> Backend.SELF_GRANT
        else -> Backend.NONE
    }

    fun shizukuReady(): Boolean = runCatching { ShizukuHelper.isPermissionGranted() }.getOrDefault(false)

    /**
     * Android 13（API 33）起，普通 app 用 logcat 访问 logd 时，系统每次会话都会弹
     * 「允许访问所有设备日志吗」，只有「允许访问一次」可选——这不是本应用做的，是
     * LogcatManagerService 的护栏，官方也明确没有给第三方 app 持久授予 logcat 的办法。
     * shell 身份（root / Shizuku）读 logcat 不受它影响，所以那种机器上要免弹窗只能开这两条。
     */
    fun logAccessIsPerSession(): Boolean = android.os.Build.VERSION.SDK_INT >= 33

    fun backendLabel(): String = when (backend()) {
        Backend.ROOT -> rootFlavor()?.let { "root（$it）" } ?: "root"
        Backend.SELF_GRANT -> "自授权 READ_LOGS"
        Backend.SHIZUKU -> "Shizuku"
        Backend.NONE -> "未授权"
    }

    /** 能否不经 Shizuku 直接在本进程里跑命令 */
    fun canRunLocally(): Boolean = rootAvailable() || hasSelfReadLogs()

    /**
     * 按身份分别跑一条命令，回报「谁跑的、退出码、首行输出」。
     *
     * 为什么需要它：`exec()` 是「本地先试、失败再退到 Shizuku」的合并结果，
     * 上层只看得到最终 Result，于是出现「通道明明写着 Shizuku 的 shell 身份，
     * 数据却全标成未取到，还劝你去用 Shizuku」这种自相矛盾的话——
     * 真机实测 1.6.111 就是这样。要定位必须把两侧拆开看：
     * 有可能本地身份那条直接返回了「Permission Denial 文本 + 退出码 0」，
     * exec 就当成成功不再退到 Shizuku；也可能是 Shizuku 起进程本身报错。
     */
    fun probeAs(command: String, timeoutMs: Long = 8_000L): List<String> {
        val rows = ArrayList<String>(3)
        fun describe(who: String, r: Result) {
            val txt = r.stdout.ifBlank { r.stderr }
            val head = txt.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(140).orEmpty()
            rows += "$who → 退出码 ${r.code}，stdout ${r.stdout.length} 字节" +
                (if (head.isBlank()) "，无输出" else "，首行：$head")
        }
        if (rootAvailable()) {
            describe("root", runSu(rootSuPath ?: "su", command, timeoutMs))
            return rows
        }
        describe("本地身份（App 自己）", runProcess(listOf("sh", "-c", command), timeoutMs))
        if (shizukuReady()) {
            describe("Shizuku shell 身份", shizukuExec(command, timeoutMs))
        } else {
            rows += "Shizuku shell 身份 → 不可用（binder 没起，或本包没在 Shizuku 里授权）"
        }
        return rows
    }

    /**
     * 把 READ_LOGS 永久授给本包：先试 root，再试 Shizuku 的 shell 身份。
     *
     * 前提（缺一不可，网上踩坑都踩在这三条）：
     * 1. AndroidManifest 里必须声明 `<uses-permission android:name="android.permission.READ_LOGS">`，
     *    否则 `pm grant` 直接报 `Package ... has not requested permission`；
     * 2. `targetSdkVersion >= 21`；
     * 3. MIUI 一类 ROM 还要求打开「USB 调试（安全设置）」，否则 shell 没有 GRANT_RUNTIME_PERMISSIONS。
     *
     * 授予成功后系统层面立刻生效（`checkSelfPermission` 直接变 true），不需要重启进程；
     * 但我们自己的 `hasSelfReadLogs()` 还会再跑一次 logcat 探针，避免「记成有权限但读不到」。
     */
    fun selfGrantReadLogs(packageName: String): GrantReport {
        if (hasSelfReadLogs() && hasSelfDump()) return GrantReport(true, backend(), "已经是自授权状态")
        resetProbes()

        val perms = listOf(PERM_READ_LOGS to "READ_LOGS", PERM_DUMP to "DUMP")
        var via = Backend.NONE
        var lastError = ""
        val okPerms = LinkedHashSet<String>()

        fun grantAll(run: (String) -> Result) {
            for ((perm, label) in perms) {
                if (permissionGranted(perm)) { okPerms += label; continue }
                val r = run("pm grant $packageName $perm")
                if (r.code == 0) okPerms += label else lastError = explainGrantError(r.code, r.stderr, r.stdout)
            }
            // Android 13 的「一次性日志访问」还压着一层 AppOps。把 READ_LOGS 的 op 设成 allow，
            // 部分 ROM 上能免掉那个弹窗；设不上也不影响 pm grant 的结果。
            run("appops set $packageName READ_LOGS allow")
        }

        if (rootAvailable()) {
            via = Backend.ROOT
            grantAll { cmd -> runSu(rootSuPath ?: "su", cmd, 20_000) }
        }
        if (!hasSelfReadLogs() && ShizukuHelper.isPermissionGranted()) {
            via = Backend.SHIZUKU
            grantAll { cmd -> shizukuExec(cmd, 20_000) }
        }

        val readOk = hasSelfReadLogs()
        val dumpOk = hasSelfDump()
        if (readOk) markSelfGrantEver(true)
        val detail = when {
            readOk && dumpOk -> "READ_LOGS 与 DUMP 都已授予：采集和诊断都不再依赖 Shizuku（" + okPerms.joinToString(" + ") + "）"
            readOk -> "READ_LOGS 已授予，但 DUMP 没成（" + lastError.ifBlank { "系统拒绝" } +
                "）：DUMP 是系统签名权限，只在 shell / root 身份手里，pm grant 被拒不奇怪；" +
                "采集已经脱钩，诊断页、资源分析仍要 Shizuku 或 root 的 shell 身份"
            else -> lastError.ifBlank { "没有可用的提权通道（既没有 root，也没有连上 Shizuku）" }
        }
        return GrantReport(readOk, via, detail)
    }

    /**
     * 把 `pm grant` 的报错翻译成人话。纯字符串处理，单独抽出来是为了能单测——
     * 这几句报错是网上所有踩坑帖的公共部分，写死在这里比散落在 UI 里强。
     */
    internal fun explainGrantError(code: Int, stderr: String, stdout: String): String {
        val text = (stderr + "\n" + stdout).trim()
        val low = text.lowercase()
        return when {
            low.contains("has not requested permission") ->
                "这个 APK 没有在清单里声明 READ_LOGS，系统拒绝授予（换用 1.3.0 及以后的包）"
            low.contains("not a changeable permission type") ->
                "这台 ROM 不接受 pm grant 授予 READ_LOGS（权限被收紧），改用 root 或 Shizuku 通道"
            low.contains("grant_runtime_permissions") ->
                "系统禁止 shell 改权限：MIUI 一类 ROM 需要打开开发者选项里的「USB 调试（安全设置）」"
            low.contains("unknown package") || low.contains("does not exist") ->
                "找不到这个包名，检查是不是装成了别的包"
            low.contains("operation not allowed") -> "系统拒绝了这次授权：${
                text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(120).orEmpty()
            }"
            text.isNotEmpty() -> text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(160)
                ?: "授权命令没有返回内容"
            code == 0 -> "命令执行成功，但权限没生效（ROM 可能把权限记成了假 granted）"
            else -> "授权命令退出码 $code，没有输出"
        }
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
        if (rootAvailable()) return runSu(rootSuPath ?: "su", command, timeoutMs)
        // 这里只看权限位，不跑 logcat 探针：Android 13 上探一次就会弹一次「允许访问所有设备日志」，
        // 而 exec 是高频路径，绝不能让它顺带弹窗。真被挡了由命令自己的返回码说话。
        if (permissionGranted(PERM_READ_LOGS)) {
            val local = runProcess(listOf("sh", "-c", command), timeoutMs)
            // 只看退出码会被「退出码 0 + 拒绝文本」骗过去：真机 1.6.112 实测
            // `dumpsys power` 以 App 身份跑，stdout 只有 131 字节
            // `Permission Denial: can't dump PowerManagerService ... missing DUMP`，
            // 但退出码是 0 —— 于是这里判「本地成功」直接返回，**永远退不到 Shizuku**，
            // 上层看到通道写着 Shizuku 却五项全未取到。拒绝文本必须当成失败。
            if ((local.code == 0 && !looksDenied(local)) || !shizukuReady()) return local
            return shizukuExec(command, timeoutMs)
        }
        return shizukuExec(command, timeoutMs)
    }

    /**
     * 强制以 Shizuku 的 shell 身份跑一条命令（没有 Shizuku 就退回 [exec]）。
     *
     * 专门给「必须看见别的应用」的命令用：`ps` 在 App 自己身份下只列出本应用的进程，
     * 于是 pid→包名表里只有自己，`package:` 过滤就只能匹配本应用。
     */
    fun execAsShell(command: String, timeoutMs: Long = 10_000L): Result =
        if (shizukuReady()) shizukuExec(command, timeoutMs) else exec(command, timeoutMs)

    /**
     * 输出里是不是「权限被拒」的错误文本（而不是真实数据）。
     *
     * 与 ResourceRepo 里那份判定同源：dumpsys 被拒时退出码可能是 0，
     * 唯一可靠的信号是这几句错误文案。
     */
    fun looksDenied(r: Result): Boolean {
        if (r.stdout.isBlank() && r.stderr.isBlank()) return true
        val t = r.stdout + "\n" + r.stderr
        return DENIED_MARKS.any { t.contains(it, ignoreCase = true) }
    }

    private val DENIED_MARKS = listOf(
        "Permission Denial", "can't dump", "not allowed to",
        "requires android.permission", "SecurityException",
        "Can't find service", "avc:  denied", "avc: denied", "denied {"
    )

    /** 本地普通 shell（非 root）：只在已有 READ_LOGS 时可用 */
    private fun localExec(command: String, timeoutMs: Long): Result =
        runProcess(listOf("sh", "-c", command), timeoutMs)

    /**
     * 以 root 跑一条命令。
     *
     * 只用 `su -c <整条命令>` 一种形式：`-c` 后面的字符串会被 su 原样交给 sh 执行，
     * 所以这里**不自己拼引号**（拼了反而会被 su 二次解析吃掉）。各实现都支持这种写法：
     * Magisk `su -c id`、KernelSU / APatch 同形。
     */
    /**
     * 各家 su 的调用语法不一样，之前一律按面具的 `su -c CMD` 走，实测在 toybox su 上直接失败：
     *
     *   /system/xbin/su -c 'id -u'
     *   -> su: invalid uid/gid '-c'
     *   -> 输出 2000（还是 app 自己）
     *
     * toybox 的 su 把 `-c` 当成了 UID 位置参数。结果是：root 探测永远失败
     *（rootAvailable()=false），App 于是退到 liblog 直读；而子进程路径用同一个错语法，
     *  `logcat -b main,system,crash -v threadtime` 根本没跑起来，窗口里只剩 App 自己的几行
     *  ——这就是 list_crashes / get_context 连挂多轮的现场。
     *
     * 这里不再赌某一种写法：依次试 3 种，谁真能拿到 uid=0 就用谁，进程内缓存。
     *   1) su -c CMD            （Magisk / SuperSU / KernelSU）
     *   2) su 0 sh -c CMD       （toybox：su UID [CMD...]）
     *   3) su root sh -c CMD
     */
    private fun suArgv(suPath: String, command: String, style: Int): List<String> = when (style) {
        2 -> listOf(suPath, "0", "sh", "-c", command)
        3 -> listOf(suPath, "root", "sh", "-c", command)
        else -> listOf(suPath, "-c", command)
    }

    /** 探测到的 su 语法：0 未测，1 `-c`，2 `0 sh -c`，3 `root sh -c` */
    private var suStyle = 0

    private fun detectSuStyle(suPath: String): Int {
        if (suStyle != 0) return suStyle
        for (style in intArrayOf(1, 2, 3)) {
            val r = runProcess(suArgv(suPath, "id -u", style), 6_000)
            if (r.code == 0 && r.stdout.trim() == "0") {
                suStyle = style
                break
            }
        }
        return suStyle
    }

    private fun runSu(suPath: String, command: String, timeoutMs: Long): Result {
        val style = detectSuStyle(suPath)
        val first = runProcess(suArgv(suPath, command, if (style == 0) 1 else style), timeoutMs)
        if (first.code == 0 || style != 0) return first
        // 探测没成功（可能是授权框刚弹还没点）：再把剩下两种试一遍
        for (s in intArrayOf(1, 2, 3)) {
            val r = runProcess(suArgv(suPath, command, s), timeoutMs)
            if (r.code == 0) {
                suStyle = s
                return r
            }
        }
        return first
    }

    /** 拉进程 + 双线程读流 + 超时兜底。所有通道共用这一段，避免三份不一致的读流代码 */
    private fun runProcess(argv: List<String>, timeoutMs: Long): Result {
        val process = runCatching { ProcessBuilder(argv).start() }.getOrNull()
            ?: return Result(-1, "", "启动失败：${argv.firstOrNull()}")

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

        // Shizuku 的 ShizukuRemoteProcess.waitFor 常常拿不到退出码（拿到 -1），
        // 但数据是完整读到的：真机 1.6.112 实测 `dumpsys power` 以 shell 身份跑出
        // 195609 字节、首行就是 `POWER MANAGER (dumpsys power)`，退出码却是 -1。
        // 上层拿 -1 会当成失败，于是「数据其实有、结论写成未取到」。有输出就算成功。
        if (code == -1 && out.isNotEmpty() && !looksDenied(Result(code, out.toString(), err.toString()))) {
            code = 0
        }
        return Result(code, out.toString(), err.toString())
    }

    /**
     * 直接拉起一个长驻子进程（stdout 由调用方读取）。
     *
     * 有 root 或已自授 READ_LOGS 时走本进程的 ProcessBuilder —— 这条通道不依赖
     * Shizuku 存活，Shizuku 被系统杀掉后采集仍能继续；否则退回 Shizuku。
     */
    fun spawn(args: Array<String>): Process? {
        // root 通道必须把命令再交给 su 跑一次：直接本进程 exec logcat 依然是普通 uid，
        // 除了本应用自己的日志什么都看不到。这里把 argv 原样拼成一行送给 su -c。
        // 注意：这里不再用 `if (rootAvailable())` 当门槛。
        // rootAvailable() 是探测结果，而探测本身在旧语法（su -c）下必然失败，
        // 于是一个「其实能拿到 root 的设备」被判成没 root，整段 root 分支根本不进，
        // 后面退到 `permissionGranted(PERM_READ_LOGS)` —— 那条路的 logcat 是 app 自己的 uid，
        // 没有 READ_LOGS 会被 logd 直接拒掉，stdout 一条都没有，窗口只剩 App 自己的几行。
        // 实测（ATD / Android 13）：su -c 失败，但 `su 0 sh -c 'id -u'` = 0。所以直接试。
        // 起 su 不等于能跑：toybox 的 su 在 argv[1] 不是数字时立刻退出（invalid uid/gid），
        // 而面具接受 -c。所以这里不是「选一种写法就不管了」，而是**起一个验一个**：
        // 给它 1500ms，能在 stdout 上吐出一个字节，才算这条通道真的通。
        // 设备侧日志是一直在刷的，1500ms 内可用通道必然有输出；一个字节都没有，
        // 说明它要么立刻退了（语法/授权），要么被 logd 拒了（app uid 没 READ_LOGS）。
        val line = args.joinToString(" ") { quote(it) }
        val su = rootSuPath ?: existingSuBinaries().firstOrNull() ?: "su"
        val probeOrder = intArrayOf(detectSuStyle(su).takeIf { it != 0 } ?: 2, 1, 2, 3).distinct()
        for (st in probeOrder) {
            val proc = runCatching { ProcessBuilder(suArgv(su, line, st)).start() }.getOrNull()
                ?: continue
            if (spawnAlive(proc, 1500)) {
                suStyle = st
                return proc
            }
            runCatching { proc.destroy() }
        }
        if (permissionGranted(PERM_READ_LOGS)) {
            runCatching { ProcessBuilder(*args).start() }.getOrNull()?.let { return it }
        }
        return ShizukuProcess.newProcess(args, null, null)
    }

    /**
     * 刚起的进程是不是真的在干活：1500ms 内 stdout 有没有字节。
     * 只看 isAlive 不够——toybox su 收到非法 uid 时是先打印错误再退出，
     * 很短的一段窗口里 isAlive 也是 true，于是「起得来」被当成「能用」，
     * 上层读不到任何数据，窗口永远停在 App 自己的几行。
     */
    private fun spawnAlive(proc: Process, ms: Int): Boolean {
        // 用「进程还在不在」判定，别用 InputStream.available()：
        // available() 在 Process 的 BufferedInputStream 上并不可靠（底层未填充时恒为 0），
        // 于是能正常读的通道也会被误判成没数据，白等一轮再 destroy。
        // su 语法不对或没授权时，su 会立刻打印错误并退出，isAlive 很快变 false，
        // 这样判定既准又快。
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < ms) {
            if (!proc.isAlive) return false
            try { Thread.sleep(50) } catch (t: InterruptedException) { return false }
        }
        return true
    }

    /** sh 单引号转义：logcat 的参数里只会出现逗号、等号、冒号、包名，包一层单引号足够 */
    private fun quote(s: String): String =
        if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_.,:=/+@%" }) s else "'" + s.replace("'", "'\\''") + "'"

    /**
     * 清空整机日志缓冲。
     *
     * 有 READ_LOGS 时先在本进程试一次——多数 ROM 的 logd 认这个权限就能清；
     * 被挡下来（部分是 MANAGE_LOG_ACCESS 才放行）才走 root / Shizuku。
     * 调用方负责二次确认：这一步清的是整机所有 App 的缓冲，不可恢复。
     */
    fun clearLogBuffer(): Result {
        if (hasSelfReadLogs()) {
            val local = runProcess(listOf("sh", "-c", "logcat -b all -c"), 12_000)
            if (local.code == 0) return local
        }
        return exec("logcat -b all -c", 15_000)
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
        // 本地优先：QUERY_ALL_PACKAGES 已声明，PackageManager 直接给 uid，
        // 不必借 shell 跑 pm list packages -U（普通 app 身份跑那条会被 Permission Denial 挡掉）
        appCtx?.let { c ->
            runCatching { c.packageManager.getApplicationInfo(packageName, 0).uid }
                .getOrNull()
                ?.takeIf { it > 0 }
                ?.let { return it }
        }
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
        val rejected = listOf(
            "unknown option", "unrecognized option", "invalid option",
            "unexpected argument", "usage: logcat", "not supported"
        )
        if (rejected.any { text.contains(it) }) return false
        // 目标应用这段时间没打日志时，输出本来就是空的。原来把 blank 判成「不支持」——
        // 这是假阴性：参数被接受了、只是没内容。空输出按返回码判，别按内容判。
        if (text.isBlank()) return r.code == 0
        return true
    }
}
