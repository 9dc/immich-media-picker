package com.immichpicker.app.data.repository

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.immichpicker.app.BuildConfig
import com.immichpicker.app.data.api.ImmichApiClient
import com.immichpicker.app.data.api.SearchMetadataRequestDto
import com.immichpicker.app.data.api.SearchSmartRequestDto
import com.immichpicker.app.data.dedup.MediaDeduplicator
import com.immichpicker.app.data.local.LocalMediaScanner
import com.immichpicker.app.data.mapper.ImmichMapper.toMediaItem
import com.immichpicker.app.data.mapper.ImmichMapper.toPersonItem
import com.immichpicker.app.data.mapper.ImmichMapper.toRemoteAlbum
import com.immichpicker.app.data.model.LocalFolder
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.data.model.PersonItem
import com.immichpicker.app.data.model.RemoteAlbum
import com.immichpicker.app.data.model.SearchMode
import com.immichpicker.app.data.prefs.ImmichPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PagedMediaResult(
    val items: List<MediaItem>,
    val nextPage: Int?,
    val remoteError: String? = null
)

data class UnifiedSearchResult(
    val items: List<MediaItem>,
    val matchingPeople: List<PersonItem>,
    val nextPage: Int?,
    val remoteError: String? = null
)

data class ResolvedMediaUri(
    val item: MediaItem,
    val uri: Uri,
    val mimeType: String
)

class MediaRepository(
    private val context: Context,
    val preferences: ImmichPreferences,
    val apiClient: ImmichApiClient,
    private val localScanner: LocalMediaScanner
) {
    @Volatile
    private var cachedLocalItems: List<MediaItem> = emptyList()

    @Volatile
    private var lastLocalScanMs: Long = 0L

    private val downloadCacheDir: File
        get() = File(context.cacheDir, "immich_picked").apply { mkdirs() }

    private fun apiTypeParam(allowImages: Boolean, allowVideos: Boolean): String? = when {
        allowImages && allowVideos -> null
        allowImages -> "IMAGE"
        allowVideos -> "VIDEO"
        else -> null
    }

    suspend fun loadLocalMedia(
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        forceRefresh: Boolean = false
    ): List<MediaItem> {
        val now = System.currentTimeMillis()
        if (forceRefresh || cachedLocalItems.isEmpty() || (now - lastLocalScanMs) > 30_000L) {
            cachedLocalItems = localScanner.scanAllMedia(includeImages = true, includeVideos = true)
            lastLocalScanMs = now
        }
        return cachedLocalItems.filter { item ->
            (item.type == MediaType.IMAGE && allowImages) ||
                (item.type == MediaType.VIDEO && allowVideos)
        }
    }

    suspend fun getLocalFolders(
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        forceRefresh: Boolean = false
    ): List<LocalFolder> {
        val local = loadLocalMedia(allowImages, allowVideos, forceRefresh)
        return localScanner.buildFolders(local)
    }

    suspend fun getLocalItemsInFolder(
        bucketId: String,
        allowImages: Boolean = true,
        allowVideos: Boolean = true
    ): List<MediaItem> {
        val local = loadLocalMedia(allowImages, allowVideos)
        return local.filter { (it.localBucketId ?: "unknown") == bucketId }
    }

    suspend fun fetchRemoteTimelinePage(
        page: Int,
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        pageSize: Int = 200
    ): PagedMediaResult {
        val config = preferences.config.value
        if (!config.isConfigured) {
            return PagedMediaResult(items = emptyList(), nextPage = null)
        }
        return runCatching {
            val response = apiClient.searchMetadata(
                SearchMetadataRequestDto(
                    page = page,
                    size = pageSize,
                    order = "desc",
                    withExif = true,
                    isTrashed = false,
                    type = apiTypeParam(allowImages, allowVideos)
                )
            )
            val mapped = response.items
                .filterNot { it.isTrashed }
                .map { it.toMediaItem(config.serverUrl) }
                .filter { (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos) }
            val next = parseNextPage(response.nextPage, page, response.items.size, pageSize)
            PagedMediaResult(items = mapped, nextPage = next)
        }.getOrElse { err ->
            PagedMediaResult(
                items = emptyList(),
                nextPage = null,
                remoteError = err.message ?: "Could not reach Immich server"
            )
        }
    }

    suspend fun mergeTimeline(
        remoteItems: List<MediaItem>,
        localItems: List<MediaItem>
    ): List<MediaItem> = withContext(Dispatchers.Default) {
        MediaDeduplicator.mergeAndDeduplicate(
            remoteItems = remoteItems,
            localItems = localItems,
            sortDescending = true,
            localSha1Provider = { localScanner.computeBase64Sha1(it) }
        )
    }

    suspend fun attachLocalMatches(
        remoteItems: List<MediaItem>,
        allowImages: Boolean = true,
        allowVideos: Boolean = true
    ): List<MediaItem> = withContext(Dispatchers.Default) {
        val local = loadLocalMedia(allowImages, allowVideos)
        MediaDeduplicator.attachLocalCopies(
            remoteItems = remoteItems,
            localItems = local,
            localSha1Provider = { localScanner.computeBase64Sha1(it) }
        )
    }

    suspend fun fetchRemoteFavoritesPage(
        page: Int,
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        pageSize: Int = 200
    ): PagedMediaResult {
        val config = preferences.config.value
        if (!config.isConfigured) {
            return PagedMediaResult(items = emptyList(), nextPage = null)
        }
        return runCatching {
            val response = apiClient.searchMetadata(
                SearchMetadataRequestDto(
                    page = page,
                    size = pageSize,
                    order = "desc",
                    withExif = true,
                    isTrashed = false,
                    isFavorite = true,
                    type = apiTypeParam(allowImages, allowVideos)
                )
            )
            val mapped = response.items
                .filterNot { it.isTrashed }
                .map { it.toMediaItem(config.serverUrl) }
                .filter { (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos) }
            val next = parseNextPage(response.nextPage, page, response.items.size, pageSize)
            PagedMediaResult(items = mapped, nextPage = next)
        }.getOrElse { err ->
            PagedMediaResult(
                items = emptyList(),
                nextPage = null,
                remoteError = err.message ?: "Failed to load favorites"
            )
        }
    }

    suspend fun loadRemoteAlbums(): Result<List<RemoteAlbum>> {
        val config = preferences.config.value
        if (!config.isConfigured) return Result.success(emptyList())
        return runCatching {
            apiClient.getAllAlbums()
                .map { it.toRemoteAlbum(config.serverUrl) }
                .sortedByDescending { it.updatedAtMs }
        }
    }

    suspend fun loadAlbumAssets(
        albumId: String,
        page: Int,
        allowImages: Boolean = true,
        allowVideos: Boolean = true
    ): PagedMediaResult {
        val config = preferences.config.value
        if (!config.isConfigured) return PagedMediaResult(emptyList(), null)

        return runCatching {
            if (page == 1) {
                val detail = runCatching { apiClient.getAlbumDetail(albumId) }.getOrNull()
                if (detail != null && detail.assets.isNotEmpty() && detail.assets.size >= detail.assetCount) {
                    val mapped = detail.assets
                        .filterNot { it.isTrashed }
                        .map { it.toMediaItem(config.serverUrl) }
                        .filter { (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos) }
                        .sortedByDescending { it.timestampMs }
                    val linked = attachLocalMatches(mapped, allowImages, allowVideos)
                    return@runCatching PagedMediaResult(items = linked, nextPage = null)
                }
            }
            val pageSize = 200
            val response = apiClient.searchMetadata(
                SearchMetadataRequestDto(
                    page = page,
                    size = pageSize,
                    order = "desc",
                    withExif = true,
                    isTrashed = false,
                    albumIds = listOf(albumId),
                    type = apiTypeParam(allowImages, allowVideos)
                )
            )
            val mapped = response.items
                .filterNot { it.isTrashed }
                .map { it.toMediaItem(config.serverUrl) }
                .filter { (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos) }
            val linked = attachLocalMatches(mapped, allowImages, allowVideos)
            val next = parseNextPage(response.nextPage, page, response.items.size, pageSize)
            PagedMediaResult(items = linked, nextPage = next)
        }.getOrElse { err ->
            PagedMediaResult(emptyList(), null, err.message ?: "Failed to load album")
        }
    }

    suspend fun loadPeople(): Result<List<PersonItem>> {
        val config = preferences.config.value
        if (!config.isConfigured) return Result.success(emptyList())
        return runCatching {
            apiClient.getAllPeople()
                .filterNot { it.isHidden }
                .map { it.toPersonItem(config.serverUrl) }
                .sortedWith(
                    compareByDescending<PersonItem> { it.isFavorite }
                        .thenByDescending { it.name.isNotBlank() }
                        .thenBy { it.name.lowercase(Locale.getDefault()) }
                )
        }
    }

    suspend fun loadPersonAssets(
        personId: String,
        page: Int,
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        pageSize: Int = 200
    ): PagedMediaResult {
        val config = preferences.config.value
        if (!config.isConfigured) return PagedMediaResult(emptyList(), null)

        return runCatching {
            val response = apiClient.searchMetadata(
                SearchMetadataRequestDto(
                    page = page,
                    size = pageSize,
                    order = "desc",
                    withExif = true,
                    isTrashed = false,
                    personIds = listOf(personId),
                    type = apiTypeParam(allowImages, allowVideos)
                )
            )
            val mapped = response.items
                .filterNot { it.isTrashed }
                .map { it.toMediaItem(config.serverUrl) }
                .filter { (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos) }
            val linked = attachLocalMatches(mapped, allowImages, allowVideos)
            val next = parseNextPage(response.nextPage, page, response.items.size, pageSize)
            PagedMediaResult(items = linked, nextPage = next)
        }.getOrElse { err ->
            PagedMediaResult(emptyList(), null, err.message ?: "Failed to load person's media")
        }
    }

    /**
     * @param maxRemoteResults When set, returns only the best remote hits as a single page. Needed for system
     * pickers, which re-sort results by date: smart search ranks the whole library instead of filtering it,
     * so without a cap recent but irrelevant items would end up on top.
     */
    suspend fun searchUnified(
        query: String,
        mode: SearchMode,
        page: Int = 1,
        favoritesOnly: Boolean = false,
        allowImages: Boolean = true,
        allowVideos: Boolean = true,
        maxRemoteResults: Int? = null
    ): UnifiedSearchResult = coroutineScope {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return@coroutineScope UnifiedSearchResult(emptyList(), emptyList(), null)
        }

        val config = preferences.config.value
        val typeParam = apiTypeParam(allowImages, allowVideos)
        val favParam = if (favoritesOnly) true else null
        val pageSize = maxRemoteResults ?: 150

        val localDeferred = async(Dispatchers.Default) {
            val allLocal = loadLocalMedia(allowImages, allowVideos)
            if (page == 1) filterLocalByQuery(allLocal, cleanQuery, favoritesOnly) else emptyList()
        }

        val allLocalDeferred = async(Dispatchers.Default) {
            loadLocalMedia(allowImages, allowVideos)
        }

        if (!config.isConfigured) {
            return@coroutineScope UnifiedSearchResult(
                items = localDeferred.await(),
                matchingPeople = emptyList(),
                nextPage = null
            )
        }

        val peopleDeferred = async {
            if (page == 1) {
                runCatching {
                    apiClient.searchPeople(cleanQuery)
                        .filterNot { it.isHidden }
                        .map { it.toPersonItem(config.serverUrl) }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }

        var remoteError: String? = null
        var nextPage: Int? = null
        val remoteResults = mutableListOf<MediaItem>()

        when (mode) {
            SearchMode.SMART -> {
                val smartDeferred = async {
                    runCatching {
                        apiClient.searchSmart(
                            SearchSmartRequestDto(
                                query = cleanQuery,
                                page = page,
                                size = pageSize,
                                withExif = true,
                                isTrashed = false,
                                isFavorite = favParam,
                                type = typeParam
                            )
                        )
                    }
                }
                val fileDeferred = async {
                    if (page == 1) {
                        runCatching {
                            apiClient.searchMetadata(
                                SearchMetadataRequestDto(
                                    page = 1,
                                    size = 60,
                                    withExif = true,
                                    isTrashed = false,
                                    isFavorite = favParam,
                                    type = typeParam,
                                    originalFileName = cleanQuery
                                )
                            ).items
                        }.getOrDefault(emptyList())
                    } else emptyList()
                }

                val smartOutcome = smartDeferred.await()
                smartOutcome.onSuccess { pageDto ->
                    remoteResults.addAll(
                        pageDto.items.filterNot { it.isTrashed }.map { it.toMediaItem(config.serverUrl) }
                    )
                    nextPage = parseNextPage(pageDto.nextPage, page, pageDto.items.size, pageSize)
                }.onFailure { err ->
                    remoteError = err.message ?: "Smart search failed"
                }

                val fileHits = fileDeferred.await()
                    .filterNot { it.isTrashed }
                    .map { it.toMediaItem(config.serverUrl) }
                if (maxRemoteResults != null) {
                    // Filename hits go first so the cap keeps them, but may only take half the slots from smart hits
                    remoteResults.addAll(0, fileHits.take(maxRemoteResults / 2))
                } else {
                    remoteResults.addAll(fileHits)
                }
            }

            SearchMode.METADATA -> {
                val fileDeferred = async {
                    runCatching {
                        apiClient.searchMetadata(
                            SearchMetadataRequestDto(
                                page = page,
                                size = pageSize,
                                withExif = true,
                                isTrashed = false,
                                isFavorite = favParam,
                                type = typeParam,
                                originalFileName = cleanQuery
                            )
                        )
                    }
                }
                val cityDeferred = async {
                    if (page == 1) {
                        runCatching {
                            apiClient.searchMetadata(
                                SearchMetadataRequestDto(
                                    page = 1,
                                    size = 80,
                                    withExif = true,
                                    isTrashed = false,
                                    isFavorite = favParam,
                                    type = typeParam,
                                    city = cleanQuery
                                )
                            ).items
                        }.getOrDefault(emptyList())
                    } else emptyList()
                }
                val countryDeferred = async {
                    if (page == 1) {
                        runCatching {
                            apiClient.searchMetadata(
                                SearchMetadataRequestDto(
                                    page = 1,
                                    size = 80,
                                    withExif = true,
                                    isTrashed = false,
                                    isFavorite = favParam,
                                    type = typeParam,
                                    country = cleanQuery
                                )
                            ).items
                        }.getOrDefault(emptyList())
                    } else emptyList()
                }
                val modelDeferred = async {
                    if (page == 1) {
                        runCatching {
                            apiClient.searchMetadata(
                                SearchMetadataRequestDto(
                                    page = 1,
                                    size = 80,
                                    withExif = true,
                                    isTrashed = false,
                                    isFavorite = favParam,
                                    type = typeParam,
                                    model = cleanQuery
                                )
                            ).items
                        }.getOrDefault(emptyList())
                    } else emptyList()
                }

                fileDeferred.await().onSuccess { pageDto ->
                    remoteResults.addAll(
                        pageDto.items.filterNot { it.isTrashed }.map { it.toMediaItem(config.serverUrl) }
                    )
                    nextPage = parseNextPage(pageDto.nextPage, page, pageDto.items.size, pageSize)
                }.onFailure { err ->
                    remoteError = err.message ?: "Metadata search failed"
                }

                (cityDeferred.await() + countryDeferred.await() + modelDeferred.await())
                    .filterNot { it.isTrashed }
                    .mapTo(remoteResults) { it.toMediaItem(config.serverUrl) }
            }

            SearchMode.OCR -> {
                runCatching {
                    apiClient.searchMetadata(
                        SearchMetadataRequestDto(
                            page = page,
                            size = pageSize,
                            withExif = true,
                            isTrashed = false,
                            isFavorite = favParam,
                            type = typeParam,
                            ocr = cleanQuery
                        )
                    )
                }.onSuccess { pageDto ->
                    remoteResults.addAll(
                        pageDto.items.filterNot { it.isTrashed }.map { it.toMediaItem(config.serverUrl) }
                    )
                    nextPage = parseNextPage(pageDto.nextPage, page, pageDto.items.size, pageSize)
                }.onFailure { err ->
                    remoteError = err.message ?: "OCR search failed"
                }
            }
        }

        val filteredRemote = remoteResults.filter {
            (it.type == MediaType.IMAGE && allowImages) || (it.type == MediaType.VIDEO && allowVideos)
        }
        val allLocal = allLocalDeferred.await()
        val localHits = localDeferred.await()

        // First attach any local copy to remote hits (for instant local picking),
        // then append local-only search hits that didn't already match a remote hit.
        val linkedRemote = withContext(Dispatchers.Default) {
            MediaDeduplicator.attachLocalCopies(
                remoteItems = filteredRemote,
                localItems = allLocal,
                localSha1Provider = { localScanner.computeBase64Sha1(it) }
            ).take(maxRemoteResults ?: Int.MAX_VALUE)
        }

        val mergedSearch = withContext(Dispatchers.Default) {
            if (mode == SearchMode.SMART) {
                // Keep CLIP relevance order for remote items, append non-duplicate local hits
                val matchedLocalIds = linkedRemote.mapNotNull { it.localId }.toHashSet()
                linkedRemote + localHits.filter { it.localId == null || it.localId !in matchedLocalIds }
            } else {
                MediaDeduplicator.mergeAndDeduplicate(
                    remoteItems = filteredRemote.take(maxRemoteResults ?: Int.MAX_VALUE),
                    localItems = localHits,
                    sortDescending = true,
                    localSha1Provider = { localScanner.computeBase64Sha1(it) }
                )
            }
        }

        UnifiedSearchResult(
            items = mergedSearch,
            matchingPeople = peopleDeferred.await(),
            nextPage = if (maxRemoteResults == null) nextPage else null,
            remoteError = if (mergedSearch.isEmpty()) remoteError else null
        )
    }

    /**
     * Resolves selected MediaItems to shareable content:// URIs.
     * Local and Synced items resolve immediately via their local MediaStore URI (zero download).
     * Remote-only items are downloaded (or served from LRU cache) and exposed via FileProvider.
     */
    suspend fun resolveItemsForPicking(
        items: List<MediaItem>,
        onItemProgress: (currentIndex: Int, totalCount: Int, itemName: String, fraction: Float) -> Unit = { _, _, _, _ -> }
    ): List<ResolvedMediaUri> = withContext(Dispatchers.IO) {
        val resolved = ArrayList<ResolvedMediaUri>(items.size)
        val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"

        items.forEachIndexed { index, item ->
            val localUri = item.localUri
            if (localUri != null && canReadLocalUri(localUri)) {
                onItemProgress(index + 1, items.size, item.displayName, 1f)
                resolved.add(ResolvedMediaUri(item, localUri, item.mimeType))
            } else {
                val remoteId = item.remoteId
                    ?: throw IllegalStateException("Media item '${item.displayName}' has neither local nor remote source")
                val cachedFile = downloadToCache(
                    remoteId = remoteId,
                    displayName = item.displayName
                ) { downloaded, total ->
                    val frac = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else -1f
                    onItemProgress(index + 1, items.size, item.displayName, frac)
                }
                val contentUri = FileProvider.getUriForFile(context, authority, cachedFile)
                resolved.add(ResolvedMediaUri(item, contentUri, item.mimeType))
            }
        }
        trimDownloadCacheIfNeeded()
        resolved
    }

    suspend fun downloadRemoteFileToCache(remoteId: String, displayName: String): File =
        withContext(Dispatchers.IO) {
            downloadToCache(remoteId, displayName) { _, _ -> }
        }

    fun clearDownloadCache(): Long {
        var freed = 0L
        downloadCacheDir.listFiles()?.forEach { file ->
            freed += file.length()
            file.delete()
        }
        return freed
    }

    fun getDownloadCacheSizeBytes(): Long {
        return downloadCacheDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    fun getCloudProviderStatus() = com.immichpicker.app.provider.CloudMediaSyncHelper.getStatus(context)

    fun notifyCloudMediaChanged(fullResync: Boolean = false): Boolean =
        com.immichpicker.app.provider.CloudMediaSyncHelper.notifyMediaChanged(context, fullResync)

    private suspend fun downloadToCache(
        remoteId: String,
        displayName: String,
        onProgress: (Long, Long) -> Unit
    ): File {
        val safeName = sanitizeFileName(displayName.ifBlank { "$remoteId.bin" })
        // Put each asset in a subdirectory named by remoteId so the file keeps its clean original name
        // (WhatsApp/Telegram/Gmail display the filename from FileProvider path!).
        val assetDir = File(downloadCacheDir, remoteId.take(36)).apply { mkdirs() }
        val targetFile = File(assetDir, safeName)
        if (targetFile.exists() && targetFile.length() > 0L) {
            targetFile.setLastModified(System.currentTimeMillis())
            onProgress(targetFile.length(), targetFile.length())
            return targetFile
        }
        return apiClient.downloadAssetOriginal(remoteId, targetFile, onProgress)
    }

    private fun canReadLocalUri(uri: Uri): Boolean = runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    private fun trimDownloadCacheIfNeeded(maxBytes: Long = 500L * 1024L * 1024L) {
        val allFiles = downloadCacheDir.walkTopDown().filter { it.isFile }.toList()
        var total = allFiles.sumOf { it.length() }
        if (total <= maxBytes) return
        val oldestFirst = allFiles.sortedBy { it.lastModified() }
        for (file in oldestFirst) {
            if (total <= maxBytes * 3 / 4) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                file.parentFile?.let { parent ->
                    if (parent != downloadCacheDir && parent.listFiles().isNullOrEmpty()) {
                        parent.delete()
                    }
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(120)
    }

    private fun filterLocalByQuery(
        localItems: List<MediaItem>,
        query: String,
        favoritesOnly: Boolean
    ): List<MediaItem> {
        val tokens = query.lowercase(Locale.getDefault())
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        val dateFmt = SimpleDateFormat("yyyy MMMM MMM dd", Locale.getDefault())

        return localItems.filter { item ->
            if (favoritesOnly && !item.isFavorite) return@filter false
            val dateStr = if (item.timestampMs > 0L) dateFmt.format(Date(item.timestampMs)) else ""
            val haystack = buildString {
                append(item.displayName).append(' ')
                append(item.localBucketName.orEmpty()).append(' ')
                append(item.mimeType).append(' ')
                append(dateStr)
            }.lowercase(Locale.getDefault())
            tokens.all { token -> haystack.contains(token) }
        }
    }

    private fun parseNextPage(
        rawNextPage: String?,
        currentPage: Int,
        returnedCount: Int,
        pageSize: Int
    ): Int? {
        if (!rawNextPage.isNullOrBlank()) {
            return rawNextPage.toIntOrNull() ?: (currentPage + 1)
        }
        return if (returnedCount >= pageSize) currentPage + 1 else null
    }

    companion object {
        /** Cap for search results handed to system pickers, which sort by date instead of relevance. */
        const val SYSTEM_PICKER_SEARCH_LIMIT = 50
    }
}
