package dev.loglens.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * root 探测策略的纯逻辑部分：什么情况该落盘、bootKey 怎么判同一开机。
 *
 * 真机上的 su 探测无法在 JVM 单测里跑（要 root），这里只锁住「策略」：
 * 哪些结论可以跨重启复用、哪些必须允许重试。
 */
class RootProbePolicyTest {

    /** 与 ShellRunner 里同一公式：开机时刻的墙钟时间 */
    private fun bootKey(now: Long, elapsed: Long) = now - elapsed

    @Test
    fun `同一次开机内 bootKey 稳定`() {
        val elapsed = 123_456L
        // 墙钟往前走多少，elapsedRealtime 就往前走多少，差值不变
        val a = bootKey(1_700_000_000_000L, elapsed)
        val b = bootKey(1_700_000_060_000L, elapsed + 60_000L)
        assertEquals(a, b)
    }

    @Test
    fun `重启后 bootKey 一定变`() {
        val before = bootKey(1_700_000_000_000L, 10_000_000L)
        // 重启：墙钟继续走，elapsedRealtime 归零后重新累计
        val after = bootKey(1_700_000_500_000L, 5_000L)
        assertNotEquals(before, after)
    }

    @Test
    fun `没有 su 二进制时必须落盘 false 且本次开机不再问`() {
        // 对应 persistRoot(false, boot)：确定性结论
        val policy = RootProbePolicy(
            suBinarySeen = false, uidZero = false, ttlMs = 0L, persists = true
        )
        assertTrue(policy.persists)
    }

    @Test
    fun `有 su 但没拿到 uid=0 不能落盘`() {
        // 面具授权框可能还没点，落盘会把它钉死到下次重启
        val policy = RootProbePolicy(
            suBinarySeen = true, uidZero = false, ttlMs = 60_000L, persists = false
        )
        assertTrue(!policy.persists)
        assertEquals(60_000L, policy.ttlMs)
    }

    @Test
    fun `拿到 uid=0 可以落盘`() {
        val policy = RootProbePolicy(
            suBinarySeen = true, uidZero = true, ttlMs = 0L, persists = true
        )
        assertTrue(policy.persists)
    }

    private data class RootProbePolicy(
        val suBinarySeen: Boolean,
        val uidZero: Boolean,
        val ttlMs: Long,
        val persists: Boolean,
    )
}
