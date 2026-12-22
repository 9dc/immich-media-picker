package com.immichpicker.app.data.mapper

import com.immichpicker.app.data.api.AlbumResponseDto
import com.immichpicker.app.data.api.AssetResponseDto
import com.immichpicker.app.data.api.ImmichParsers
import com.immichpicker.app.data.api.ImmichUrlHelper
import com.immichpicker.app.data.api.PersonResponseDto
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.data.model.PersonItem
import com.immichpicker.app.data.model.RemoteAlbum

object ImmichMapper {

    fun AssetResponseDto.toMediaItem(baseUrl: String): MediaItem {
        val isVideo = type.equals("VIDEO", ignoreCase = true)
        val fileName = originalFileName.ifBlank {
            originalPath?.substringAfterLast('/')?.ifBlank { null }
                ?: if (isVideo) "$id.mp4" else "$id.jpg"
        }
        val ts = listOf(
            ImmichParsers.parseIsoTimestampMs(fileCreatedAt),
            ImmichParsers.parseIsoTimestampMs(exifInfo?.dateTimeOriginal),
            ImmichParsers.parseIsoTimestampMs(localDateTime),
            ImmichParsers.parseIsoTimestampMs(fileModifiedAt)
        ).firstOrNull { it > 0L } ?: 0L

        return MediaItem(
            id = "remote:$id",
            remoteId = id,
            localId = null,
            localUri = null,
            displayName = fileName,
            mimeType = ImmichParsers.inferMimeType(fileName, originalMimeType, isVideo),
            type = if (isVideo) MediaType.VIDEO else MediaType.IMAGE,
            source = MediaSource.REMOTE,
            timestampMs = ts,
            sizeBytes = exifInfo?.fileSizeInByte ?: 0L,
            durationMs = if (isVideo) ImmichParsers.parseDurationMs(duration) else 0L,
            width = exifInfo?.exifImageWidth ?: 0,
            height = exifInfo?.exifImageHeight ?: 0,
            isFavorite = isFavorite,
            deviceAssetId = deviceAssetId,
            checksum = checksum,
            city = exifInfo?.city,
            country = exifInfo?.country,
            cameraMake = exifInfo?.make,
            cameraModel = exifInfo?.model,
            thumbnailUrl = ImmichUrlHelper.assetThumbnailUrl(baseUrl, id, "thumbnail"),
            previewUrl = ImmichUrlHelper.assetThumbnailUrl(baseUrl, id, "preview")
        )
    }

    fun AlbumResponseDto.toRemoteAlbum(baseUrl: String): RemoteAlbum {
        val thumbId = albumThumbnailAssetId ?: assets.firstOrNull()?.id
        return RemoteAlbum(
            id = id,
            name = albumName.ifBlank { "Untitled Album" },
            description = description,
            assetCount = if (assetCount > 0) assetCount else assets.size,
            thumbnailAssetId = thumbId,
            thumbnailUrl = thumbId?.let { ImmichUrlHelper.assetThumbnailUrl(baseUrl, it, "thumbnail") },
            shared = shared,
            updatedAtMs = ImmichParsers.parseIsoTimestampMs(updatedAt ?: createdAt),
            ownerName = owner?.name?.ifBlank { owner.email }
        )
    }

    fun PersonResponseDto.toPersonItem(baseUrl: String): PersonItem {
        return PersonItem(
            id = id,
            name = name.trim(),
            thumbnailUrl = ImmichUrlHelper.personThumbnailUrl(baseUrl, id),
            isFavorite = isFavorite,
            isHidden = isHidden
        )
    }
}
