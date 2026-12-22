package com.immichpicker.app.data.local

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import com.immichpicker.app.data.model.LocalFolder
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.data.prefs.ImmichPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest

class LocalMediaScanner(
    private val context: Context,
    private val prefs: ImmichPreferences
) {
    suspend fun scanAllMedia(
        includeImages: Boolean = true,
        includeVideos: Boolean = true
    ): List<MediaItem> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MediaItem>()
        if (includeImages) {
            results.addAll(queryCollection(isVideo = false))
        }
        if (includeVideos) {
            results.addAll(queryCollection(isVideo = true))
        }
        results.sortByDescending { it.timestampMs }
        results
    }

    fun buildFolders(localItems: List<MediaItem>): List<LocalFolder> {
        return localItems
            .groupBy { it.localBucketId ?: "unknown" }
            .map { (bucketId, items) ->
                val sorted = items.sortedByDescending { it.timestampMs }
                val first = sorted.first()
                LocalFolder(
                    bucketId = bucketId,
                    name = first.localBucketName?.ifBlank { "Device Storage" } ?: "Device Storage",
                    count = items.size,
                    coverUri = first.localUri,
                    latestTimestampMs = first.timestampMs
                )
            }
            .sortedByDescending { it.latestTimestampMs }
    }

    /**
     * Computes Base64-encoded SHA-1 hash of a local MediaStore file, matching Immich's checksum format.
     * Results are cached by (localId, size, timestamp) so files are never hashed redundantly.
     */
    fun computeBase64Sha1(item: MediaItem): String? {
        val uri = item.localUri ?: return null
        val localId = item.localId ?: return null
        // Skip hashing gigantic video files (> 250 MB) synchronously during UI merge
        if (item.sizeBytes > 250L * 1024L * 1024L) return null

        val cacheKey = "${localId}_${item.sizeBytes}_${item.timestampMs}"
        prefs.getCachedSha1(cacheKey)?.let { return it }

        return runCatching {
            val digest = MessageDigest.getInstance("SHA-1")
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArray(64 * 1024)
                var read: Int
                while (stream.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            } ?: return null
            val encoded = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
            prefs.putCachedSha1(cacheKey, encoded)
            encoded
        }.getOrNull()
    }

    private fun queryCollection(isVideo: Boolean): List<MediaItem> {
        val collectionUri: Uri = if (isVideo) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.DATE_TAKEN)
            if (isVideo) {
                projection.add(MediaStore.Video.VideoColumns.DURATION)
            }
        } else if (isVideo) {
            projection.add(MediaStore.Video.VideoColumns.DURATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projection.add(MediaStore.MediaColumns.IS_FAVORITE)
            projection.add(MediaStore.MediaColumns.IS_TRASHED)
            projection.add(MediaStore.MediaColumns.IS_PENDING)
        }

        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "${MediaStore.MediaColumns.IS_TRASHED} = 0 AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        } else {
            null
        }
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        val items = mutableListOf<MediaItem>()
        runCatching {
            context.contentResolver.query(
                collectionUri,
                projection.toTypedArray(),
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val addedCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val takenCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val widthCol = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val bucketIdCol = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val bucketNameCol = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val durationCol = cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION)
                val favCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.IS_FAVORITE)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collectionUri, id)
                    val displayName = if (nameCol >= 0) cursor.getString(nameCol) ?: "media_$id" else "media_$id"
                    val mimeType = if (mimeCol >= 0) {
                        cursor.getString(mimeCol) ?: if (isVideo) "video/mp4" else "image/jpeg"
                    } else {
                        if (isVideo) "video/mp4" else "image/jpeg"
                    }
                    val sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    if (sizeBytes <= 0L) continue

                    val dateTaken = if (takenCol >= 0) cursor.getLong(takenCol) else 0L
                    val dateModifiedSec = if (modCol >= 0) cursor.getLong(modCol) else 0L
                    val dateAddedSec = if (addedCol >= 0) cursor.getLong(addedCol) else 0L
                    val timestampMs = when {
                        dateTaken > 0L -> dateTaken
                        dateModifiedSec > 0L -> dateModifiedSec * 1000L
                        dateAddedSec > 0L -> dateAddedSec * 1000L
                        else -> 0L
                    }

                    val width = if (widthCol >= 0) cursor.getInt(widthCol) else 0
                    val height = if (heightCol >= 0) cursor.getInt(heightCol) else 0
                    val bucketId = if (bucketIdCol >= 0) cursor.getString(bucketIdCol) else null
                    val bucketName = if (bucketNameCol >= 0) cursor.getString(bucketNameCol) else null
                    val durationMs = if (isVideo && durationCol >= 0) cursor.getLong(durationCol) else 0L
                    val isFav = favCol >= 0 && cursor.getInt(favCol) == 1

                    items.add(
                        MediaItem(
                            id = "local:$id",
                            remoteId = null,
                            localId = id,
                            localUri = contentUri,
                            displayName = displayName,
                            mimeType = mimeType,
                            type = if (isVideo) MediaType.VIDEO else MediaType.IMAGE,
                            source = MediaSource.LOCAL,
                            timestampMs = timestampMs,
                            sizeBytes = sizeBytes,
                            durationMs = durationMs,
                            width = width,
                            height = height,
                            isFavorite = isFav,
                            localBucketId = bucketId,
                            localBucketName = bucketName
                        )
                    )
                }
            }
        }
        return items
    }
}
