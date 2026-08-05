package io.github.immichmediapicker.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationCommandsTest {
    @Test
    fun `activation configures both Android namespaces`() {
        val packageName = "io.github.immichmediapicker.debug"
        val commands = ActivationCommands.enable(packageName)

        assertTrue(commands.contains("override mediaprovider allowed_cloud_providers $packageName"))
        assertTrue(commands.contains("override storage_native_boot allowed_cloud_providers $packageName"))
        assertEquals(2, commands.lineSequence().count { it.contains(packageName) })
        assertTrue(commands.endsWith("adb reboot"))
    }
}
