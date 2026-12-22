package com.immichpicker.app.data.model

import android.net.Uri

enum class MediaType {
    IMAGE,
    VIDEO
}

enum class MediaSource {
    LOCAL,
    REMOTE,
    SYNCED
}

enum class SourceFilter {
    ALL,
    LOCAL_ONLY,
    REMOTE_ONLY
}

enum class TypeFilter {
    ALL,
    PHOTOS,
    VIDEOS
}

enum class SearchMode {
    SMART,
    METADATA,
    OCR
}

enum class AuthMode {
    API_KEY,
    BEARER_TOKEN
}

data class ServerConfig(
    val serverUrl: String = "",
    val authMode: AuthMode = AuthMode.API_KEY,
    val credential: String = "",
    val userName: String = "",
    val userEmail: String = "",
    val serverVersion: String = "",
    val customHeadersRaw: String = "",
    val gridColumns: Int = 3
) {
    val isConfigured: Boolean
        get() = serverUrl.isNotBlank() && credential.isNotBlank()

    fun parsedCustomHeaders(): Map<String, String> {
        if (customHeadersRaw.isBlank()) return emptyMap()
        return customHeadersRaw
            .lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null
                else {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) key to value else null
                }
            }
            .toMap()
    }
}

data class PickerRequest(
    val isPickerMode: Boolean = false,
    val allowMultiple: Boolean = false,
    val maxSelection: Int = Int.MAX_VALUE,
    val allowImages: Boolean = true,
    val allowVideos: Boolean = true,
    val callingPackage: String? = null
) {
    fun matchesType(type: MediaType): Boolean = when (type) {
        MediaType.IMAGE -> allowImages
        MediaType.VIDEO -> allowVideos
    }
}

data class MediaItem(
    val id: String,
    val remoteId: String? = null,
    val localId: Long? = null,
    val localUri: Uri? = null,
    val displayName: String,
    val mimeType: String,
    val type: MediaType,
    val source: MediaSource,
    val timestampMs: Long,
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val isFavorite: Boolean = false,
    val deviceAssetId: String? = null,
    val checksum: String? = null,
    val localBucketId: String? = null,
    val localBucketName: String? = null,
    val city: String? = null,
    val country: String? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val thumbnailUrl: String? = null,
    val previewUrl: String? = null
) {
    val hasLocalFile: Boolean get() = localUri != null
    val hasRemoteFile: Boolean get() = remoteId != null
}

data class RemoteAlbum(
    val id: String,
    val name: String,
    val description: String = "",
    val assetCount: Int = 0,
    val thumbnailAssetId: String? = null,
    val thumbnailUrl: String? = null,
    val shared: Boolean = false,
    val updatedAtMs: Long = 0L,
    val ownerName: String? = null
)

data class LocalFolder(
    val bucketId: String,
    val name: String,
    val count: Int,
    val coverUri: Uri?,
    val latestTimestampMs: Long
)

data class PersonItem(
    val id: String,
    val name: String,
    val thumbnailUrl: String,
    val isFavorite: Boolean = false,
    val isHidden: Boolean = false
) {
    val displayName: String
        get() = name.ifBlank { "Unnamed person" }
}
