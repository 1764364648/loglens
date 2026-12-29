package dev.loglens.logcat

import dev.loglens.data.LogRepository
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 吞吐基准：不是严格 benchmark，只回答一个现实问题——「一秒涌进来几万行时引擎跟不跟得上」。
 *
 * 采样的是真实链路里最贵的两段：`LogcatParser.parse`（多组正则 + 对象构造）和
 * `LogRepository.add`（加锁入环形缓冲 + 累计计数）。UI 那侧的过滤是按 160ms 批量、
 * 只跑驻留的几千行，量级完全不同，不在这里测。
 *
 * 断言放得很宽松（只要求 > 5 万行/秒），避免不同机器 / CI 抖动导致假失败；
 * 真正的数字靠 `println` 打出来看。
 */
class ThroughputTest {

    @Test
    fun `解析并入库一百万行要多久`() {
        val samples = buildSamples()
        val repo = LogRepository(defaultCapacity = 5000)
        var id = 0L

        // 预热：正则与 JIT 都要先热一遍，否则第一轮的数字只反映冷启动
        repeat(20_000) { i ->
            LogcatParser.parse(samples[i % samples.size]) { id++ }?.let(repo::add)
        }

        val n = 1_000_000
        val start = System.nanoTime()
        var parsed = 0
        for (i in 0 until n) {
            val line = samples[i % samples.size]
            val e = LogcatParser.parse(line) { id++ } ?: continue
            repo.add(e)
            parsed++
        }
        val ms = (System.nanoTime() - start) / 1_000_000.0
        val perSecond = parsed / (ms / 1000.0)

        println(
            "THROUGHPUT 行数=$parsed 耗时=${"%.0f".format(ms)}ms " +
                "≈${"%.0f".format(perSecond)}行/秒"
        )
        // 5000 行驻留 + 5000 待消费，上限固定，累计 100 万条也不该把内存吃掉
        assertTrue("吞吐应高于 5 万行/秒，实测 ${perSecond.toInt()}", perSecond > 50_000)
        assertTrue("驻留缓冲不应超过容量", repo.snapshot().size <= 5000)
    }

    private fun buildSamples(): List<String> = listOf(
        // 常见的信息行：占比最高，走最便宜的那条正则
        "12-29 19:40:01.123  1234  5678 I ActivityManager: Start proc 1234:com.example/u0a123 for activity",
        "12-29 19:40:01.124  1234  5678 D NetworkSecurityConfig: Using Network Security Config from resource network_security_config",
        "12-29 19:40:01.125  2708  2708 W VipSchedProxy: Vip failed to open /proc/vip/ioctl, errno=13",
        // 带 ECCES/Permission 这类高频 E 行，会命中过滤但不算崩溃
        "12-29 19:40:01.126  3929  5512 E AppOps: attributionTag not declared in manifest of com.dada.mobile.android",
        // 真崩溃头：走 isCrash 的强正则
        "12-29 19:40:01.127  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main",
        // 堆栈续行：RAW 分支
        "    at com.example.MainActivity.onCreate(MainActivity.kt:42)",
        // ANR 头
        "12-29 19:40:01.128  1000  1100 E ActivityManager: ANR in com.example (com.example/.Main)"
    )
}
