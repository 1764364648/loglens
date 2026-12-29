package dev.loglens.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `pm grant READ_LOGS` 的失败原因翻译。
 *
 * 这几句报错是所有踩坑帖的公共部分，验证的是「每种失败都会被认出来、且给出可执行的下一步」，
 * 而不是把人打发去重装。
 */
class GrantErrorTest {

    @Test
    fun `清单没声明权限时报声明缺失`() {
        val stderr = """
            Exception occurred while executing 'grant':
            java.lang.SecurityException: Package dev.loglens has not requested permission android.permission.READ_LOGS
        """.trimIndent()
        val text = ShellRunner.explainGrantError(255, stderr, "")
        assertTrue(text, text.contains("没有在清单里声明"))
    }

    @Test
    fun `签名级权限被收紧时提示换通道`() {
        val stderr = "java.lang.SecurityException: Permission android.permission.READ_LOGS is not a changeable permission type"
        val text = ShellRunner.explainGrantError(255, stderr, "")
        assertTrue(text, text.contains("不接受 pm grant"))
        assertTrue(text, text.contains("root 或 Shizuku"))
    }

    @Test
    fun `MIUI 缺 GRANT_RUNTIME_PERMISSIONS 时提示开安全设置`() {
        val stderr = "SecurityException: grantRuntimePermission: Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS"
        val text = ShellRunner.explainGrantError(255, stderr, "")
        assertTrue(text, text.contains("USB 调试（安全设置）"))
    }

    @Test
    fun `命令成功但权限没生效`() {
        val text = ShellRunner.explainGrantError(0, "", "")
        assertTrue(text, text.contains("没生效"))
    }

    @Test
    fun `未知包名指出包名问题`() {
        val text = ShellRunner.explainGrantError(255, "java.lang.IllegalArgumentException: Unknown package: dev.nope", "")
        assertTrue(text, text.contains("找不到这个包名"))
    }

    @Test
    fun `其它报错原样取首行`() {
        val text = ShellRunner.explainGrantError(1, "  something weird happened  \nsecond line", "")
        assertEquals("something weird happened", text)
    }

    @Test
    fun `DUMP 探针把 Permission Denial 判为不可用`() {
        val text = "Permission Denial: can't dump activity manager from from pid=1234, uid=10234"
        assertFalse(ShellRunner.dumpProbeOk(0, text))
    }

    @Test
    fun `DUMP 探针在有输出且无拒绝时判为可用`() {
        val text = "ACTIVITY MANAGER LAST ANR (dumpsys activity lastanr)\n  ANR in com.example"
        assertTrue(ShellRunner.dumpProbeOk(0, text))
    }

    @Test
    fun `DUMP 探针退出码非零直接判不可用`() {
        assertFalse(ShellRunner.dumpProbeOk(1, ""))
    }

    @Test
    fun `掉线提醒两种情况都有标题和说明`() {
        val revoked = ShellRunner.Health.REVOKED
        val degraded = ShellRunner.Health.DEGRADED
        assertTrue(ShellRunner.healthTitle(revoked).isNotBlank())
        assertTrue(ShellRunner.healthDetail(revoked).isNotBlank())
        assertTrue(ShellRunner.healthTitle(degraded).isNotBlank())
        assertTrue(ShellRunner.healthDetail(degraded).isNotBlank())
        assertTrue(ShellRunner.healthTitle(ShellRunner.Health.OK).isNotBlank())
        assertTrue(ShellRunner.healthTitle(ShellRunner.Health.UNKNOWN).isBlank())
    }
}
