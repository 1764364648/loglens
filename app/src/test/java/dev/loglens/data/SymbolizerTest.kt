package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 崩溃堆栈符号化：R8 mapping 与 native 符号两条线，都按纯文本/纯数据测 */
class SymbolizerTest {

    private val mapping = """
        com.foo.Bar -> a.b.c:
            int count -> a
            java.lang.String name -> b
            12:34:void run(int) -> c
                12:12 -> 4:4
            9:9:void crash() -> d
    """.trimIndent()

    @Test
    fun `mapping 还原类名 方法名 与行号`() {
        val map = RetraceMap.parse(mapping)
        val stack = """
            java.lang.RuntimeException: boom
            	at a.b.c.c(SourceFile:4)
            	at a.b.c.d(SourceFile:9)
            Caused by: a.b.c: inner
        """.trimIndent()
        val out = map.retrace(stack)
        assertTrue(out, out.contains("at com.foo.Bar.run(Bar.kt:12)"))
        assertTrue(out, out.contains("at com.foo.Bar.crash(Bar.kt:9)"))
        assertTrue(out, out.contains("Caused by: com.foo.Bar: inner"))
        assertFalse(out.contains("a.b.c"))
    }

    @Test
    fun `真实 R8 新格式 混淆行区间写在方法行尾也能还原`() {
        // 抽自 1.5.2 真实构建产物 mapping.txt（dev.loglens 那部分），含 sourceFile 注释行与数组类型字段
        val real = """
            dev.loglens.data.Symbolizer -> t4.y1:
            # {"id":"sourceFile","fileName":"Symbolizer.kt"}
                dev.loglens.data.Symbolizer INSTANCE -> a
                  # {"id":"com.android.tools.r8.residualsignature","signature":"Lt4/y1;"}
                18:24:void <init>(java.lang.String):310:310 -> <init>
                25:32:void run(int):56:60 -> f
                7:7:void crash() -> h
                int[] lines -> i
            dev.loglens.data.SymbolizerKt${'$'}${'$'}ExternalSyntheticLambda0 -> t4.z1:
                1:3:void invoke() -> b
        """.trimIndent()
        val map = RetraceMap.parse(real)
        val stack = """
            java.lang.IllegalStateException: boom
            	at t4.y1.<init>(SourceFile:310)
            	at t4.y1.f(SourceFile:58)
            	at t4.y1.h(SourceFile:7)
            	at t4.z1.b(SourceFile:2)
        """.trimIndent()
        val out = map.retrace(stack)
        // 单行方法：混淆 310 → 原 18
        assertTrue(out, out.contains("at dev.loglens.data.Symbolizer.<init>(Symbolizer.kt:18)"))
        // 区间方法：56..60 ↔ 25..32，偏移 2 → 27
        assertTrue(out, out.contains("at dev.loglens.data.Symbolizer.run(Symbolizer.kt:27)"))
        // 单行方法没有行号差，起点即真相
        assertTrue(out, out.contains("at dev.loglens.data.Symbolizer.crash(Symbolizer.kt:7)"))
        // 合成类原名保留 ${'$'}${'$'}，文件名取外层 SymbolizerKt
        assertTrue(out, out.contains("SymbolizerKt${'$'}${'$'}ExternalSyntheticLambda0.invoke(SymbolizerKt.kt:2)"))
        assertFalse(out.contains("t4."))
    }

    @Test
    fun `没导入 mapping 时原样返回`() {
        val map = RetraceMap.parse("")
        val stack = "at a.b.c.a(SourceFile:4)"
        assertEquals(stack, map.retrace(stack))
    }

    @Test
    fun `native 帧按模块偏移补符号名`() {
        val elf = ElfSymbols.forTest(
            listOf(
                Triple(0x1000L, 0x40L, "Foo::Draw()"),
                Triple(0x14500L, 0x200L, "Renderer::Run()")
            )
        )
        val text = """
            #00 pc 0000000000014560  base.apk!libfoo.so
            #01 pc 0000000000001010  base.apk!libfoo.so (Foo::Draw()+16)
        """.trimIndent()
        val out = retraceNative(text, mapOf("libfoo.so" to elf))
        // 0x14560 落在 Renderer::Run（0x14500+0x200）区间内
        assertTrue(out, out.contains("→ Renderer::Run()"))
        // 已经有符号的帧不再重复追加
        assertEquals(1, out.split("→").size - 1)
    }

    @Test
    fun `native 符号区间外的偏移不硬认`() {
        val elf = ElfSymbols.forTest(listOf(Triple(0x1000L, 0x10L, "Foo::Draw()")))
        assertNull(elf.lookup(0x2000L))
        assertNotNull(elf.lookup(0x1004L))
    }

    private fun entry(message: String, level: LogLevel = LogLevel.ERROR, crash: Boolean = false) =
        LogEntry(
            id = 1,
            time = "12-29 10:00:00.000",
            pid = 100,
            tid = 101,
            level = level,
            tag = "test",
            message = message,
            isCrash = crash
        )

    @Test
    fun `单行解释认得真崩溃与普通错误日志`() {
        val crash = Explains.explain(entry("FATAL EXCEPTION: main", crash = true))
        assertNotNull(crash)
        assertTrue(crash!!.title.contains("Java"))

        val npe = Explains.explain(entry("java.lang.NullPointerException: attempt to invoke"))
        assertNotNull(npe)
        assertTrue(npe!!.title.contains("NullPointer"))

        // 普通 E 行没有具体解释，但兜底要明确说「不是崩溃」
        val plain = entry("attributionTag not declared in manifest")
        assertNull(Explains.explain(plain))
        val fb = Explains.fallback(plain)
        assertNotNull(fb)
        assertTrue(fb!!.title.contains("不是崩溃"))
    }
}
