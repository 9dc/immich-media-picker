package io.github.immichmediapicker.ui

import io.github.immichmediapicker.activation.CloudProviderActivation

object ActivationCommands {
    fun enable(packageName: String): String =
        CloudProviderActivation.adbCommands(packageName, "override")

    fun legacyEnable(packageName: String): String =
        CloudProviderActivation.adbCommands(packageName, "put")
}
