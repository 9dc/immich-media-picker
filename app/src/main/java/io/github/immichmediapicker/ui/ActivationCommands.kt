package io.github.immichmediapicker.ui

object ActivationCommands {
    fun enable(packageName: String): String = listOf(
        "adb shell device_config override mediaprovider allowed_cloud_providers $packageName",
        "adb shell device_config override mediaprovider cloud_media_feature_enabled true",
        "adb shell device_config override storage_native_boot allowed_cloud_providers $packageName",
        "adb shell device_config override storage_native_boot cloud_media_feature_enabled true",
        "adb reboot",
    ).joinToString("\n")

    fun legacyEnable(packageName: String): String = listOf(
        "adb shell device_config put mediaprovider allowed_cloud_providers $packageName",
        "adb shell device_config put mediaprovider cloud_media_feature_enabled true",
        "adb shell device_config put storage_native_boot allowed_cloud_providers $packageName",
        "adb shell device_config put storage_native_boot cloud_media_feature_enabled true",
        "adb reboot",
    ).joinToString("\n")
}
