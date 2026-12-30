package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 就地读 dex：这是「没有 mapping.txt 也能看懂别人 App 崩溃」的唯一一条路。
 * 测试用的是一个真 dex（javac + d8 现编的 Probe.class），不是伪造结构。
 */
class DexProbeTest {

    private fun dex(): ByteArray = javaClass.classLoader!!.getResourceAsStream("probe.dex")!!.use { it.readBytes() }

    @Test
    fun `能读出方法体里调用的框架方法和字符串常量`() {
        val insight = DexProbe.findInDex(dex(), "LProbe;", "run")
        assertNotNull(insight)
        val i = insight!!
        assertEquals("Probe.java", i.sourceFile)
        // 名字没被混淆的调用必须抓出来：崩溃原因基本就藏在这几行里
        assertTrue(i.calls.toString(), i.calls.any { it == "java.lang.String.length" })
        assertTrue(i.calls.toString(), i.calls.any { it == "java.lang.String.trim" })
        assertTrue(i.strings.toString(), i.strings.any { it.contains("sku-price-too-long") })
    }

    @Test
    fun `sourceFile 真实名可读 混淆包里会变成 r8-map-id`() {
        // 未混淆的包：dex 里 source_file 就是真文件名，能白拿
        val i = DexProbe.findInDex(dex(), "LProbe;", "run")!!
        assertEquals("Probe.java", i.sourceFile)
        // 混淆包的实测形态（本项目 1.5.3 的 release dex 里就是这个）：
        //   source_file = r8-map-id-<构建hash>
        // 所以「靠 sourceFile 猜源文件」对混淆包是无效的，这里只固化这个事实
        val obfuscatedSample = "r8-map-id-6d8eb0ff6e16e48fab6299e52831f98715d58d29549124d12b36bb50a2701861"
        assertTrue(obfuscatedSample.startsWith("r8-map-id-"))
    }

    @Test
    fun `类或方法不存在时返回 null 不抛异常`() {
        assertNull(DexProbe.findInDex(dex(), "LNotThere;", "run"))
        assertNull(DexProbe.findInDex(dex(), "LProbe;", "noSuchMethod"))
    }

    @Test
    fun `截断或垃圾输入不会崩`() {
        assertNull(DexProbe.findInDex(ByteArray(0), "LProbe;", "run"))
        assertNull(DexProbe.findInDex(ByteArray(200) { 0x7f }, "LProbe;", "run"))
        val half = dex().copyOf(400)
        assertNull(DexProbe.findInDex(half, "LProbe;", "run"))
    }

    @Test
    fun `把一段读出来的东西压成一句话`() {
        val i = DexProbe.Insight(
            classDesc = "Lt4/y1;",
            method = "f",
            sourceFile = "r8-map-id-abcd",
            calls = listOf("android.content.Context.getAssets", "java.io.File.exists", "t4.y1.a"),
            strings = listOf("mapping.txt")
        )
        val s = i.summary()!!
        assertTrue(s, s.contains("android.content.Context.getAssets"))
        assertTrue(s, s.contains("mapping.txt"))
        // 混淆名不进「框架调用」这一栏，避免把 a.b.c 当成人话
        assertTrue(i.frameworkCalls().none { it.startsWith("t4.y1") })
    }
}
