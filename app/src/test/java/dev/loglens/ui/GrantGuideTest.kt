package dev.loglens.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantGuideTest {
    @Test
    fun `adb 命令覆盖两个权限且带包名`() {
        val text = adbGrantCommands("dev.loglens")
        val lines = text.lines()
        assertEquals(2, lines.size)
        assertEquals("adb shell pm grant dev.loglens android.permission.READ_LOGS", lines[0])
        assertEquals("adb shell pm grant dev.loglens android.permission.DUMP", lines[1])
        assertTrue(lines.all { it.startsWith("adb shell pm grant ") })
    }
}
