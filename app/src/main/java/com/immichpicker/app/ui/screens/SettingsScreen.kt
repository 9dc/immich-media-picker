package com.immichpicker.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.immichpicker.app.data.model.AuthMode
import com.immichpicker.app.data.model.ServerConfig
import com.immichpicker.app.provider.CloudProviderStatus
import com.immichpicker.app.ui.util.FormatUtils

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    config: ServerConfig,
    connectionBusy: Boolean,
    connectionStatus: String?,
    connectionError: String?,
    cacheSizeBytes: Long,
    cloudProviderStatus: CloudProviderStatus?,
    onSaveApiKey: (serverUrl: String, apiKey: String, customHeaders: String) -> Unit,
    onLoginPassword: (serverUrl: String, email: String, password: String, customHeaders: String) -> Unit,
    onDisconnect: () -> Unit,
    onClearCache: () -> Unit,
    onTriggerPhotoPickerSync: (fullResync: Boolean) -> Unit,
    onTestSystemPicker: () -> Unit,
    onOpenCloudMediaSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onClose: () -> Unit
) {
    var authTab by rememberSaveable { mutableIntStateOf(if (config.authMode == AuthMode.BEARER_TOKEN) 1 else 0) }
    var serverUrl by rememberSaveable(config.serverUrl) { mutableStateOf(config.serverUrl) }
    var apiKey by rememberSaveable {
        mutableStateOf(if (config.authMode == AuthMode.API_KEY) config.credential else "")
    }
    var email by rememberSaveable { mutableStateOf(config.userEmail) }
    var password by remember { mutableStateOf("") }
    var customHeaders by rememberSaveable(config.customHeadersRaw) { mutableStateOf(config.customHeadersRaw) }
    var showSecret by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(config.customHeadersRaw.isNotBlank()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Immich Server & Settings") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Current Connection Status Banner
            if (config.isConfigured) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Connected to Immich",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = buildString {
                                    append(config.userEmail.ifBlank { config.userName.ifBlank { "Authenticated" } })
                                    if (config.serverVersion.isNotBlank()) append(" • v${config.serverVersion}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = config.serverUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            }

            // Server Form Card
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Immich Server Connection",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    )

                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = authTab == 0,
                            onClick = { authTab = 0 },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                            label = { Text("API Key") }
                        )
                        SegmentedButton(
                            selected = authTab == 1,
                            onClick = { authTab = 1 },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                            label = { Text("Email & Password") }
                        )
                    }

                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Server URL") },
                        placeholder = { Text("https://immich.yourdomain.com or 192.168.1.10:2283") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (authTab == 0) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("Immich API Key") },
                            placeholder = { Text("Account Settings → API Keys → New API Key") },
                            leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                            trailingIcon = {
                                IconButton(onClick = { showSecret = !showSecret }) {
                                    Icon(
                                        if (showSecret) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "Toggle key visibility"
                                    )
                                }
                            },
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Email") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            trailingIcon = {
                                IconButton(onClick = { showSecret = !showSecret }) {
                                    Icon(
                                        if (showSecret) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = "Toggle password visibility"
                                    )
                                }
                            },
                            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // Advanced custom headers (Cloudflare Access / Authelia / Reverse Proxy)
                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                        Text("Custom HTTP Headers (Optional)")
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    AnimatedVisibility(visible = showAdvanced) {
                        OutlinedTextField(
                            value = customHeaders,
                            onValueChange = { customHeaders = it },
                            label = { Text("One Header: Value per line") },
                            placeholder = { Text("CF-Access-Client-Id: xxxx\nCF-Access-Client-Secret: yyyy") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    if (connectionError != null) {
                        Text(
                            text = connectionError,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (connectionStatus != null) {
                        Text(
                            text = connectionStatus,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                if (authTab == 0) {
                                    onSaveApiKey(serverUrl, apiKey, customHeaders)
                                } else {
                                    onLoginPassword(serverUrl, email, password, customHeaders)
                                }
                            },
                            enabled = !connectionBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            if (connectionBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(if (authTab == 0) "Test & Save" else "Sign In & Save")
                        }

                        if (config.isConfigured) {
                            OutlinedButton(
                                onClick = onDisconnect,
                                enabled = !connectionBusy
                            ) {
                                Icon(Icons.Default.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Disconnect")
                            }
                        }
                    }
                }
            }

            // Android System Photo Picker Cloud Media Provider Card
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Android Photo Picker (Cloud Media)",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                    )
                    val statusLine = when {
                        cloudProviderStatus?.isSelectedAsCurrent == true ->
                            "Active in Android Photo Picker! Albums, Favorites, People, Search & deduplicated media sync natively."
                        cloudProviderStatus?.isSupportedBySystem == true ->
                            "Allowed by system. Select \"Immich Picker\" in Cloud media settings inside Android Photo Picker."
                        else ->
                            "Not yet allowlisted in Android Photo Picker. Allowlist ${cloudProviderStatus?.authority?.substringBefore(".cloudmedia") ?: "this app"} via ADB device_config."
                    }
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (cloudProviderStatus?.isSelectedAsCurrent == true) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onTestSystemPicker,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Photo Picker")
                        }
                        OutlinedButton(
                            onClick = onOpenCloudMediaSettings,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cloud Settings")
                        }
                    }
                    if (config.isConfigured) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onTriggerPhotoPickerSync(false) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Sync Now")
                            }
                            OutlinedButton(
                                onClick = { onTriggerPhotoPickerSync(true) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Full Re-Sync")
                            }
                        }
                    }
                }
            }

            // Cache Card
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Downloaded Originals Cache",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                        )
                        Text(
                            text = "Currently using ${FormatUtils.formatFileSize(cacheSizeBytes)} (auto-trimmed at 500 MB). Items already on device are picked directly without downloading.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onClearCache) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }

            // Oppo Find X9 Pro / ColorOS Setup Guide
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Oppo Find X9 Pro (ColorOS) Tips",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }
                    Text(
                        text = "• Standard apps (WhatsApp, Telegram, Discord, Gmail, Chrome): Pick \"Immich Media Picker\" when prompted for a gallery/file picker.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "• System Photo Picker: Tap the ⋮ menu → Browse… → open the drawer and choose \"Immich Picker\" (provides All Photos, Favorites, Remote Albums, People, and Search inside Android's file picker!).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "• Apps with locked-in pickers (like Instagram): Open Immich Picker directly, long-press to select remote & local photos, and tap Share.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "• Permissions: Grant \"Allow all\" for Photos and Videos so local storage merges seamlessly with Immich without duplicates.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = onOpenAppSettings) {
                        Text("Open ColorOS App Info & Permissions")
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
