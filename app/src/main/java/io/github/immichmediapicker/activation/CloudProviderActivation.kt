package io.github.immichmediapicker.activation

data class DeviceConfigSetting(
    val namespace: String,
    val key: String,
    val value: String,
)

object CloudProviderActivation {
    fun settings(packageName: String): List<DeviceConfigSetting> = listOf(
        DeviceConfigSetting("mediaprovider", "allowed_cloud_providers", packageName),
        DeviceConfigSetting("mediaprovider", "cloud_media_feature_enabled", "true"),
        DeviceConfigSetting("storage_native_boot", "allowed_cloud_providers", packageName),
        DeviceConfigSetting("storage_native_boot", "cloud_media_feature_enabled", "true"),
    )

    fun adbCommands(packageName: String, operation: String): String = buildList {
        settings(packageName).forEach { setting ->
            add(
                "adb shell device_config $operation ${setting.namespace} " +
                    "${setting.key} ${setting.value}",
            )
        }
        add("adb reboot")
    }.joinToString("\n")
}
