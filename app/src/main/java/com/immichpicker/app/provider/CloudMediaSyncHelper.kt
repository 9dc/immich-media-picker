package com.immichpicker.app.provider

import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.immichpicker.app.BuildConfig
import com.immichpicker.app.ImmichPickerApplication

data class CloudProviderStatus(
    val authority: String,
    val isSupportedBySystem: Boolean,
    val isSelectedAsCurrent: Boolean
)

object CloudMediaSyncHelper {

    val authority: String
        get() = "${BuildConfig.APPLICATION_ID}.cloudmedia"

    fun getStatus(context: Context): CloudProviderStatus {
        val auth = authority
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return CloudProviderStatus(auth, isSupportedBySystem = false, isSelectedAsCurrent = false)
        }
        val cr = context.contentResolver
        val supported = runCatching {
            MediaStore.isSupportedCloudMediaProviderAuthority(cr, auth)
        }.getOrDefault(false)
        val current = runCatching {
            MediaStore.isCurrentCloudMediaProviderAuthority(cr, auth)
        }.getOrDefault(false)
        return CloudProviderStatus(auth, isSupportedBySystem = supported, isSelectedAsCurrent = current)
    }

    fun notifyMediaChanged(context: Context, fullResync: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val app = context.applicationContext as? ImmichPickerApplication ?: return false
        val collectionId = if (fullResync) {
            app.preferences.resetCloudCollectionForFullResync()
        } else {
            app.preferences.bumpCloudSyncGeneration()
            app.preferences.getCloudCollectionId()
        } ?: return false

        return runCatching {
            MediaStore.notifyCloudMediaChangedEvent(
                context.contentResolver,
                authority,
                collectionId
            )
            true
        }.getOrDefault(false)
    }
}
