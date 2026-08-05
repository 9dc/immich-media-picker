package io.github.immichmediapicker.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.immichmediapicker.BuildConfig
import io.github.immichmediapicker.R
import io.github.immichmediapicker.data.ImmichConfig
import io.github.immichmediapicker.data.ImmichRepository
import io.github.immichmediapicker.databinding.ActivitySetupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SetupActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySetupBinding
    private val repository by lazy { ImmichRepository.get(applicationContext) }

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        repository.invalidateLocalMedia()
        updateMediaPermissionUi()
        lifecycleScope.launch(Dispatchers.IO) { repository.warmLocalMediaIndex() }
    }

    private val pickerTest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.adbCommands.text = ActivationCommands.enable(BuildConfig.APPLICATION_ID)
        binding.serverUrl.doAfterTextChanged { value ->
            binding.httpWarning.visibility = if (value?.trim()?.startsWith("http://") == true) View.VISIBLE else View.GONE
            binding.serverLayout.error = null
        }
        binding.apiKey.doAfterTextChanged { binding.apiKeyLayout.error = null }
        binding.connectButton.setOnClickListener { connect() }
        binding.disconnectButton.setOnClickListener { confirmDisconnect() }
        binding.grantMediaButton.setOnClickListener {
            permissionRequest.launch(
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                ),
            )
        }
        binding.copyCommandsButton.setOnClickListener { copyCommands() }
        binding.testPickerButton.setOnClickListener { openSystemPicker() }
        binding.refreshButton.setOnClickListener { forceRefresh() }

        updateConnectionUi(repository.connection())
        updateMediaPermissionUi()
    }

    override fun onResume() {
        super.onResume()
        updateMediaPermissionUi()
    }

    private fun connect() {
        val serverUrl = binding.serverUrl.text?.toString().orEmpty().trim()
        val apiKey = binding.apiKey.text?.toString().orEmpty().trim()
        var invalid = false
        if (serverUrl.isBlank()) {
            binding.serverLayout.error = getString(R.string.server_url)
            invalid = true
        }
        if (apiKey.isBlank()) {
            binding.apiKeyLayout.error = getString(R.string.api_key)
            invalid = true
        }
        if (invalid) return

        setConnecting(true)
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { repository.connect(serverUrl, apiKey) }
            }
            setConnecting(false)
            result.onSuccess { config ->
                binding.apiKey.text?.clear()
                updateConnectionUi(config)
                notifyProviderChanged()
            }.onFailure { error ->
                binding.connectionStatus.text = getString(
                    R.string.connection_failed,
                    error.message?.take(240) ?: error.javaClass.simpleName,
                )
            }
        }
    }

    private fun confirmDisconnect() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.disconnect)
            .setMessage(R.string.disconnect_confirmation)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.disconnect) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repository.disconnect() }
                    binding.serverUrl.text?.clear()
                    binding.apiKey.text?.clear()
                    updateConnectionUi(null)
                    notifyProviderChanged()
                }
            }
            .show()
    }

    private fun setConnecting(connecting: Boolean) {
        binding.connectProgress.visibility = if (connecting) View.VISIBLE else View.GONE
        binding.connectButton.isEnabled = !connecting
        binding.serverLayout.isEnabled = !connecting
        binding.apiKeyLayout.isEnabled = !connecting
        if (connecting) binding.connectionStatus.setText(R.string.connecting)
    }

    private fun updateConnectionUi(config: ImmichConfig?) {
        val connected = config != null
        if (config == null) {
            binding.connectionStatus.setText(R.string.not_connected)
        } else {
            binding.connectionStatus.text = getString(
                R.string.connection_ready,
                config.accountName,
                config.serverVersion,
            )
            binding.serverUrl.setText(config.serverUrl)
        }
        binding.serverLayout.isEnabled = !connected
        binding.apiKeyLayout.visibility = if (connected) View.GONE else View.VISIBLE
        binding.connectButton.visibility = if (connected) View.GONE else View.VISIBLE
        binding.disconnectButton.visibility = if (connected) View.VISIBLE else View.GONE
        binding.refreshButton.isEnabled = connected
        binding.testPickerButton.isEnabled = connected
    }

    private fun updateMediaPermissionUi() {
        val granted = repository.hasFullLocalMediaAccess
        binding.mediaPermissionStatus.setText(
            if (granted) R.string.media_access_granted else R.string.media_access_missing,
        )
        binding.grantMediaButton.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun copyCommands() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Immich Photo Picker ADB setup", binding.adbCommands.text))
        Toast.makeText(this, R.string.commands_copied, Toast.LENGTH_SHORT).show()
    }

    private fun openSystemPicker() {
        val intent = Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }
        runCatching { pickerTest.launch(intent) }.onFailure {
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun forceRefresh() {
        repository.forceFullRefresh()
        notifyProviderChanged()
        Toast.makeText(this, R.string.refresh_requested, Toast.LENGTH_SHORT).show()
    }

    private fun notifyProviderChanged() {
        contentResolver.notifyChange(
            "content://${BuildConfig.APPLICATION_ID}.cloudmedia".toUri(),
            null,
        )
    }
}
