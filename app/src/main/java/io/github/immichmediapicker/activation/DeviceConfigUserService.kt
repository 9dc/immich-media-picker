package io.github.immichmediapicker.activation

import android.content.Context
import android.os.RemoteException
import androidx.annotation.Keep
import io.github.immichmediapicker.BuildConfig
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@Keep
class DeviceConfigUserService() : IActivationService.Stub() {
    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    override fun activate(): String {
        val settings = CloudProviderActivation.settings(BuildConfig.APPLICATION_ID)
        val overrideFailure = applyAndVerify(settings, "override")
        if (overrideFailure == null) return "override"
        val putFailure = applyAndVerify(settings, "put")
        if (putFailure == null) return "put"
        throw RemoteException(
            "DeviceConfig activation failed. override: $overrideFailure; put: $putFailure",
        )
    }

    private fun applyAndVerify(
        settings: List<DeviceConfigSetting>,
        operation: String,
    ): String? {
        apply(settings, operation)?.let { return it }
        settings.forEach { setting ->
            val result = runDeviceConfig("get", setting.namespace, setting.key)
            val actual = result.output.lineSequence().lastOrNull()?.trim().orEmpty()
            if (!result.successful || actual != setting.value) {
                return "could not verify ${setting.namespace}/${setting.key}"
            }
        }
        return null
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun apply(settings: List<DeviceConfigSetting>, operation: String): String? {
        settings.forEach { setting ->
            val result = runDeviceConfig(
                operation,
                setting.namespace,
                setting.key,
                setting.value,
            )
            if (!result.successful) {
                val detail = result.output.take(180).ifBlank { "exit code ${result.exitCode}" }
                return "${setting.namespace}/${setting.key}: $detail"
            }
        }
        return null
    }

    private fun runDeviceConfig(vararg arguments: String): CommandResult {
        val process = try {
            ProcessBuilder(listOf(DEVICE_CONFIG_BINARY, *arguments))
                .redirectErrorStream(true)
                .start()
        } catch (error: Exception) {
            return CommandResult(-1, error.message.orEmpty(), false)
        }
        val outputBuffer = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { stream ->
                    outputBuffer.append(stream.readText())
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(500)
            return CommandResult(-1, "command timed out", false)
        }
        reader.join(1_000)
        val output = outputBuffer.toString().trim()
        val failedInOutput = listOf("error", "unknown command", "invalid command")
            .any { output.contains(it, ignoreCase = true) }
        return CommandResult(process.exitValue(), output, process.exitValue() == 0 && !failedInOutput)
    }

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val successful: Boolean,
    )

    companion object {
        private const val DEVICE_CONFIG_BINARY = "/system/bin/device_config"
        private const val COMMAND_TIMEOUT_SECONDS = 10L
    }
}
