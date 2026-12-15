package io.github.immichmediapicker.data

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class CredentialStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /**
     * Every cloud-media-provider callback needs the connection, and an uncached [load] costs two
     * binder round trips to keystore2 plus an AES-GCM init. Keep the decrypted result in memory.
     */
    @Volatile
    private var cached: ImmichConfig? = null

    @Synchronized
    @SuppressLint("UseKtx") // The checked synchronous commit makes connect() transactional.
    fun save(serverUrl: String, apiKey: String, info: ConnectionInfo) {
        cached = null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
        check(
            preferences.edit()
                .putString(KEY_SERVER_URL, serverUrl)
                .putString(KEY_ACCOUNT_ID, info.accountId)
                .putString(KEY_ACCOUNT_NAME, info.accountName)
                .putString(KEY_SERVER_VERSION, info.serverVersion)
                .putString(KEY_API_KEY_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_API_KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .commit(),
        ) { "Unable to save the Immich connection" }
    }

    fun load(): ImmichConfig? = cached ?: decrypt()?.also { cached = it }

    /**
     * The saved account, read without touching the Keystore. The picker's collection id is derived
     * from this, so a transient decryption failure must not make the account look disconnected:
     * that would change the collection id and make MediaProvider throw its whole cache away.
     */
    fun account(): SavedAccount? {
        cached?.let { return SavedAccount(it.serverUrl, it.accountId, it.accountName) }
        val serverUrl = preferences.getString(KEY_SERVER_URL, null) ?: return null
        val accountId = preferences.getString(KEY_ACCOUNT_ID, null) ?: return null
        if (preferences.getString(KEY_API_KEY_CIPHER, null) == null) return null
        val accountName = preferences.getString(KEY_ACCOUNT_NAME, null) ?: "Immich"
        return SavedAccount(serverUrl, accountId, accountName)
    }

    data class SavedAccount(val serverUrl: String, val accountId: String, val accountName: String)

    @Synchronized
    private fun decrypt(): ImmichConfig? {
        cached?.let { return it }
        val serverUrl = preferences.getString(KEY_SERVER_URL, null) ?: return null
        val accountId = preferences.getString(KEY_ACCOUNT_ID, null) ?: return null
        val accountName = preferences.getString(KEY_ACCOUNT_NAME, null) ?: "Immich"
        val serverVersion = preferences.getString(KEY_SERVER_VERSION, null) ?: "unknown"
        val encrypted = preferences.getString(KEY_API_KEY_CIPHER, null) ?: return null
        val iv = preferences.getString(KEY_API_KEY_IV, null) ?: return null
        return runCatching {
            val key = existingKey() ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            val apiKey = cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)).toString(Charsets.UTF_8)
            ImmichConfig(serverUrl, apiKey, accountId, accountName, serverVersion)
        }.getOrNull()
    }

    @Synchronized
    fun clear() {
        cached = null
        preferences.edit { clear() }
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val PREFERENCES = "immich_credentials"
        const val KEY_ALIAS = "immich_media_picker_api_key"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SERVER_URL = "server_url"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_ACCOUNT_NAME = "account_name"
        const val KEY_SERVER_VERSION = "server_version"
        const val KEY_API_KEY_CIPHER = "api_key_cipher"
        const val KEY_API_KEY_IV = "api_key_iv"
    }
}
