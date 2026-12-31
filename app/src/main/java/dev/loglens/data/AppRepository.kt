package dev.loglens.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 已安装应用枚举。
 *
 * 两处代价必须省掉，否则「选择应用」要转好几秒（实测目标机 523 个包）：
 * 1. 不给 getInstalledApplications 传 GET_META_DATA —— 那会让 system 为每个包解析一遍
 *    manifest 里的 <meta-data>，几百个包累加就是秒级开销；这里只要 label / uid / flags。
 * 2. label 是逐个包读资源取的，串行必然慢，按 4 路并发摊开。
 * 结果在内存里缓存一份，再次进选择页直接命中；装/卸载后靠 [invalidate] 或 TTL 失效。
 */
object AppRepository {

    data class AppItem(
        val packageName: String,
        val label: String,
        val uid: Int,
        val isSystem: Boolean
    )

    private class Snapshot(val at: Long, val items: List<AppItem>)

    @Volatile
    private var snapshot: Snapshot? = null

    /**
     * 最近一次枚举失败的原因。
     *
     * 原来异常被 `runCatching{}.getOrDefault(emptyList())` 吃干净，结果表现为
     * 「已扫描 0 个应用」——看着像手机上一个应用都没有，实际上是被系统拒了。
     * MCP 的 list_apps 会把它带出来。
     */
    @Volatile
    var lastError: String? = null
        private set

    /** 装/卸应用后想让列表立刻刷新时调用 */
    fun invalidate() {
        snapshot = null
    }

    /** 依据包名还原 AppItem，用于恢复上次选择 */
    fun resolve(context: Context, packageName: String): AppItem? {
        if (packageName.isBlank()) return null
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            AppItem(
                packageName = packageName,
                label = pm.getApplicationLabel(info).toString(),
                uid = info.uid,
                isSystem = isSystemApp(info)
            )
        }.getOrNull()
    }

    /**
     * 系统应用判定必须以 APK 所在分区为准，不能只看 `FLAG_SYSTEM`。
     *
     * 实测教训：在荣耀 MagicOS 上，从应用市场装的第三方应用（AdGuard、AIDA64、123云盘…）
     * 的 `ApplicationInfo.flags` 同样带 `FLAG_SYSTEM` 位，于是 `include_system=false`
     * 一个都筛不出来——`list_apps` 报「已扫描 0 个非系统应用」，`include_system=true`
     * 却能列出 538 个。第三方应用一定落在 `/data/app`，系统应用在只读分区，
     * 这个判据在 AOSP 与各厂商 ROM 上都成立。
     *
     * `sourceDir` 拿不到时（极少数受限场景）才退回 flags 判定。
     */
    private val SYSTEM_PREFIXES = listOf(
        "/system/", "/system_ext/", "/vendor/", "/product/",
        "/odm/", "/oem/", "/apex/", "/data/apex/"
    )

    private fun isSystemApp(info: ApplicationInfo): Boolean {
        // 资源 overlay（`*.overlay`）：运行时装进 /data/app，按分区判据会被当成第三方，
        // 实测 6 个 overlay（frameworkres / systemui / wifi.resources…）全混进了
        // 「非系统 301 个」里。它们没有进程、没有启动器，在「选应用抓日志」里只是噪声。
        // 不只看结尾：实测 `com.google.android.overlay.gmsconfig.common` 这种
        // 「.overlay.」在中间的资源包同样混进了第三方列表，它也没有进程。
        if (info.packageName.contains(".overlay")) return true
        // 系统 uid 段（< 10000）：这些不是普通应用，没有自己的可抓进程
        if (info.uid in 1 until android.os.Process.FIRST_APPLICATION_UID) return true
        val dir = info.sourceDir
        if (dir.isNullOrEmpty()) return (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        return SYSTEM_PREFIXES.any { dir.startsWith(it) }
    }

    suspend fun loadInstalled(context: Context): List<AppItem> = withContext(Dispatchers.IO) {
        snapshot?.let {
            if (SystemClock.elapsedRealtime() - it.at < CACHE_TTL_MS) return@withContext it.items
        }

        val pm = context.packageManager
        var err: String? = null
        val infos = try {
            pm.getInstalledApplications(0)
        } catch (t: Throwable) {
            err = "${t.javaClass.simpleName}: ${t.message ?: "PackageManager 拒绝枚举"}"
            emptyList()
        }
        lastError = err

        val items = buildItems(pm, infos)
        // 空结果不进缓存：缓存住 6 小时的「0 个应用」，会让之后每一次调用都拿不到东西，
        // 而授权/重装之后第一次调用本来应该能把列表补回来
        if (items.isNotEmpty()) snapshot = Snapshot(SystemClock.elapsedRealtime(), items)
        items
    }

    private suspend fun buildItems(
        pm: PackageManager,
        infos: List<ApplicationInfo>
    ): List<AppItem> = coroutineScope {
        // 不再把「本应用」剔掉。
        // 实测：list_apps 扫描 538 个应用后，query="loglens" / "日志" / "透镜" 全部 0 命中，
        // 而 app_profile 能正常读出 dev.loglens —— 因为这里把 self 过滤了。
        // 后果不只是「少一个条目」：MCP 的报错一直在教用户「用 list_apps 查准包名」，
        // 而用户最常要抓的恰恰是自己这个包，查不到就会以为包名写错，然后得到
        // 「换个关键词，或者 include_system=true」这种永远不可能成功的建议。
        // 抓自己（自测、看自己的启动日志）是正常用法，保留它在列表里。
        val live = infos
        val workers = PARALLEL_WORKERS.coerceAtMost(live.size.coerceAtLeast(1))
        val chunkSize = (live.size + workers - 1) / workers
        live.chunked(chunkSize.coerceAtLeast(1))
            .map { chunk ->
                async(Dispatchers.IO) {
                    chunk.map { info ->
                        val label = runCatching { info.loadLabel(pm).toString().trim() }
                            .getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                            ?: info.packageName
                        AppItem(
                            packageName = info.packageName,
                            label = label,
                            uid = info.uid,
                            isSystem = isSystemApp(info)
                        )
                    }
                }
            }
            .awaitAll()
            .flatten()
            .sortedWith(compareBy({ it.isSystem }, { it.label.lowercase() }))
    }

    private const val PARALLEL_WORKERS = 4
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L
}