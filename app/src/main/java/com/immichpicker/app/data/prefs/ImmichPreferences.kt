package com.immichpicker.app.data.prefs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.immichpicker.app.data.api.ImmichUrlHelper
import com.immichpicker.app.data.model.AuthMode
import com.immichpicker.app.data.model.ServerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ImmichPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val hashPrefs = context.applicationContext.getSharedPreferences(HASH_PREFS_NAME, Context.MODE_PRIVATE)
    private val crypto = KeystoreCrypto()

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<ServerConfig> = _config.asStateFlow()

    private val _recentSearches = MutableStateFlow(loadRecentSearches())
    val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()

    private fun loadConfig(): ServerConfig {
        val url = prefs.getString(KEY_SERVER_URL, "") ?: ""
        val authModeStr = prefs.getString(KEY_AUTH_MODE, AuthMode.API_KEY.name) ?: AuthMode.API_KEY.name
        val authMode = runCatching { AuthMode.valueOf(authModeStr) }.getOrDefault(AuthMode.API_KEY)
        val encryptedCred = prefs.getString(KEY_CREDENTIAL_ENC, null)
        val credential = if (encryptedCred != null) {
            crypto.decrypt(encryptedCred) ?: ""
        } else {
            prefs.getString(KEY_CREDENTIAL_LEGACY, "") ?: ""
        }
        return ServerConfig(
            serverUrl = ImmichUrlHelper.normalizeBaseUrl(url),
            authMode = authMode,
            credential = credential,
            userName = prefs.getString(KEY_USER_NAME, "") ?: "",
            userEmail = prefs.getString(KEY_USER_EMAIL, "") ?: "",
            serverVersion = prefs.getString(KEY_SERVER_VERSION, "") ?: "",
            customHeadersRaw = prefs.getString(KEY_CUSTOM_HEADERS, "") ?: "",
            gridColumns = prefs.getInt(KEY_GRID_COLUMNS, 3).coerceIn(3, 5)
        )
    }

    fun saveConfig(newConfig: ServerConfig) {
        val prev = _config.value
        val normalized = newConfig.copy(
            serverUrl = ImmichUrlHelper.normalizeBaseUrl(newConfig.serverUrl),
            gridColumns = newConfig.gridColumns.coerceIn(3, 5)
        )
        val accountChanged = prev.serverUrl != normalized.serverUrl ||
            prev.userEmail != normalized.userEmail ||
            prev.credential != normalized.credential
        val encrypted = crypto.encrypt(normalized.credential)
        prefs.edit().apply {
            putString(KEY_SERVER_URL, normalized.serverUrl)
            putString(KEY_AUTH_MODE, normalized.authMode.name)
            if (encrypted != null) {
                putString(KEY_CREDENTIAL_ENC, encrypted)
                remove(KEY_CREDENTIAL_LEGACY)
            } else {
                putString(KEY_CREDENTIAL_LEGACY, normalized.credential)
            }
            putString(KEY_USER_NAME, normalized.userName)
            putString(KEY_USER_EMAIL, normalized.userEmail)
            putString(KEY_SERVER_VERSION, normalized.serverVersion)
            putString(KEY_CUSTOM_HEADERS, normalized.customHeadersRaw)
            putInt(KEY_GRID_COLUMNS, normalized.gridColumns)
            if (accountChanged) {
                putInt(KEY_CLOUD_COLLECTION_EPOCH, prefs.getInt(KEY_CLOUD_COLLECTION_EPOCH, 1) + 1)
                putLong(KEY_CLOUD_SYNC_GENERATION, 1L)
            }
        }.apply()
        _config.value = normalized
    }

    fun clearCredentials() {
        val cleared = ServerConfig(gridColumns = _config.value.gridColumns)
        prefs.edit()
            .remove(KEY_SERVER_URL)
            .remove(KEY_CREDENTIAL_ENC)
            .remove(KEY_CREDENTIAL_LEGACY)
            .remove(KEY_USER_NAME)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_SERVER_VERSION)
            .remove(KEY_CUSTOM_HEADERS)
            .apply()
        _config.value = cleared
    }

    fun setGridColumns(columns: Int) {
        val clamped = columns.coerceIn(3, 5)
        prefs.edit().putInt(KEY_GRID_COLUMNS, clamped).apply()
        _config.value = _config.value.copy(gridColumns = clamped)
    }

    private fun loadRecentSearches(): List<String> {
        val raw = prefs.getString(KEY_RECENT_SEARCHES, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\u001F").filter { it.isNotBlank() }
    }

    fun addRecentSearch(query: String) {
        val clean = query.trim()
        if (clean.length < 2) return
        val updated = (listOf(clean) + _recentSearches.value.filterNot { it.equals(clean, ignoreCase = true) })
            .take(12)
        prefs.edit().putString(KEY_RECENT_SEARCHES, updated.joinToString("\u001F")).apply()
        _recentSearches.value = updated
    }

    fun removeRecentSearch(query: String) {
        val updated = _recentSearches.value.filterNot { it == query }
        prefs.edit().putString(KEY_RECENT_SEARCHES, updated.joinToString("\u001F")).apply()
        _recentSearches.value = updated
    }

    fun clearRecentSearches() {
        prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
        _recentSearches.value = emptyList()
    }

    fun getCachedSha1(cacheKey: String): String? = hashPrefs.getString(cacheKey, null)

    fun putCachedSha1(cacheKey: String, base64Sha1: String) {
        hashPrefs.edit().putString(cacheKey, base64Sha1).apply()
    }

    fun getCloudCollectionId(): String? {
        val cfg = _config.value
        if (!cfg.isConfigured) return null
        val epoch = prefs.getInt(KEY_CLOUD_COLLECTION_EPOCH, 1)
        val hostHash = (cfg.serverUrl + "|" + cfg.userEmail).hashCode().toUInt().toString(16)
        return "immich_${hostHash}_${epoch}_v$CLOUD_METADATA_VERSION"
    }

    fun getCloudSyncGeneration(): Long = prefs.getLong(KEY_CLOUD_SYNC_GENERATION, 1L).coerceAtLeast(1L)

    fun bumpCloudSyncGeneration(): Long {
        val next = getCloudSyncGeneration() + 1L
        prefs.edit().putLong(KEY_CLOUD_SYNC_GENERATION, next).apply()
        return next
    }

    fun resetCloudCollectionForFullResync(): String? {
        val nextEpoch = prefs.getInt(KEY_CLOUD_COLLECTION_EPOCH, 1) + 1
        prefs.edit()
            .putInt(KEY_CLOUD_COLLECTION_EPOCH, nextEpoch)
            .putLong(KEY_CLOUD_SYNC_GENERATION, 1L)
            .apply()
        return getCloudCollectionId()
    }

    companion object {
        private const val PREFS_NAME = "immich_picker_prefs"
        private const val HASH_PREFS_NAME = "immich_picker_sha1_cache"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_AUTH_MODE = "auth_mode"
        private const val KEY_CREDENTIAL_ENC = "credential_enc"
        private const val KEY_CREDENTIAL_LEGACY = "credential_legacy"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_SERVER_VERSION = "server_version"
        private const val KEY_CUSTOM_HEADERS = "custom_headers"
        private const val KEY_GRID_COLUMNS = "grid_columns"
        private const val KEY_RECENT_SEARCHES = "recent_searches"
        private const val KEY_CLOUD_COLLECTION_EPOCH = "cloud_collection_epoch"
        private const val KEY_CLOUD_SYNC_GENERATION = "cloud_sync_generation"

        /** Increase when synced metadata was wrong, so the Photo Picker drops its cached rows and syncs again. */
        private const val CLOUD_METADATA_VERSION = 2
    }
}

private class KeystoreCrypto {
    private val keyAlias = "immich_picker_cred_key_v1"

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey) ?: run {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            generator.generateKey()
        }
    }.getOrNull()

    fun encrypt(plainText: String): String? {
        if (plainText.isEmpty()) return ""
        return runCatching {
            val key = getOrCreateKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + cipherBytes.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrNull()
    }

    fun decrypt(encoded: String): String? {
        if (encoded.isEmpty()) return ""
        return runCatching {
            val key = getOrCreateKey() ?: return null
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= 12) return null
            val iv = combined.copyOfRange(0, 12)
            val cipherBytes = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        }.getOrNull()
    }
}
