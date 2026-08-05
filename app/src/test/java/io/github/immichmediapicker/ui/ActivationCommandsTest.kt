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

    @Test
    fun `legacy activation uses put for the same four values`() {
        val packageName = "io.github.immichmediapicker"
        val commands = ActivationCommands.legacyEnable(packageName).lines()

        assertEquals(5, commands.size)
        assertEquals(
            "adb shell device_config put mediaprovider allowed_cloud_providers $packageName",
            commands[0],
        )
        assertEquals(
            "adb shell device_config put storage_native_boot cloud_media_feature_enabled true",
            commands[3],
        )
        assertEquals("adb reboot", commands[4])
    }
}
