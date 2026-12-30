package dev.loglens.ui

import dev.loglens.data.CrashEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestFollowUpsTest {

    private val banned = listOf("继续", "更多", "详细", "说下去", "Tell me more")

    @Test
    fun `每种崩溃都给出 1 到 3 条建议`() {
        val kinds = CrashEpisode.Kind.values().toList() + null
        kinds.forEach { k ->
            val n = suggestFollowUps(k).size
            assertTrue("$k 建议条数 $n 越界", n in 1..3)
        }
    }

    @Test
    fun `不出现换任何内容都成立的泛问`() {
        val kinds = CrashEpisode.Kind.values().toList() + null
        kinds.forEach { k ->
            suggestFollowUps(k).forEach { h ->
                banned.forEach { b ->
                    assertTrue("$k 的建议「$h」含泛问词 $b", !h.contains(b))
                }
                assertTrue("建议过长：$h", h.length <= 12)
            }
        }
    }

    @Test
    fun `不同类型给的建议不雷同`() {
        val java = suggestFollowUps(CrashEpisode.Kind.JAVA)
        val anr = suggestFollowUps(CrashEpisode.Kind.ANR)
        val native = suggestFollowUps(CrashEpisode.Kind.NATIVE)
        assertEquals(0, java.intersect(anr.toSet()).size)
        assertEquals(0, java.intersect(native.toSet()).size)
        assertEquals(0, anr.intersect(native.toSet()).size)
    }

    @Test
    fun `未知类型也有建议不会空白`() {
        assertTrue(suggestFollowUps(null).isNotEmpty())
        assertTrue(suggestFollowUps(CrashEpisode.Kind.UNKNOWN).isNotEmpty())
    }
}
