package com.immichpicker.app.provider

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.CloudMediaProvider
import android.provider.CloudMediaProviderContract
import android.provider.CloudMediaProviderContract.AlbumColumns
import android.provider.CloudMediaProviderContract.Capabilities
import android.provider.CloudMediaProviderContract.MediaCategoryColumns
import android.provider.CloudMediaProviderContract.MediaCollectionInfo
import android.provider.CloudMediaProviderContract.MediaColumns
import android.provider.CloudMediaProviderContract.MediaSetColumns
import android.provider.CloudMediaProviderContract.SearchSuggestionColumns
import android.util.Log
import androidx.annotation.RequiresApi
import com.immichpicker.app.ImmichPickerApplication
import com.immichpicker.app.MainActivity
import com.immichpicker.app.data.mapper.ImmichMapper.toPersonItem
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.data.model.SearchMode
import com.immichpicker.app.data.repository.MediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException

/**
 * Native Android System Photo Picker CloudMediaProvider for Immich.
 *
 * Exposes:
 * - Full Immich library with local MediaStore URI deduplication (zero duplicates in Photo Picker)
 * - Favorites (via IS_FAVORITE -> Photo Picker Favorites album)
 * - Remote Albums (owned + shared)
 * - People (via MediaCategories PEOPLE_AND_PETS -> MediaSets -> MediaInMediaSet)
 * - Working Search (Smart AI + Metadata + People/Album autocomplete suggestions)
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@SuppressLint("NewApi")
class ImmichCloudMediaProvider : CloudMediaProvider() {

    private fun appOrNull(): ImmichPickerApplication? =
        context?.applicationContext as? ImmichPickerApplication

    override fun onCreate(): Boolean = true

    override fun onGetCapabilities(): Capabilities {
        return Capabilities.Builder()
            .setSearchEnabled(true)
            .setMediaCategoriesEnabled(true)
            .build()
    }

    override fun onGetMediaCollectionInfo(extras: Bundle): Bundle {
        val result = Bundle()
        val ctx = context ?: return result
        val app = appOrNull() ?: return result
        val config = app.preferences.config.value

        val configIntent = Intent(ctx, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        result.putParcelable(MediaCollectionInfo.ACCOUNT_CONFIGURATION_INTENT, configIntent)

        val collectionId = app.preferences.getCloudCollectionId()
        if (config.isConfigured && !collectionId.isNullOrBlank()) {
            val accountLabel = when {
                config.userName.isNotBlank() && config.userEmail.isNotBlank() ->
                    "${config.userName} (${config.userEmail})"
                config.userEmail.isNotBlank() -> config.userEmail
                config.userName.isNotBlank() -> config.userName
                else -> config.serverUrl.removePrefix("https://").removePrefix("http://")
            }
            result.putString(MediaCollectionInfo.MEDIA_COLLECTION_ID, collectionId)
            result.putLong(
                MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION,
                app.preferences.getCloudSyncGeneration()
            )
            result.putString(MediaCollectionInfo.ACCOUNT_NAME, accountLabel)
        }
        return result
    }

    override fun onQueryMedia(extras: Bundle): Cursor {
        val app = appOrNull() ?: return emptyMediaCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyMediaCursor(null)

        val albumId = extras.getString(CloudMediaProviderContract.EXTRA_ALBUM_ID)
        val pageToken = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = extras.getInt(CloudMediaProviderContract.EXTRA_PAGE_SIZE, 200).coerceIn(25, 500)
        val requestedSyncGen = extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0L)
        val currentSyncGen = app.preferences.getCloudSyncGeneration()
        val (allowImages, allowVideos) = parseMimeFilter(extras)

        val honoredArgs = ArrayList<String>()
        if (extras.containsKey(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)) {
            honoredArgs.add(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        }
        if (extras.containsKey(CloudMediaProviderContract.EXTRA_PAGE_SIZE)) {
            honoredArgs.add(CloudMediaProviderContract.EXTRA_PAGE_SIZE)
        }
        if (extras.containsKey(Intent.EXTRA_MIME_TYPES)) {
            honoredArgs.add(Intent.EXTRA_MIME_TYPES)
        }

        // Case 1: Specific remote album query
        if (!albumId.isNullOrBlank()) {
            honoredArgs.add(CloudMediaProviderContract.EXTRA_ALBUM_ID)
            return runBlocking {
                val res = app.repository.loadAlbumAssets(
                    albumId = albumId,
                    page = page,
                    allowImages = allowImages,
                    allowVideos = allowVideos
                )
                buildMediaCursor(
                    items = res.items,
                    collectionId = collectionId,
                    syncGeneration = currentSyncGen,
                    nextPageToken = res.nextPage?.toString(),
                    honoredArgs = honoredArgs
                )
            }
        }

        // Case 2: Incremental sync check — already up to date
        if (extras.containsKey(CloudMediaProviderContract.EXTRA_SYNC_GENERATION)) {
            honoredArgs.add(CloudMediaProviderContract.EXTRA_SYNC_GENERATION)
            if (requestedSyncGen >= currentSyncGen && page == 1) {
                return buildMediaCursor(
                    items = emptyList(),
                    collectionId = collectionId,
                    syncGeneration = currentSyncGen,
                    nextPageToken = null,
                    honoredArgs = honoredArgs
                )
            }
        }

        // Case 3: Full / paged library sync with local MediaStore deduplication
        return runBlocking {
            val pageRes = app.repository.fetchRemoteTimelinePage(
                page = page,
                allowImages = allowImages,
                allowVideos = allowVideos,
                pageSize = pageSize
            )
            // Link each cloud asset with its matching local MediaStore URI so Photo Picker deduplicates it!
            val linked = app.repository.attachLocalMatches(
                remoteItems = pageRes.items,
                allowImages = allowImages,
                allowVideos = allowVideos
            )
            buildMediaCursor(
                items = linked,
                collectionId = collectionId,
                syncGeneration = currentSyncGen,
                nextPageToken = pageRes.nextPage?.toString(),
                honoredArgs = honoredArgs
            )
        }
    }

    override fun onQueryDeletedMedia(extras: Bundle): Cursor {
        val app = appOrNull()
        val collectionId = app?.preferences?.getCloudCollectionId()
        val cursor = MatrixCursor(arrayOf(MediaColumns.ID))
        cursor.extras = Bundle().apply {
            if (!collectionId.isNullOrBlank()) {
                putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
            }
            putStringArrayList(
                ContentResolver.EXTRA_HONORED_ARGS,
                arrayListOf(CloudMediaProviderContract.EXTRA_SYNC_GENERATION)
            )
        }
        return cursor
    }

    override fun onQueryAlbums(extras: Bundle): Cursor {
        val app = appOrNull() ?: return emptyAlbumsCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyAlbumsCursor(null)

        return runBlocking {
            val albums = app.repository.loadRemoteAlbums().getOrDefault(emptyList())
            val cursor = MatrixCursor(ALBUM_PROJECTION)
            for (album in albums) {
                val coverId = album.thumbnailAssetId
                if (album.assetCount <= 0 || coverId.isNullOrBlank()) continue
                cursor.newRow().apply {
                    add(AlbumColumns.ID, album.id)
                    add(AlbumColumns.DISPLAY_NAME, album.name)
                    add(AlbumColumns.DATE_TAKEN_MILLIS, album.updatedAtMs.coerceAtLeast(1L))
                    add(AlbumColumns.MEDIA_COVER_ID, coverId)
                    add(AlbumColumns.MEDIA_COUNT, album.assetCount.toLong())
                }
            }
            cursor.extras = Bundle().apply {
                putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
            }
            cursor
        }
    }

    override fun onQueryMediaCategories(
        parentCategoryId: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val app = appOrNull() ?: return emptyCategoriesCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyCategoriesCursor(null)

        val cursor = MatrixCursor(MEDIA_CATEGORY_PROJECTION)
        if (parentCategoryId.isNullOrEmpty()) {
            runBlockingCancellable(cancellationSignal) {
                val people = app.repository.loadPeople().getOrDefault(emptyList())
                if (people.isNotEmpty()) {
                    cursor.newRow().apply {
                        add(MediaCategoryColumns.ID, CATEGORY_PEOPLE_ID)
                        add(MediaCategoryColumns.DISPLAY_NAME, "People")
                        add(
                            MediaCategoryColumns.MEDIA_CATEGORY_TYPE,
                            CloudMediaProviderContract.MEDIA_CATEGORY_TYPE_PEOPLE_AND_PETS
                        )
                        add(MediaCategoryColumns.MEDIA_COVER_ID1, people.getOrNull(0)?.let { "$PERSON_THUMB_PREFIX${it.id}" })
                        add(MediaCategoryColumns.MEDIA_COVER_ID2, people.getOrNull(1)?.let { "$PERSON_THUMB_PREFIX${it.id}" })
                        add(MediaCategoryColumns.MEDIA_COVER_ID3, people.getOrNull(2)?.let { "$PERSON_THUMB_PREFIX${it.id}" })
                        add(MediaCategoryColumns.MEDIA_COVER_ID4, people.getOrNull(3)?.let { "$PERSON_THUMB_PREFIX${it.id}" })
                    }
                }
            }
        }
        cursor.extras = Bundle().apply {
            putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
        }
        return cursor
    }

    override fun onQueryMediaSets(
        mediaCategoryId: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val app = appOrNull() ?: return emptyMediaSetsCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyMediaSetsCursor(null)

        val cursor = MatrixCursor(MEDIA_SET_PROJECTION)
        if (mediaCategoryId == CATEGORY_PEOPLE_ID) {
            runBlockingCancellable(cancellationSignal) {
                val people = app.repository.loadPeople().getOrDefault(emptyList())
                for (person in people) {
                    cursor.newRow().apply {
                        add(MediaSetColumns.ID, "$PERSON_SET_PREFIX${person.id}")
                        add(MediaSetColumns.DISPLAY_NAME, person.displayName)
                        add(MediaSetColumns.MEDIA_COVER_ID, "$PERSON_THUMB_PREFIX${person.id}")
                        add(MediaSetColumns.MEDIA_COUNT, -1L)
                    }
                }
            }
        }
        cursor.extras = Bundle().apply {
            putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
        }
        return cursor
    }

    override fun onQueryMediaInMediaSet(
        mediaSetId: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val app = appOrNull() ?: return emptyMediaCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyMediaCursor(null)

        val page = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val pageSize = extras.getInt(CloudMediaProviderContract.EXTRA_PAGE_SIZE, 200).coerceIn(25, 500)
        val (allowImages, allowVideos) = parseMimeFilter(extras)
        val syncGen = app.preferences.getCloudSyncGeneration()

        val honoredArgs = arrayListOf(
            CloudMediaProviderContract.EXTRA_PAGE_TOKEN,
            CloudMediaProviderContract.EXTRA_PAGE_SIZE
        )
        if (extras.containsKey(Intent.EXTRA_MIME_TYPES)) {
            honoredArgs.add(Intent.EXTRA_MIME_TYPES)
        }

        return runBlockingCancellable(cancellationSignal) {
            val res = when {
                mediaSetId.startsWith(PERSON_SET_PREFIX) -> {
                    val personId = mediaSetId.removePrefix(PERSON_SET_PREFIX)
                    app.repository.loadPersonAssets(
                        personId = personId,
                        page = page,
                        allowImages = allowImages,
                        allowVideos = allowVideos,
                        pageSize = pageSize
                    )
                }
                mediaSetId.startsWith(ALBUM_SET_PREFIX) -> {
                    val albumId = mediaSetId.removePrefix(ALBUM_SET_PREFIX)
                    app.repository.loadAlbumAssets(
                        albumId = albumId,
                        page = page,
                        allowImages = allowImages,
                        allowVideos = allowVideos
                    )
                }
                else -> null
            }

            buildMediaCursor(
                items = res?.items.orEmpty(),
                collectionId = collectionId,
                syncGeneration = syncGen,
                nextPageToken = res?.nextPage?.toString(),
                honoredArgs = honoredArgs
            )
        } ?: emptyMediaCursor(collectionId)
    }

    override fun onQuerySearchSuggestions(
        prefixText: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val app = appOrNull() ?: return emptySuggestionsCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptySuggestionsCursor(null)

        val prefix = prefixText.trim()
        val cursor = MatrixCursor(SEARCH_SUGGESTION_PROJECTION)
        val baseUrl = app.preferences.config.value.serverUrl

        runBlockingCancellable(cancellationSignal) {
            // 1. Face / People suggestions
            val people = if (prefix.isNotEmpty()) {
                runCatching {
                    app.apiClient.searchPeople(prefix)
                        .filterNot { it.isHidden }
                        .map { it.toPersonItem(baseUrl) }
                }.getOrDefault(emptyList())
            } else {
                app.repository.loadPeople().getOrDefault(emptyList()).filter { it.name.isNotBlank() }.take(8)
            }
            for (person in people.take(8)) {
                cursor.newRow().apply {
                    add(SearchSuggestionColumns.MEDIA_SET_ID, "$PERSON_SET_PREFIX${person.id}")
                    add(SearchSuggestionColumns.DISPLAY_TEXT, person.displayName)
                    add(SearchSuggestionColumns.TYPE, CloudMediaProviderContract.SEARCH_SUGGESTION_FACE)
                    add(SearchSuggestionColumns.MEDIA_COVER_ID, "$PERSON_THUMB_PREFIX${person.id}")
                }
            }

            // 2. Remote Album suggestions
            val albums = app.repository.loadRemoteAlbums().getOrDefault(emptyList())
                .filter { album ->
                    album.assetCount > 0 &&
                        !album.thumbnailAssetId.isNullOrBlank() &&
                        (prefix.isEmpty() || album.name.contains(prefix, ignoreCase = true))
                }
            for (album in albums.take(6)) {
                cursor.newRow().apply {
                    add(SearchSuggestionColumns.MEDIA_SET_ID, "$ALBUM_SET_PREFIX${album.id}")
                    add(SearchSuggestionColumns.DISPLAY_TEXT, album.name)
                    add(SearchSuggestionColumns.TYPE, CloudMediaProviderContract.SEARCH_SUGGESTION_ALBUM)
                    add(SearchSuggestionColumns.MEDIA_COVER_ID, album.thumbnailAssetId)
                }
            }

            // 3. Direct AI text suggestion when user is typing
            if (prefix.length >= 2) {
                cursor.newRow().apply {
                    add(SearchSuggestionColumns.MEDIA_SET_ID, null)
                    add(SearchSuggestionColumns.DISPLAY_TEXT, prefix)
                    add(SearchSuggestionColumns.TYPE, CloudMediaProviderContract.SEARCH_SUGGESTION_TEXT)
                    add(SearchSuggestionColumns.MEDIA_COVER_ID, null)
                }
            }
        }

        cursor.extras = Bundle().apply {
            putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
        }
        return cursor
    }

    override fun onSearchMedia(
        suggestedMediaSetId: String,
        fallbackText: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        if (suggestedMediaSetId.startsWith(PERSON_SET_PREFIX) || suggestedMediaSetId.startsWith(ALBUM_SET_PREFIX)) {
            return onQueryMediaInMediaSet(suggestedMediaSetId, extras, cancellationSignal)
        }
        return onSearchMedia(fallbackText.orEmpty(), extras, cancellationSignal)
    }

    override fun onSearchMedia(
        searchText: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val app = appOrNull() ?: return emptyMediaCursor(null)
        val collectionId = app.preferences.getCloudCollectionId()
        if (collectionId.isNullOrBlank()) return emptyMediaCursor(null)

        val query = searchText.trim()
        if (query.isEmpty()) return emptyMediaCursor(collectionId)

        val page = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        // Search returns a single capped page; the Photo Picker would otherwise fetch every page and sort it by date
        if (page > 1) return emptyMediaCursor(collectionId)
        val (allowImages, allowVideos) = parseMimeFilter(extras)
        val syncGen = app.preferences.getCloudSyncGeneration()

        val honoredArgs = arrayListOf(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        if (extras.containsKey(Intent.EXTRA_MIME_TYPES)) {
            honoredArgs.add(Intent.EXTRA_MIME_TYPES)
        }

        return runBlockingCancellable(cancellationSignal) {
            // Smart AI search + filename hits
            val smart = app.repository.searchUnified(
                query = query,
                mode = SearchMode.SMART,
                allowImages = allowImages,
                allowVideos = allowVideos,
                maxRemoteResults = MediaRepository.SYSTEM_PICKER_SEARCH_LIMIT
            )
            // Keep remote & synced items (CloudMediaProvider only serves cloud IDs; local-only items are already searched by Android MediaProvider)
            var cloudItems = smart.items.filter { !it.remoteId.isNullOrBlank() }

            // If Smart AI returned nothing, also try Metadata (city/country/camera/filename) & OCR!
            if (cloudItems.isEmpty()) {
                val meta = app.repository.searchUnified(
                    query = query,
                    mode = SearchMode.METADATA,
                    allowImages = allowImages,
                    allowVideos = allowVideos,
                    maxRemoteResults = MediaRepository.SYSTEM_PICKER_SEARCH_LIMIT
                )
                cloudItems = meta.items.filter { !it.remoteId.isNullOrBlank() }
            }
            if (cloudItems.isEmpty()) {
                val ocr = app.repository.searchUnified(
                    query = query,
                    mode = SearchMode.OCR,
                    allowImages = allowImages,
                    allowVideos = allowVideos,
                    maxRemoteResults = MediaRepository.SYSTEM_PICKER_SEARCH_LIMIT
                )
                cloudItems = ocr.items.filter { !it.remoteId.isNullOrBlank() }
            }

            buildMediaCursor(
                items = cloudItems,
                collectionId = collectionId,
                syncGeneration = syncGen,
                nextPageToken = null,
                honoredArgs = honoredArgs
            )
        } ?: emptyMediaCursor(collectionId)
    }

    override fun onOpenPreview(
        mediaId: String,
        size: Point,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?
    ): AssetFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("No context")
        val app = appOrNull() ?: throw FileNotFoundException("App not ready")
        val thumbDir = File(ctx.cacheDir, "cloud_thumbs").apply { mkdirs() }

        if (mediaId.startsWith(PERSON_THUMB_PREFIX)) {
            val personId = mediaId.removePrefix(PERSON_THUMB_PREFIX)
            val file = File(thumbDir, "person_${sanitizeId(personId)}.jpg")
            if (!file.exists() || file.length() == 0L) {
                val bytes = app.apiClient.fetchPersonThumbnailBytesSync(personId)
                    ?: throw FileNotFoundException("Person thumbnail unavailable for $personId")
                writeAtomically(file, bytes)
            } else {
                file.setLastModified(System.currentTimeMillis())
            }
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }

        val isThumbOnly = extras?.getBoolean(CloudMediaProviderContract.EXTRA_PREVIEW_THUMBNAIL, true) != false
        val usePreview = !isThumbOnly && maxOf(size.x, size.y) > 512
        val sizeParam = if (usePreview) "preview" else "thumbnail"
        val file = File(thumbDir, "${sizeParam}_${sanitizeId(mediaId)}.jpg")

        if (!file.exists() || file.length() == 0L) {
            val bytes = app.apiClient.fetchThumbnailBytesSync(mediaId, sizeParam)
                ?: (if (usePreview) app.apiClient.fetchThumbnailBytesSync(mediaId, "thumbnail") else null)
                ?: throw FileNotFoundException("Thumbnail unavailable for $mediaId")
            writeAtomically(file, bytes)
            trimThumbCacheIfNeeded(thumbDir)
        } else {
            file.setLastModified(System.currentTimeMillis())
        }

        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun onOpenMedia(
        mediaId: String,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?
    ): ParcelFileDescriptor {
        val app = appOrNull() ?: throw FileNotFoundException("App not ready")
        val downloaded = runBlockingCancellable(cancellationSignal) {
            val info = runCatching { app.apiClient.getAssetInfo(mediaId) }.getOrNull()
            val fileName = info?.originalFileName?.ifBlank { "$mediaId.jpg" } ?: "$mediaId.jpg"
            app.repository.downloadRemoteFileToCache(mediaId, fileName)
        } ?: throw FileNotFoundException("Download cancelled or failed for $mediaId")

        return ParcelFileDescriptor.open(downloaded, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun buildMediaCursor(
        items: List<MediaItem>,
        collectionId: String,
        syncGeneration: Long,
        nextPageToken: String?,
        honoredArgs: ArrayList<String>
    ): MatrixCursor {
        val cursor = MatrixCursor(MEDIA_PROJECTION)
        for (item in items) {
            val remoteId = item.remoteId ?: continue
            val ext = when {
                item.mimeType.equals("image/gif", ignoreCase = true) ->
                    MediaColumns.STANDARD_MIME_TYPE_EXTENSION_GIF
                else -> MediaColumns.STANDARD_MIME_TYPE_EXTENSION_NONE
            }
            cursor.newRow().apply {
                add(MediaColumns.ID, remoteId)
                add(MediaColumns.DATE_TAKEN_MILLIS, item.timestampMs.coerceAtLeast(1L))
                add(MediaColumns.SYNC_GENERATION, syncGeneration)
                add(MediaColumns.SIZE_BYTES, item.sizeBytes.coerceAtLeast(1024L))
                add(MediaColumns.MIME_TYPE, item.mimeType.ifBlank {
                    if (item.type == MediaType.VIDEO) "video/mp4" else "image/jpeg"
                })
                add(MediaColumns.STANDARD_MIME_TYPE_EXTENSION, ext)
                add(MediaColumns.DURATION_MILLIS, if (item.type == MediaType.VIDEO) item.durationMs.coerceAtLeast(0L) else 0L)
                add(MediaColumns.WIDTH, item.width)
                add(MediaColumns.HEIGHT, item.height)
                add(MediaColumns.ORIENTATION, 0)
                add(MediaColumns.IS_FAVORITE, if (item.isFavorite) 1 else 0)
                // Deduplication: if this Immich asset also exists on device storage, pass its MediaStore URI!
                add(MediaColumns.MEDIA_STORE_URI, item.localUri?.toString())
            }
        }
        cursor.extras = Bundle().apply {
            putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
            if (!nextPageToken.isNullOrBlank()) {
                putString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN, nextPageToken)
            }
            if (honoredArgs.isNotEmpty()) {
                putStringArrayList(ContentResolver.EXTRA_HONORED_ARGS, honoredArgs)
            }
        }
        return cursor
    }

    private fun parseMimeFilter(extras: Bundle): Pair<Boolean, Boolean> {
        val mimes = extras.getStringArray(Intent.EXTRA_MIME_TYPES) ?: return true to true
        if (mimes.isEmpty()) return true to true
        val lower = mimes.map { it.lowercase() }
        val wildcard = lower.any { it == "*/*" }
        val img = wildcard || lower.any { it.startsWith("image/") }
        val vid = wildcard || lower.any { it.startsWith("video/") }
        return if (!img && !vid) true to true else img to vid
    }

    private fun <T> runBlockingCancellable(
        signal: CancellationSignal?,
        block: suspend () -> T
    ): T? {
        return try {
            runBlocking {
                val job = coroutineContext[Job]
                signal?.setOnCancelListener { job?.cancel() }
                block()
            }
        } catch (_: CancellationException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "CloudMediaProvider operation failed: ${t.message}")
            null
        }
    }

    private fun emptyMediaCursor(collectionId: String?): MatrixCursor {
        return MatrixCursor(MEDIA_PROJECTION).apply {
            if (!collectionId.isNullOrBlank()) {
                extras = Bundle().apply {
                    putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
                }
            }
        }
    }

    private fun emptyAlbumsCursor(collectionId: String?): MatrixCursor {
        return MatrixCursor(ALBUM_PROJECTION).apply {
            if (!collectionId.isNullOrBlank()) {
                extras = Bundle().apply {
                    putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
                }
            }
        }
    }

    private fun emptyCategoriesCursor(collectionId: String?): MatrixCursor {
        return MatrixCursor(MEDIA_CATEGORY_PROJECTION).apply {
            if (!collectionId.isNullOrBlank()) {
                extras = Bundle().apply {
                    putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
                }
            }
        }
    }

    private fun emptyMediaSetsCursor(collectionId: String?): MatrixCursor {
        return MatrixCursor(MEDIA_SET_PROJECTION).apply {
            if (!collectionId.isNullOrBlank()) {
                extras = Bundle().apply {
                    putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
                }
            }
        }
    }

    private fun emptySuggestionsCursor(collectionId: String?): MatrixCursor {
        return MatrixCursor(SEARCH_SUGGESTION_PROJECTION).apply {
            if (!collectionId.isNullOrBlank()) {
                extras = Bundle().apply {
                    putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
                }
            }
        }
    }

    private fun sanitizeId(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(80)

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun trimThumbCacheIfNeeded(dir: File, maxBytes: Long = 200L * 1024L * 1024L) {
        val files = dir.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes * 3 / 4) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    companion object {
        private const val TAG = "ImmichCloudProvider"
        private const val CATEGORY_PEOPLE_ID = "cat:people"
        private const val PERSON_SET_PREFIX = "person:"
        private const val ALBUM_SET_PREFIX = "album:"
        private const val PERSON_THUMB_PREFIX = "person_thumb:"

        private val MEDIA_PROJECTION = arrayOf(
            MediaColumns.ID,
            MediaColumns.DATE_TAKEN_MILLIS,
            MediaColumns.SYNC_GENERATION,
            MediaColumns.SIZE_BYTES,
            MediaColumns.MIME_TYPE,
            MediaColumns.STANDARD_MIME_TYPE_EXTENSION,
            MediaColumns.DURATION_MILLIS,
            MediaColumns.WIDTH,
            MediaColumns.HEIGHT,
            MediaColumns.ORIENTATION,
            MediaColumns.IS_FAVORITE,
            MediaColumns.MEDIA_STORE_URI
        )

        private val ALBUM_PROJECTION = arrayOf(
            AlbumColumns.ID,
            AlbumColumns.DISPLAY_NAME,
            AlbumColumns.DATE_TAKEN_MILLIS,
            AlbumColumns.MEDIA_COVER_ID,
            AlbumColumns.MEDIA_COUNT
        )

        private val MEDIA_CATEGORY_PROJECTION = arrayOf(
            MediaCategoryColumns.ID,
            MediaCategoryColumns.DISPLAY_NAME,
            MediaCategoryColumns.MEDIA_CATEGORY_TYPE,
            MediaCategoryColumns.MEDIA_COVER_ID1,
            MediaCategoryColumns.MEDIA_COVER_ID2,
            MediaCategoryColumns.MEDIA_COVER_ID3,
            MediaCategoryColumns.MEDIA_COVER_ID4
        )

        private val MEDIA_SET_PROJECTION = arrayOf(
            MediaSetColumns.ID,
            MediaSetColumns.DISPLAY_NAME,
            MediaSetColumns.MEDIA_COVER_ID,
            MediaSetColumns.MEDIA_COUNT
        )

        private val SEARCH_SUGGESTION_PROJECTION = arrayOf(
            SearchSuggestionColumns.MEDIA_SET_ID,
            SearchSuggestionColumns.DISPLAY_TEXT,
            SearchSuggestionColumns.TYPE,
            SearchSuggestionColumns.MEDIA_COVER_ID
        )
    }
}
