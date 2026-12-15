package io.github.immichmediapicker.provider

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.CloudMediaProvider
import android.provider.CloudMediaProviderContract
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.immichmediapicker.data.ImmichAsset
import io.github.immichmediapicker.data.ImmichRepository
import io.github.immichmediapicker.data.Page
import io.github.immichmediapicker.data.RemoteQueryDeferredException
import java.io.FileNotFoundException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("InlinedApi") // CloudMediaProvider constants are inlined and safe on the Android 14 minimum.
class ImmichCloudMediaProvider : CloudMediaProvider() {
    @Volatile
    private var advertisedCollection: CollectionVersion? = null

    private val repository: ImmichRepository
        get() = ImmichRepository.get(requireNotNull(context))

    override fun onCreate(): Boolean {
        val context = context ?: return false
        // The picker's first onQueryMedia lands within milliseconds of process start, and the
        // process is routinely killed between sessions. Without a head start the local-media
        // snapshot is never ready in time, so every row goes out without a MEDIA_STORE_URI and
        // MediaProvider caches it that way.
        SYNC_EXECUTOR.execute {
            runCatching {
                val repository = ImmichRepository.get(context)
                if (repository.isConfigured) repository.warmLocalMediaIndex()
            }
        }
        return true
    }

    override fun onGetMediaCollectionInfo(extras: Bundle): Bundle {
        enforceSystemCaller()
        val collection = currentCollection().also { advertisedCollection = it }
        val launchIntent = context?.packageManager?.getLaunchIntentForPackage(requireNotNull(context).packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = Bundle().apply {
            putString(
                CloudMediaProviderContract.MediaCollectionInfo.MEDIA_COLLECTION_ID,
                collection.id,
            )
            putLong(
                CloudMediaProviderContract.MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION,
                collection.generation,
            )
            putString(
                CloudMediaProviderContract.MediaCollectionInfo.ACCOUNT_NAME,
                repository.accountName(),
            )
            if (launchIntent != null) {
                putParcelable(
                    CloudMediaProviderContract.MediaCollectionInfo.ACCOUNT_CONFIGURATION_INTENT,
                    launchIntent,
                )
            }
        }
        if (repository.isConfigured) scheduleSyncCheck()
        return result
    }

    override fun onQueryMedia(extras: Bundle): Cursor {
        enforceSystemCaller()
        val albumId = extras.getString(CloudMediaProviderContract.EXTRA_ALBUM_ID)
        val pageSize = extras.pageSize(DEFAULT_PAGE_SIZE)
        val pageToken = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        // Present on incremental syncs. MediaProvider rejects a cursor that does not list it as
        // honored, and handles that by wiping the whole Immich catalog and rebuilding it, which
        // drops Immich from any picker that is open at the time.
        val sinceGeneration = extras.takeIf { it.containsKey(CloudMediaProviderContract.EXTRA_SYNC_GENERATION) }
            ?.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION)
        // Only apply MIME-type filtering to live album queries; full/incremental library sync must
        // keep returning all media types so MediaProvider's local cache stays complete.
        val albumAssetType = if (albumId != null) extractAssetType(extras) else null
        val collection = queryCollection()
        val page = safelyQuery {
            if (albumId == null) {
                repository.queryAssets(pageSize, pageToken, sinceGeneration)
            } else {
                repository.queryAlbumAssets(albumId, pageSize, pageToken, albumAssetType)
            }
        }
        return mediaCursor(page, collection.generation).apply {
            this.extras = collectionExtras(collection.id, page.nextPageToken).apply {
                putStringArrayList(
                    ContentResolver.EXTRA_HONORED_ARGS,
                    arrayListOf<String>().apply {
                        add(CloudMediaProviderContract.EXTRA_PAGE_SIZE)
                        add(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
                        if (albumId != null) add(CloudMediaProviderContract.EXTRA_ALBUM_ID)
                        if (albumAssetType != null) add(Intent.EXTRA_MIME_TYPES)
                        if (sinceGeneration != null) add(CloudMediaProviderContract.EXTRA_SYNC_GENERATION)
                    },
                )
            }
        }
    }

    override fun onQueryDeletedMedia(extras: Bundle): Cursor {
        enforceSystemCaller()
        val collection = queryCollection()
        val previousGeneration = extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0L)
        return MatrixCursor(arrayOf(CloudMediaProviderContract.MediaColumns.ID)).apply {
            repository.deletedSince(previousGeneration).forEach { addRow(arrayOf(it)) }
            this.extras = collectionExtras(collection.id).apply {
                putStringArrayList(
                    ContentResolver.EXTRA_HONORED_ARGS,
                    arrayListOf(CloudMediaProviderContract.EXTRA_SYNC_GENERATION),
                )
            }
        }
    }

    override fun onQueryAlbums(extras: Bundle): Cursor {
        enforceSystemCaller()
        val collection = queryCollection()
        return MatrixCursor(ALBUM_PROJECTION).apply {
            val albums = runCatching { if (repository.isConfigured) repository.albums() else emptyList() }
                .onFailure(::logProviderFailure)
                .getOrDefault(emptyList())
            albums.forEach { album ->
                val coverId = album.coverAssetId ?: return@forEach
                addRow(arrayOf<Any?>(album.id, album.name, album.assetCount, coverId, album.updatedAtMillis))
            }
            this.extras = collectionExtras(collection.id)
        }
    }

    @RequiresApi(36)
    override fun onGetCapabilities(): CloudMediaProviderContract.Capabilities {
        enforceSystemCaller()
        return CloudMediaProviderContract.Capabilities.Builder()
            .setSearchEnabled(true)
            .setMediaCategoriesEnabled(true)
            .build()
    }

    @RequiresApi(36)
    override fun onQueryMediaCategories(
        parentCategoryId: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor = MatrixCursor(MEDIA_CATEGORY_PROJECTION).apply {
        enforceSystemCaller()
        val collection = queryCollection()
        cancellationSignal?.throwIfCanceled()
        if (parentCategoryId == null && repository.isConfigured) {
            val covers = runCatching { repository.people(cancellationSignal).take(4).map { personMediaId(it.id) } }
                .onFailure {
                    if (it is OperationCanceledException) throw it
                    logProviderFailure(it)
                }
                .getOrDefault(emptyList())
            addRow(
                arrayOf(
                    PEOPLE_CATEGORY_ID,
                    "People",
                    PEOPLE_AND_PETS_CATEGORY_TYPE,
                    covers.getOrNull(0),
                    covers.getOrNull(1),
                    covers.getOrNull(2),
                    covers.getOrNull(3),
                ),
            )
        }
        this.extras = collectionExtras(collection.id)
    }

    @RequiresApi(36)
    override fun onQueryMediaSets(
        mediaCategoryId: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor = MatrixCursor(MEDIA_SET_PROJECTION).apply {
        enforceSystemCaller()
        val collection = queryCollection()
        cancellationSignal?.throwIfCanceled()
        if (mediaCategoryId == PEOPLE_CATEGORY_ID && repository.isConfigured) {
            runCatching { repository.people(cancellationSignal) }
                .onFailure {
                    if (it is OperationCanceledException) throw it
                    logProviderFailure(it)
                }
                .getOrDefault(emptyList())
                .forEach { person ->
                    addRow(
                        arrayOf(
                            personMediaId(person.id),
                            person.name,
                            null,
                            personMediaId(person.id),
                        ),
                    )
                }
        }
        this.extras = collectionExtras(collection.id)
    }

    @RequiresApi(36)
    override fun onQueryMediaInMediaSet(
        mediaSetId: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        enforceSystemCaller()
        cancellationSignal?.throwIfCanceled()
        val pageSize = extras.pageSize(SEARCH_PAGE_SIZE, MAX_SEARCH_PAGE_SIZE)
        val pageToken = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        val assetType = extractAssetType(extras)
        val collection = queryCollection()
        val personId = mediaSetId.removePrefix(ImmichRepository.PERSON_MEDIA_PREFIX)
        val page = safelyQuery {
            repository.queryPersonAssets(personId, pageSize, pageToken, assetType, cancellationSignal)
        }
        return mediaCursor(page, collection.generation).apply {
            this.extras = pagedCollectionExtras(collection.id, page.nextPageToken, honoredMimeTypes = assetType != null)
        }
    }

    @RequiresApi(36)
    override fun onQuerySearchSuggestions(
        prefixText: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor = MatrixCursor(SEARCH_SUGGESTION_PROJECTION).apply {
        enforceSystemCaller()
        val collection = queryCollection()
        cancellationSignal?.throwIfCanceled()
        if (repository.isConfigured) {
            repository.warmSmartSearch()
        }
        runCatching {
            if (repository.isConfigured) {
                repository.searchPeople(prefixText, cancellationSignal).take(MAX_PEOPLE_SUGGESTIONS)
            } else {
                emptyList()
            }
        }.onFailure {
            if (it is OperationCanceledException) throw it
            logProviderFailure(it)
        }.getOrDefault(emptyList()).forEach { person ->
            val id = personMediaId(person.id)
            addRow(arrayOf(id, person.name, FACE_SUGGESTION_TYPE, id))
        }
        this.extras = collectionExtras(collection.id)
    }

    @RequiresApi(36)
    override fun onSearchMedia(
        suggestedMediaSetId: String,
        fallbackSearchText: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        enforceSystemCaller()
        cancellationSignal?.throwIfCanceled()
        val pageSize = extras.pageSize(SEARCH_PAGE_SIZE, MAX_SEARCH_PAGE_SIZE)
        val pageToken = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
        val assetType = extractAssetType(extras)
        val collection = queryCollection()
        if (!suggestedMediaSetId.startsWith(ImmichRepository.PERSON_MEDIA_PREFIX)) {
            return searchCursor(collection, fallbackSearchText.orEmpty(), assetType, cancellationSignal)
        }
        val page = safelyQuery {
            repository.queryPersonAssets(
                personId = suggestedMediaSetId.removePrefix(ImmichRepository.PERSON_MEDIA_PREFIX),
                pageSize = pageSize,
                pageToken = pageToken,
                assetType = assetType,
                cancellationSignal = cancellationSignal,
            )
        }
        return mediaCursor(page, collection.generation).apply {
            this.extras = pagedCollectionExtras(collection.id, page.nextPageToken, honoredMimeTypes = assetType != null)
        }
    }

    @RequiresApi(36)
    override fun onSearchMedia(
        searchText: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        enforceSystemCaller()
        cancellationSignal?.throwIfCanceled()
        return searchCursor(queryCollection(), searchText, extractAssetType(extras), cancellationSignal)
    }

    /**
     * Smart search is capped at [ImmichRepository.SEARCH_RESULT_LIMIT] results and advertises no
     * next page, so the page arguments are deliberately not among the honored args here.
     */
    private fun searchCursor(
        collection: CollectionVersion,
        searchText: String,
        assetType: String?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        val page = safelyQuery { repository.search(searchText, assetType, cancellationSignal) }
        return mediaCursor(page, collection.generation).apply {
            this.extras = collectionExtras(collection.id).apply {
                if (assetType != null) {
                    putStringArrayList(
                        ContentResolver.EXTRA_HONORED_ARGS,
                        arrayListOf(Intent.EXTRA_MIME_TYPES),
                    )
                }
            }
        }
    }

    @Throws(FileNotFoundException::class)
    override fun onOpenMedia(
        mediaId: String,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?,
    ): ParcelFileDescriptor {
        enforceSystemCaller()
        cancellationSignal?.throwIfCanceled()
        return try {
            repository.openOriginal(mediaId, cancellationSignal)
        } catch (error: OperationCanceledException) {
            throw error
        } catch (error: Exception) {
            if (error is FileNotFoundException) throw error
            throw FileNotFoundException("Unable to open Immich media").apply { initCause(error) }
        }
    }

    @Throws(FileNotFoundException::class)
    override fun onOpenPreview(
        mediaId: String,
        size: Point,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor {
        enforceSystemCaller()
        cancellationSignal?.throwIfCanceled()
        val thumbnailOnly = extras?.getBoolean(
            CloudMediaProviderContract.EXTRA_PREVIEW_THUMBNAIL,
            false,
        ) ?: false
        return try {
            repository.openPreview(mediaId, size, thumbnailOnly, cancellationSignal)
        } catch (error: OperationCanceledException) {
            throw error
        } catch (error: Exception) {
            if (error is FileNotFoundException) throw error
            throw FileNotFoundException("Unable to open Immich preview").apply { initCause(error) }
        }
    }

    private fun mediaCursor(page: Page<ImmichAsset>, generation: Long): MatrixCursor {
        val localMatcher = repository.localMediaMatcher()
        return MatrixCursor(MEDIA_PROJECTION, page.items.size).apply {
            page.items.forEach { asset ->
                val localUri = runCatching { localMatcher.find(asset) }.getOrNull()
                addRow(
                    arrayOf<Any?>(
                        asset.id,
                        asset.mimeType,
                        asset.dateTakenMillis,
                        generation,
                        asset.sizeBytes,
                        asset.durationMillis.takeIf { it > 0L },
                        if (asset.isFavorite) 1 else 0,
                        asset.width.takeIf { it > 0 },
                        asset.height.takeIf { it > 0 },
                        asset.orientationDegrees.takeIf { it != 0 },
                        standardMimeExtension(asset.mimeType),
                        localUri?.toString(),
                    ),
                )
            }
        }
    }

    private fun safelyQuery(block: () -> Page<ImmichAsset>): Page<ImmichAsset> {
        if (!repository.isConfigured) return Page(emptyList(), null)
        return runCatching(block)
            .onFailure {
                if (it is OperationCanceledException) throw it
                logProviderFailure(it)
            }
            .getOrDefault(Page(emptyList(), null))
    }

    private fun collectionExtras(collectionId: String, nextPageToken: String? = null): Bundle = Bundle().apply {
        putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collectionId)
        if (nextPageToken != null) {
            putString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN, nextPageToken)
        }
    }

    private fun pagedCollectionExtras(
        collectionId: String,
        nextPageToken: String?,
        honoredMimeTypes: Boolean = false,
    ): Bundle = collectionExtras(collectionId, nextPageToken).apply {
        putStringArrayList(
            ContentResolver.EXTRA_HONORED_ARGS,
            arrayListOf<String>().apply {
                add(CloudMediaProviderContract.EXTRA_PAGE_SIZE)
                add(CloudMediaProviderContract.EXTRA_PAGE_TOKEN)
                if (honoredMimeTypes) add(Intent.EXTRA_MIME_TYPES)
            },
        )
    }

    private fun extractAssetType(extras: Bundle): String? {
        val mimeTypes = extras.getStringArray(Intent.EXTRA_MIME_TYPES)
            ?.filter { it.isNotBlank() }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val allImages = mimeTypes.all { it.equals("image/*", ignoreCase = true) }
        if (allImages) return "IMAGE"
        val allVideos = mimeTypes.all { it.equals("video/*", ignoreCase = true) }
        if (allVideos) return "VIDEO"
        return null
    }

    private fun currentCollection() = CollectionVersion(repository.collectionId(), repository.generation())

    private fun queryCollection() = advertisedCollection ?: currentCollection()

    private fun scheduleSyncCheck() {
        val repo = repository
        if (!SYNC_IN_FLIGHT.compareAndSet(false, true)) return
        SYNC_EXECUTOR.execute {
            val changed = try {
                runCatching { repo.pollChanges() }.getOrDefault(false)
            } finally {
                SYNC_IN_FLIGHT.set(false)
            }
            if (changed) {
                // The collection id and generation just moved, so the value cached for this sync
                // pass is stale. Dropping it makes the next cursor advertise the new collection,
                // which is how MediaProvider is told to restart rather than commit mixed data.
                advertisedCollection = null
                repo.notifyPickerOfChanges()
            }
        }
    }

    private fun Bundle.pageSize(default: Int, maximum: Int = MAX_PAGE_SIZE): Int =
        getInt(CloudMediaProviderContract.EXTRA_PAGE_SIZE, default)
            .takeIf { it > 0 }
            ?.coerceAtMost(maximum)
            ?: default

    private fun personMediaId(personId: String) = ImmichRepository.PERSON_MEDIA_PREFIX + personId

    private fun standardMimeExtension(mimeType: String): Int = when (mimeType.lowercase()) {
        "image/gif" -> CloudMediaProviderContract.MediaColumns.STANDARD_MIME_TYPE_EXTENSION_GIF
        else -> CloudMediaProviderContract.MediaColumns.STANDARD_MIME_TYPE_EXTENSION_NONE
    }

    private fun enforceSystemCaller() {
        if (Binder.getCallingUid() == Process.myUid()) return
        val permission = context?.checkCallingPermission(
            CloudMediaProviderContract.MANAGE_CLOUD_MEDIA_PROVIDERS_PERMISSION,
        ) ?: PackageManager.PERMISSION_DENIED
        if (permission != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Only Android's system Photo Picker may access this provider")
        }
    }

    private fun logProviderFailure(error: Throwable) {
        if (error is RemoteQueryDeferredException) {
            Log.d(TAG, error.message.orEmpty())
        } else {
            Log.w(TAG, "Provider request failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        }
    }

    private data class CollectionVersion(val id: String, val generation: Long)

    private companion object {
        const val TAG = "ImmichCloudProvider"
        // Immich accepts up to 1000 per page. Capping at 100 turned a 20k library into 200 round
        // trips instead of 40; cursors travel through a CursorWindow in shared memory, so wider
        // pages cost far less than the extra requests did.
        const val DEFAULT_PAGE_SIZE = 500
        const val MAX_PAGE_SIZE = 500

        // Search stays narrow: the first page should come back fast, and Immich's smart search
        // gets slower the more results it has to rank.
        const val SEARCH_PAGE_SIZE = 100
        const val MAX_SEARCH_PAGE_SIZE = 100
        const val MAX_PEOPLE_SUGGESTIONS = 20
        const val PEOPLE_CATEGORY_ID = "immich:people"
        const val PEOPLE_AND_PETS_CATEGORY_TYPE = "com.android.providers.media.MEDIA_CATEGORY_TYPE_PEOPLE_AND_PETS"
        const val FACE_SUGGESTION_TYPE = "com.android.providers.media.SEARCH_SUGGESTION_FACE"

        val SYNC_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "immich-picker-sync").apply { isDaemon = true }
        }

        /** Keeps a burst of picker callbacks from queueing one sync pass behind another. */
        val SYNC_IN_FLIGHT = AtomicBoolean(false)

        val MEDIA_PROJECTION = arrayOf(
            CloudMediaProviderContract.MediaColumns.ID,
            CloudMediaProviderContract.MediaColumns.MIME_TYPE,
            CloudMediaProviderContract.MediaColumns.DATE_TAKEN_MILLIS,
            CloudMediaProviderContract.MediaColumns.SYNC_GENERATION,
            CloudMediaProviderContract.MediaColumns.SIZE_BYTES,
            CloudMediaProviderContract.MediaColumns.DURATION_MILLIS,
            CloudMediaProviderContract.MediaColumns.IS_FAVORITE,
            CloudMediaProviderContract.MediaColumns.WIDTH,
            CloudMediaProviderContract.MediaColumns.HEIGHT,
            CloudMediaProviderContract.MediaColumns.ORIENTATION,
            CloudMediaProviderContract.MediaColumns.STANDARD_MIME_TYPE_EXTENSION,
            CloudMediaProviderContract.MediaColumns.MEDIA_STORE_URI,
        )

        val ALBUM_PROJECTION = arrayOf(
            CloudMediaProviderContract.AlbumColumns.ID,
            CloudMediaProviderContract.AlbumColumns.DISPLAY_NAME,
            CloudMediaProviderContract.AlbumColumns.MEDIA_COUNT,
            CloudMediaProviderContract.AlbumColumns.MEDIA_COVER_ID,
            CloudMediaProviderContract.AlbumColumns.DATE_TAKEN_MILLIS,
        )

        @RequiresApi(36)
        val MEDIA_CATEGORY_PROJECTION = arrayOf(
            CloudMediaProviderContract.MediaCategoryColumns.ID,
            CloudMediaProviderContract.MediaCategoryColumns.DISPLAY_NAME,
            CloudMediaProviderContract.MediaCategoryColumns.MEDIA_CATEGORY_TYPE,
            CloudMediaProviderContract.MediaCategoryColumns.MEDIA_COVER_ID1,
            CloudMediaProviderContract.MediaCategoryColumns.MEDIA_COVER_ID2,
            CloudMediaProviderContract.MediaCategoryColumns.MEDIA_COVER_ID3,
            CloudMediaProviderContract.MediaCategoryColumns.MEDIA_COVER_ID4,
        )

        @RequiresApi(36)
        val MEDIA_SET_PROJECTION = arrayOf(
            CloudMediaProviderContract.MediaSetColumns.ID,
            CloudMediaProviderContract.MediaSetColumns.DISPLAY_NAME,
            CloudMediaProviderContract.MediaSetColumns.MEDIA_COUNT,
            CloudMediaProviderContract.MediaSetColumns.MEDIA_COVER_ID,
        )

        @RequiresApi(36)
        val SEARCH_SUGGESTION_PROJECTION = arrayOf(
            CloudMediaProviderContract.SearchSuggestionColumns.MEDIA_SET_ID,
            CloudMediaProviderContract.SearchSuggestionColumns.DISPLAY_TEXT,
            CloudMediaProviderContract.SearchSuggestionColumns.TYPE,
            CloudMediaProviderContract.SearchSuggestionColumns.MEDIA_COVER_ID,
        )
    }
}
