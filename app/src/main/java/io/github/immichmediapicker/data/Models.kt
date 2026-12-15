package io.github.immichmediapicker.data

import okhttp3.HttpUrl

data class ImmichConfig(
    val serverUrl: String,
    val apiKey: String,
    val accountId: String,
    val accountName: String,
    val serverVersion: String,
) {
    val apiBaseUrl: HttpUrl by lazy { ImmichUrl.endpoint(serverUrl) }
}

data class ConnectionInfo(
    val accountId: String,
    val accountName: String,
    val serverVersion: String,
)

data class ImmichAsset(
    val id: String,
    val mimeType: String,
    val dateTakenMillis: Long,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    val durationMillis: Long,
    val isFavorite: Boolean,
    val orientationDegrees: Int,
    val originalFileName: String?,
    val deviceAssetId: String?,
) {
    val isVideo: Boolean get() = mimeType.startsWith("video/")
}

data class ImmichAlbum(
    val id: String,
    val name: String,
    val assetCount: Int,
    val coverAssetId: String?,
    val updatedAtMillis: Long,
)

data class ImmichPerson(
    val id: String,
    val name: String,
)

data class Page<T>(
    val items: List<T>,
    val nextPageToken: String?,
)

/**
 * [usesSyncStream] false means the API key cannot read Immich's sync stream, so the library is
 * re-read periodically and server-side deletions arrive late.
 */
data class SyncStatus(
    val usesSyncStream: Boolean,
    val lastPollMillis: Long?,
)

data class SyncDelta(
    val eventCount: Int,
    val deletedAssetIds: Set<String>,
    val acknowledgements: List<String>,
)

class ImmichApiException(
    val statusCode: Int,
    message: String,
) : Exception(message)
