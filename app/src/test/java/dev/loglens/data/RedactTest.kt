package dev.loglens.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脱敏既要不漏（标识符必须换掉），也要不误伤（正经 hex 数据别动）。
 *
 * 现场背景：老实现里「长串」= 任意 16 位以上十六进制，无上下文判断，
 * 于是 dump、指针、堆栈地址全被吃掉；而 UUID 因为带 `-` 反而一条都不中。
 */
class RedactTest {

    @Test
    fun `key 与 bearer 仍然按值脱敏`() {
        assertEquals("api_key=<已脱敏>", Redact.redact("api_key=sk-abcdef1234567890"))
        assertEquals("Authorization: Bearer <已脱敏>", Redact.redact("Authorization: Bearer abcdef123456789"))
    }

    @Test
    fun `邮箱与手机号仍然替换`() {
        assertEquals("联系 <邮箱>", Redact.redact("联系 zhangsan@example.com"))
        assertEquals("tel <手机号>", Redact.redact("tel 13800138000"))
    }

    @Test
    fun `没有上下文的长 hex 不被动`() {
        // 附近没有 id/token/session 之类的词：正经数据，不要动
        val line = "draw payload 9f8a1c3d5e7b2a6f4c8d1e0b done"
        assertEquals(line, Redact.redact(line))
        // 32 位无上下文（像校验和）也不动
        val sum = "checksum d41d8cd98f00b204e9800998ecf8427e ok"
        assertEquals(sum, Redact.redact(sum))
    }

    @Test
    fun `有上下文词的长 hex 会换掉且留指纹`() {
        val out = Redact.redact("session=9f8a1c3d5e7b2a6f4c8d1e0b open")
        assertTrue(out.contains("<hex:"))
        assertFalse(out.contains("9f8a1c3d5e7b2a6f4c8d1e0b"))
    }

    @Test
    fun `同一原值在同一段里得到同一个码`() {
        val v = "9f8a1c3d5e7b2a6f4c8d1e0b3a5c7d9e"
        val a = Redact.redact("device_id=$v")
        val b = Redact.redact("device_id=$v")
        assertEquals(a, b)
    }

    @Test
    fun `不同原值得到不同的码`() {
        val a = Redact.redact("device_id=9f8a1c3d5e7b2a6f4c8d1e0b3a5c7d9e")
        val b = Redact.redact("device_id=11111111222222223333333344444444")
        assertFalse(a == b)
    }

    @Test
    fun `UUID 整体识别`() {
        val out = Redact.redact("install 550e8400-e29b-41d4-a716-446655440000")
        assertTrue(out.contains("<uuid:"))
        assertFalse(out.contains("550e8400-e29b-41d4-a716-446655440000"))
    }

    @Test
    fun `精确长度的哈希按类型标注`() {
        val md5 = "d41d8cd98f00b204e9800998ecf8427e"
        assertTrue(Redact.redact("sig $md5").contains("<md5:"))
        val sha1 = "da39a3ee5e6b4b0d3255bfef95601890afd80709"
        assertTrue(Redact.redact("sig $sha1").contains("<sha1:"))
        val sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertTrue(Redact.redact("sig $sha256").contains("<sha256:"))
    }

    @Test
    fun `堆栈帧里的地址不被动`() {
        val line = "    at com.example.Foo.bar(Foo.kt:123) addr 0000007fbc4a1c20"
        assertEquals(line, Redact.redact(line))
    }

    @Test
    fun `十六进制指针不被动`() {
        val line = "ptr 0x9f8a1c3d5e7b2a6f"
        assertEquals(line, Redact.redact(line))
    }

    @Test
    fun `一整行 dump 不逐个换`() {
        val line = "9f8a1c3d5e7b2a6f 4c8d1e0b3a5c7d9e 1111222233334444 5555666677778888"
        assertEquals(line, Redact.redact(line))
    }

    @Test
    fun `全是同一个字符的填充串不换`() {
        val line = "session=0000000000000000"
        assertEquals(line, Redact.redact(line))
    }
}
