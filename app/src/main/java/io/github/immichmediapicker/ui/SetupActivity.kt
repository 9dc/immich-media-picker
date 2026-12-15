package io.github.immichmediapicker.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.provider.MediaStore
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.immichmediapicker.BuildConfig
import io.github.immichmediapicker.R
import io.github.immichmediapicker.activation.DeviceConfigUserService
import io.github.immichmediapicker.activation.IActivationService
import io.github.immichmediapicker.data.ImmichConfig
import io.github.immichmediapicker.data.ImmichRepository
import io.github.immichmediapicker.databinding.ActivitySetupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class SetupActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySetupBinding
    private val repository by lazy { ImmichRepository.get(applicationContext) }
    private var shizukuActivationRunning = false
    private var shizukuServiceConnected = false
    private var shizukuAttempt = 0

    private val shizukuUserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, DeviceConfigUserService::class.java.name),
        )
            .daemon(false)
            .tag("immich-media-picker-activation")
            .processNameSuffix("activation")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            if (!isDestroyed) updateShizukuUi()
        }
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (shizukuActivationRunning) {
                finishShizukuActivation(
                    Result.failure(IllegalStateException(getString(R.string.shizuku_service_disconnected))),
                )
            } else {
                updateShizukuUi()
            }
        }
    }
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, result ->
        if (requestCode != SHIZUKU_PERMISSION_REQUEST) return@OnRequestPermissionResultListener
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            if (result == PackageManager.PERMISSION_GRANTED) {
                activateWithShizuku()
            } else {
                updateShizukuUi()
                binding.shizukuStatus.setText(R.string.shizuku_permission_denied)
            }
        }
    }

    private val shizukuServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            runOnUiThread {
                if (isDestroyed || !shizukuActivationRunning || shizukuServiceConnected) return@runOnUiThread
                shizukuServiceConnected = true
                if (!service.pingBinder()) {
                    finishShizukuActivation(Result.failure(IllegalStateException("Invalid service binder")))
                    return@runOnUiThread
                }
                val activationService = IActivationService.Stub.asInterface(service)
                lifecycleScope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) { activationService.activate() }
                    }
                    finishShizukuActivation(result)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            runOnUiThread {
                if (!isDestroyed && shizukuActivationRunning) {
                    finishShizukuActivation(
                        Result.failure(IllegalStateException(getString(R.string.shizuku_service_disconnected))),
                    )
                }
            }
        }
    }

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        repository.invalidateLocalMedia()
        updateMediaPermissionUi()
        lifecycleScope.launch(Dispatchers.IO) { repository.warmLocalMediaIndex() }
    }

    private val pickerTest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        binding.adbCommands.text = ActivationCommands.enable(BuildConfig.APPLICATION_ID)
        binding.serverUrl.doAfterTextChanged { value ->
            binding.httpWarning.visibility =
                if (value?.trim()?.startsWith("http://", ignoreCase = true) == true) View.VISIBLE else View.GONE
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
        binding.pickerSettingsButton.setOnClickListener { openPickerSettings() }
        binding.shizukuButton.setOnClickListener { handleShizukuAction() }
        binding.refreshButton.setOnClickListener { forceRefresh() }

        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        binding.refreshButton.isEnabled = false
        binding.testPickerButton.isEnabled = false
        lifecycleScope.launch {
            val config = withContext(Dispatchers.IO) { repository.connection() }
            updateConnectionUi(config)
        }
    }

    override fun onResume() {
        super.onResume()
        updateMediaPermissionUi()
        updateActivationUi()
        updateShizukuUi()
        updateCacheUi()
        updateSyncUi()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        if (shizukuActivationRunning) {
            shizukuActivationRunning = false
            shizukuServiceConnected = false
            runCatching {
                Shizuku.unbindUserService(
                    shizukuUserServiceArgs,
                    shizukuServiceConnection,
                    true,
                )
            }
        }
        super.onDestroy()
    }

    private fun applySystemBarInsets() {
        val container = binding.contentContainer
        val baseLeft = container.paddingLeft
        val baseTop = container.paddingTop
        val baseRight = container.paddingRight
        val baseBottom = container.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            container.updatePadding(
                left = baseLeft + bars.left,
                top = baseTop + bars.top,
                right = baseRight + bars.right,
                bottom = baseBottom + bars.bottom,
            )
            insets
        }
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
                withContext(Dispatchers.IO) {
                    repository.connect(serverUrl, apiKey).also {
                        repository.notifyPickerOfChanges()
                    }
                }
            }
            setConnecting(false)
            result.onSuccess { config ->
                binding.apiKey.text?.clear()
                updateConnectionUi(config)
                updateCacheUi()
                updateSyncUi()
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
                    withContext(Dispatchers.IO) {
                        repository.disconnect()
                        repository.notifyPickerOfChanges()
                    }
                    binding.serverUrl.text?.clear()
                    binding.apiKey.text?.clear()
                    updateConnectionUi(null)
                    updateCacheUi()
                    updateSyncUi()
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

    private fun updateActivationUi() {
        lifecycleScope.launch {
            val authority = "${BuildConfig.APPLICATION_ID}.cloudmedia"
            val statusRes = withContext(Dispatchers.IO) {
                val supported = runCatching {
                    MediaStore.isSupportedCloudMediaProviderAuthority(contentResolver, authority)
                }.getOrDefault(false)
                val current = supported && runCatching {
                    MediaStore.isCurrentCloudMediaProviderAuthority(contentResolver, authority)
                }.getOrDefault(false)
                when {
                    current -> R.string.activation_status_active
                    supported -> R.string.activation_status_select
                    else -> R.string.activation_status_inactive
                }
            }
            binding.activationStatus.setText(statusRes)
        }
    }

    private fun openPickerSettings() {
        runCatching {
            startActivity(Intent(MediaStore.ACTION_PICK_IMAGES_SETTINGS))
        }.onFailure {
            Toast.makeText(this, R.string.picker_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun handleShizukuAction() {
        if (shizukuActivationRunning) return
        if (!isShizukuBinderAvailable()) {
            openShizukuManager()
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            openShizukuManager()
            return
        }

        val permission = runCatching { Shizuku.checkSelfPermission() }.getOrElse { error ->
            showShizukuFailure(error)
            return
        }
        if (permission == PackageManager.PERMISSION_GRANTED) {
            activateWithShizuku()
        } else if (runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)) {
            binding.shizukuStatus.setText(R.string.shizuku_permission_denied)
            openShizukuManager()
        } else {
            runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST) }
                .onFailure(::showShizukuFailure)
        }
    }

    private fun activateWithShizuku() {
        if (shizukuActivationRunning || !isShizukuBinderAvailable()) return
        shizukuActivationRunning = true
        shizukuServiceConnected = false
        val attempt = ++shizukuAttempt
        updateShizukuUi()
        runCatching {
            Shizuku.bindUserService(shizukuUserServiceArgs, shizukuServiceConnection)
        }.onFailure { error ->
            finishShizukuActivation(Result.failure(error))
            return
        }
        lifecycleScope.launch {
            delay(SHIZUKU_BIND_TIMEOUT_MS)
            if (
                shizukuActivationRunning &&
                !shizukuServiceConnected &&
                shizukuAttempt == attempt
            ) {
                finishShizukuActivation(
                    Result.failure(IllegalStateException(getString(R.string.shizuku_timeout))),
                )
            }
        }
    }

    private fun finishShizukuActivation(result: Result<String>) {
        if (!shizukuActivationRunning) return
        shizukuActivationRunning = false
        shizukuServiceConnected = false
        runCatching {
            Shizuku.unbindUserService(
                shizukuUserServiceArgs,
                shizukuServiceConnection,
                true,
            )
        }
        updateActivationUi()
        updateShizukuUi()
        result.onSuccess { operation ->
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.shizuku_activation_saved)
                .setMessage(getString(R.string.shizuku_activation_saved_message, operation))
                .setNegativeButton(android.R.string.ok, null)
                .setPositiveButton(R.string.open_picker_settings) { _, _ -> openPickerSettings() }
                .show()
        }.onFailure(::showShizukuFailure)
    }

    private fun updateShizukuUi() {
        if (shizukuActivationRunning) {
            binding.shizukuStatus.setText(R.string.shizuku_activating)
            binding.shizukuProgress.visibility = View.VISIBLE
            binding.shizukuButton.isEnabled = false
            return
        }

        binding.shizukuProgress.visibility = View.GONE
        binding.shizukuButton.isEnabled = true
        if (!isShizukuBinderAvailable()) {
            binding.shizukuStatus.setText(R.string.shizuku_not_running)
            binding.shizukuButton.setText(R.string.open_shizuku)
            return
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            binding.shizukuStatus.setText(R.string.shizuku_unsupported)
            binding.shizukuButton.setText(R.string.open_shizuku)
            return
        }

        val permissionGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (permissionGranted) {
            binding.shizukuStatus.setText(R.string.shizuku_ready)
            binding.shizukuButton.setText(R.string.activate_with_shizuku)
        } else {
            val denied = runCatching { Shizuku.shouldShowRequestPermissionRationale() }
                .getOrDefault(false)
            binding.shizukuStatus.setText(
                if (denied) R.string.shizuku_permission_denied else R.string.shizuku_permission_needed,
            )
            binding.shizukuButton.setText(
                if (denied) R.string.open_shizuku else R.string.grant_shizuku_access,
            )
        }
    }

    private fun isShizukuBinderAvailable(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun openShizukuManager() {
        val managerIntent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE_NAME)
            ?: Intent(Intent.ACTION_VIEW, SHIZUKU_DOWNLOAD_URL.toUri())
        runCatching { startActivity(managerIntent) }.onFailure {
            Toast.makeText(this, R.string.shizuku_manager_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun showShizukuFailure(error: Throwable) {
        val detail = error.message
            ?.lineSequence()
            ?.firstOrNull()
            ?.take(240)
            ?.ifBlank { null }
            ?: error.javaClass.simpleName
        binding.shizukuStatus.text = getString(R.string.shizuku_activation_failed, detail)
    }

    private fun updateCacheUi() {
        binding.cacheSummary.setText(R.string.cache_loading)
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) { repository.cacheStats() }
            binding.cacheSummary.text = getString(
                R.string.cache_summary,
                Formatter.formatFileSize(this@SetupActivity, stats.previews.usedBytes),
                Formatter.formatFileSize(this@SetupActivity, stats.previews.maximumBytes),
                Formatter.formatFileSize(this@SetupActivity, stats.originals.usedBytes),
                Formatter.formatFileSize(this@SetupActivity, stats.originals.maximumBytes),
            )
        }
    }

    private fun updateSyncUi() {
        binding.syncStatus.setText(R.string.sync_status_loading)
        lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) {
                repository.connection()?.let { repository.syncStatus() }
            }
            if (status == null) {
                binding.syncStatus.setText(R.string.sync_status_not_connected)
                return@launch
            }
            val mode = getString(
                if (status.usesSyncStream) R.string.sync_status_stream else R.string.sync_status_periodic,
            )
            val lastCheck = status.lastPollMillis?.let {
                getString(
                    R.string.sync_status_last_check,
                    DateUtils.getRelativeTimeSpanString(
                        it,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                    ),
                )
            } ?: getString(R.string.sync_status_never_checked)
            binding.syncStatus.text = "$mode\n$lastCheck"
        }
    }

    private fun copyCommands() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Immich Photo Picker ADB setup", binding.adbCommands.text))
        Toast.makeText(this, R.string.commands_copied, Toast.LENGTH_SHORT).show()
    }

    private fun openSystemPicker() {
        val intent = Intent(MediaStore.ACTION_PICK_IMAGES)
        runCatching { pickerTest.launch(intent) }.onFailure {
            Toast.makeText(this, R.string.picker_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun forceRefresh() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                repository.forceFullRefresh()
                repository.notifyPickerOfChanges()
            }
            updateSyncUi()
            Toast.makeText(this@SetupActivity, R.string.refresh_requested, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST = 41
        private const val SHIZUKU_BIND_TIMEOUT_MS = 20_000L
        private const val SHIZUKU_PACKAGE_NAME = "moe.shizuku.privileged.api"
        private const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    }
}
