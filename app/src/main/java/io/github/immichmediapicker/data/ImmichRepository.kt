package io.github.immichmediapicker.data

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import io.github.immichmediapicker.local.LocalMediaIndex
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ImmichRepository private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val credentials = CredentialStore(appContext)
    private val syncState = SyncStateStore(appContext)
    private val api = ImmichApi()
    private val diskCache = MediaDiskCache(appContext)
    private val localMedia = LocalMediaIndex(appContext)
    private val assetsLock = Any()
    private val assetsById = object : LinkedHashMap<String, ImmichAsset>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImmichAsset>): Boolean =
            size > MAX_CACHED_ASSETS
    }
    private val pollLock = Any()
    private val cacheLock = Any()
    private val searchCacheLock = Any()
    private val searchCache = object : LinkedHashMap<SearchKey, Timed<Page<ImmichAsset>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SearchKey, Timed<Page<ImmichAsset>>>): Boolean =
            size > MAX_CACHED_SEARCHES
    }
    private val inFlightSearches = ConcurrentHashMap<SearchKey, CompletableFuture<Page<ImmichAsset>>>()
    private val lastSmartSearchWarmupMillis = AtomicLong(0L)
    private val searchExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_SEARCHES) { runnable ->
        Thread(runnable, "immich-smart-search").apply { isDaemon = true }
    }
    private val remoteQueries = RemoteQueryGate(
        retryDelayMillis = REMOTE_QUERY_RETRY_DELAY_MS,
        shouldBackOff = ::isReachabilityFailure,
    )

    /**
     * The picker asks for a screenful of thumbnails at once and every request arrives on one of the
     * process' ~15 binder threads. Without a cap, an unreachable or slow server parks all of them
     * and the next onGetMediaCollectionInfo/onQueryMedia has no thread left to run on — which stalls
     * MediaProvider and, through it, the app that opened the picker.
     */
    private val previewSlots = Semaphore(MAX_CONCURRENT_PREVIEW_DOWNLOADS, true)
    private val originalSlots = Semaphore(MAX_CONCURRENT_ORIGINAL_DOWNLOADS, true)

    private val previewQueries = RemoteQueryGate(
        retryDelayMillis = PREVIEW_RETRY_DELAY_MS,
        shouldBackOff = ::isReachabilityFailure,
    )

    /**
     * Search and suggestions get their own gates. Sharing one with the timeline meant a single slow
     * search armed a backoff that blanked the grid, the albums and the categories along with it.
     */
    private val searchQueries = RemoteQueryGate(
        retryDelayMillis = SEARCH_RETRY_DELAY_MS,
        shouldBackOff = ::isReachabilityFailure,
    )

    private val suggestionQueries = RemoteQueryGate(
        retryDelayMillis = SEARCH_RETRY_DELAY_MS,
        shouldBackOff = ::isReachabilityFailure,
    )

    @Volatile
    private var albumCache: Timed<List<ImmichAlbum>>? = null

    @Volatile
    private var peopleCache: Timed<List<ImmichPerson>>? = null

    val isConfigured: Boolean get() = credentials.load() != null

    val hasFullLocalMediaAccess: Boolean get() = localMedia.hasFullAccess()

    fun connection(): ImmichConfig? = credentials.load()

    fun connect(serverUrl: String, apiKey: String): ImmichConfig {
        val (normalizedUrl, info) = api.probe(serverUrl, apiKey)
        credentials.save(normalizedUrl, apiKey.trim(), info)
        syncState.reset()
        resetQueryGates()
        clearRuntimeCaches(clearFiles = true)
        return credentials.load() ?: error("The encrypted Immich connection could not be read back")
    }

    fun disconnect() {
        credentials.clear()
        syncState.reset()
        resetQueryGates()
        clearRuntimeCaches(clearFiles = true)
    }

    fun collectionId(): String {
        val account = credentials.account() ?: return "immich-unconfigured-v1"
        val identity = "${account.serverUrl}|${account.accountId}|provider-v3|${syncState.collectionEpoch}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        return "immich-${HEX.formatHex(digest, 0, 12)}"
    }

    fun generation(): Long = syncState.generation

    fun accountName(): String = credentials.account()?.accountName ?: "Immich — setup required"

    /**
     * Tells MediaProvider that the library changed. A plain ContentResolver.notifyChange on the
     * provider's own URI is not observed by anyone, so MediaProvider used to find out only when
     * the next picker opened — and then reset right in front of the user. This also lets it sync
     * proactively in the background.
     */
    fun notifyPickerOfChanges() {
        runCatching {
            MediaStore.notifyCloudMediaChangedEvent(
                appContext.contentResolver,
                "${appContext.packageName}.cloudmedia",
                collectionId(),
            )
        }.onFailure {
            // Thrown when this app is not the selected cloud provider, which is fine.
            Log.d(TAG, "Cloud media change notification not delivered: ${it.javaClass.simpleName}")
        }
    }

    fun pollChanges(force: Boolean = false): Boolean {
        val config = credentials.load() ?: return false
        synchronized(pollLock) {
            val now = System.currentTimeMillis()
            if (!force && now - syncState.lastPollMillis < SYNC_POLL_INTERVAL_MS) return false
            syncState.lastPollMillis = now
            if (syncState.syncStreamUnavailable && !syncStreamRecovered(config, now)) {
                return refreshWithoutSyncStream(config, now, force)
            }
            return try {
                val delta = api.sync(config)
                val oldGeneration = syncState.generation
                syncState.record(delta, observedThroughMillis = now)
                if (delta.acknowledgements.isNotEmpty()) {
                    try {
                        api.acknowledge(config, delta.acknowledgements)
                    } catch (error: ImmichApiException) {
                        if (error.statusCode == 401 || error.statusCode == 403 || error.statusCode == 404) {
                            enableFallback(now)
                            return true
                        }
                        throw error
                    }
                }
                val changed = syncState.generation != oldGeneration
                if (changed) clearRuntimeCaches(clearFiles = false)
                changed
            } catch (error: ImmichApiException) {
                if (error.statusCode == 401 || error.statusCode == 403 || error.statusCode == 404) {
                    enableFallback(now)
                    true
                } else {
                    Log.w(TAG, "Immich sync check failed with HTTP ${error.statusCode}")
                    false
                }
            } catch (error: IOException) {
                Log.w(TAG, "Immich sync check failed: ${error.javaClass.simpleName}")
                false
            } catch (error: RuntimeException) {
                Log.w(TAG, "Immich sync check failed: ${error.javaClass.simpleName}")
                false
            }
        }
    }

    fun forceFullRefresh() {
        resetQueryGates()
        resetCollection(System.currentTimeMillis())
    }

    fun cacheStats(): CacheStats = diskCache.stats()

    fun syncStatus(): SyncStatus = SyncStatus(
        usesSyncStream = !syncState.syncStreamUnavailable,
        lastPollMillis = syncState.lastPollMillis.takeIf { it > 0L },
    )

    fun deletedSince(generation: Long): List<String> = syncState.deletedSince(generation)

    /**
     * With [sinceGeneration] set this answers an incremental sync: only assets updated after that
     * generation's baseline are returned. If the baseline is unknown the whole library is listed,
     * which is a valid (if slower) superset. Either way the argument counts as honored, which
     * MediaProvider insists on — without it, it wipes and rebuilds the entire Immich catalog.
     */
    fun queryAssets(
        pageSize: Int,
        pageToken: String?,
        sinceGeneration: Long? = null,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val updatedAfter = sinceGeneration
            ?.let(syncState::generationBaseline)
            ?.let { (it - CLOCK_SKEW_MARGIN_MS).coerceAtLeast(0L) }
        val page = remoteQueries.query {
            api.assets(
                config = requireConfig(),
                pageToken = pageToken,
                pageSize = pageSize,
                updatedAfterMillis = updatedAfter,
                cancellationSignal = cancellationSignal,
            )
        }
        remember(page.items)
        return page
    }

    fun queryAlbumAssets(
        albumId: String,
        pageSize: Int,
        pageToken: String?,
        assetType: String? = null,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val page = remoteQueries.query {
            api.assets(
                config = requireConfig(),
                pageToken = pageToken,
                pageSize = pageSize,
                albumId = albumId,
                assetType = assetType,
                cancellationSignal = cancellationSignal,
            )
        }
        remember(page.items)
        return page
    }

    fun queryPersonAssets(
        personId: String,
        pageSize: Int,
        pageToken: String?,
        assetType: String? = null,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val page = searchQueries.query {
            api.assets(
                config = requireConfig(),
                pageToken = pageToken,
                pageSize = pageSize,
                personId = personId,
                assetType = assetType,
                timeoutSeconds = ImmichApi.SEARCH_METADATA_TIMEOUT_SECONDS,
                cancellationSignal = cancellationSignal,
            )
        }
        remember(page.items)
        return page
    }

    /**
     * Smart search ranks by relevance, but the picker re-sorts whatever it receives by date taken,
     * so that ranking never survives to the grid. A long tail of weak matches therefore does not
     * appear at the bottom, it gets scattered through the results. Returning only the strongest
     * matches is what keeps them out, and paging would defeat the cap, so there is no next page.
     *
     * Android's Photo Picker abandons slow searches after a few seconds (often before Immich's
     * CLIP model finishes a cold start). Running the network request on [searchExecutor] without
     * cancelling Immich on a picker timeout lets the server finish and populate [searchCache], so
     * an immediate retry or duplicate query resolves in milliseconds without blocking binder threads.
     */
    fun search(
        query: String,
        assetType: String? = null,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Page(emptyList(), null)
        val key = SearchKey(trimmed.lowercase(Locale.ROOT), assetType)
        cachedSearch(key)?.let { return it }
        cancellationSignal?.throwIfCanceled()
        val created = CompletableFuture<Page<ImmichAsset>>()
        val existing = inFlightSearches.putIfAbsent(key, created)
        val future = if (existing != null) {
            existing
        } else {
            try {
                searchExecutor.execute {
                    try {
                        val page = searchQueries.query {
                            api.smartSearch(
                                config = requireConfig(),
                                query = trimmed,
                                pageToken = null,
                                pageSize = SEARCH_RESULT_LIMIT,
                                assetType = assetType,
                                cancellationSignal = null,
                            )
                        }
                        val capped = Page(page.items.take(SEARCH_RESULT_LIMIT), null)
                        remember(capped.items)
                        val completedAt = System.currentTimeMillis()
                        lastSmartSearchWarmupMillis.set(completedAt)
                        synchronized(searchCacheLock) {
                            searchCache[key] = Timed(completedAt, capped)
                        }
                        created.complete(capped)
                    } catch (error: Throwable) {
                        created.completeExceptionally(error)
                    } finally {
                        inFlightSearches.remove(key, created)
                    }
                }
            } catch (error: Throwable) {
                inFlightSearches.remove(key, created)
                created.completeExceptionally(error)
            }
            created
        }
        return awaitFuture(future, cancellationSignal)
    }

    /**
     * Proactively warms Immich's CLIP model when the user opens the picker's search bar so the
     * actual query is much more likely to finish within Android's ~3-5s search UI deadline.
     */
    fun warmSmartSearch() {
        val config = credentials.load() ?: return
        val now = System.currentTimeMillis()
        val previous = lastSmartSearchWarmupMillis.get()
        if (now - previous < SMART_SEARCH_WARMUP_INTERVAL_MS) return
        if (!lastSmartSearchWarmupMillis.compareAndSet(previous, now)) return
        runCatching {
            searchExecutor.execute {
                runCatching { api.warmSmartSearch(config) }
                    .onFailure { lastSmartSearchWarmupMillis.compareAndSet(now, 0L) }
            }
        }.onFailure { lastSmartSearchWarmupMillis.compareAndSet(now, 0L) }
    }

    fun albums(cancellationSignal: CancellationSignal? = null): List<ImmichAlbum> =
        cached(albumCache) ?: synchronized(cacheLock) {
            cached(albumCache) ?: remoteQueries.query {
                api.albums(requireConfig(), cancellationSignal)
            }.also {
                albumCache = Timed(System.currentTimeMillis(), it)
            }
        }

    fun people(cancellationSignal: CancellationSignal? = null): List<ImmichPerson> =
        cached(peopleCache) ?: synchronized(cacheLock) {
            cached(peopleCache) ?: remoteQueries.query {
                api.people(requireConfig(), cancellationSignal)
            }.also {
                peopleCache = Timed(System.currentTimeMillis(), it)
            }
        }

    fun searchPeople(
        prefix: String,
        cancellationSignal: CancellationSignal? = null,
    ): List<ImmichPerson> {
        val trimmed = prefix.trim()
        if (trimmed.isEmpty()) return people(cancellationSignal)
        // Android drops search suggestions slower than ~300ms. Filter the cached named-people list
        // in memory whenever we already have it instead of hitting the network on every keystroke.
        cached(peopleCache)
            ?.takeIf { it.size < ImmichApi.PEOPLE_PAGE_SIZE }
            ?.let { cachedPeople ->
                return cachedPeople.filter { it.name.contains(trimmed, ignoreCase = true) }
            }
        return try {
            suggestionQueries.query { api.searchPeople(requireConfig(), trimmed, cancellationSignal) }
        } catch (error: ImmichApiException) {
            if (error.statusCode == 404) {
                people(cancellationSignal).filter { it.name.contains(trimmed, ignoreCase = true) }
            } else {
                throw error
            }
        }
    }

    fun localMediaMatcher(): LocalMediaIndex.Matcher = localMedia.matcher()

    fun invalidateLocalMedia() = localMedia.reset()

    fun warmLocalMediaIndex() = localMedia.warm()

    @Throws(FileNotFoundException::class)
    fun openOriginal(assetId: String, cancellationSignal: CancellationSignal?): ParcelFileDescriptor {
        val config = requireConfig()
        val key = "original:$assetId"
        diskCache.peek(MediaDiskCache.Area.ORIGINAL, key)?.let {
            return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        if (localMedia.hasAnyMediaPermission()) {
            val asset = resolveAsset(assetId, cancellationSignal)
            if (asset != null) {
                openLocalDescriptor(asset, cancellationSignal)?.let { return it }
            }
        }
        val file = withSlot(originalSlots, ORIGINAL_SLOT_WAIT_MS, "original", cancellationSignal) {
            diskCache.getOrDownload(MediaDiskCache.Area.ORIGINAL, key, cancellationSignal) { target ->
                api.downloadOriginal(config, assetId, target, cancellationSignal)
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    @Throws(FileNotFoundException::class)
    fun openPreview(
        mediaId: String,
        requestedSize: Point,
        thumbnailOnly: Boolean,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor {
        if (mediaId.startsWith(PERSON_MEDIA_PREFIX)) {
            return openPersonThumbnail(mediaId.removePrefix(PERSON_MEDIA_PREFIX), cancellationSignal)
        }
        // Grid thumbnails never need the asset record, so they must not pay for a metadata lookup.
        if (!thumbnailOnly) {
            val asset = resolveAsset(mediaId, cancellationSignal)
            if (asset?.isVideo == true) {
                return openVideoPreview(asset, cancellationSignal)
            }
        }
        val size = if (requestedSize.x <= 512 && requestedSize.y <= 512) "thumbnail" else "preview"
        return downloadPreview("preview:$mediaId:$size", cancellationSignal) { config, target ->
            api.downloadPreview(config, mediaId, size, target, cancellationSignal)
        }
    }

    private fun openVideoPreview(
        asset: ImmichAsset,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor {
        val mediaId = asset.id
        diskCache.peek(MediaDiskCache.Area.ORIGINAL, "original:$mediaId")?.let {
            return it.asAssetFileDescriptor()
        }
        if (localMedia.hasAnyMediaPermission()) {
            openLocalDescriptor(asset, cancellationSignal)?.let { descriptor ->
                return AssetFileDescriptor(descriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
        }
        val playbackKey = "playback:$mediaId"
        diskCache.peek(MediaDiskCache.Area.ORIGINAL, playbackKey)?.let {
            return it.asAssetFileDescriptor()
        }
        val config = requireConfig()
        val file = withSlot(originalSlots, ORIGINAL_SLOT_WAIT_MS, "video preview", cancellationSignal) {
            diskCache.getOrDownload(MediaDiskCache.Area.ORIGINAL, playbackKey, cancellationSignal) { target ->
                try {
                    api.downloadVideoPlayback(config, mediaId, target, cancellationSignal)
                } catch (error: ImmichApiException) {
                    if (error.statusCode == 404 || error.statusCode == 405 || error.statusCode == 501) {
                        api.downloadOriginal(config, mediaId, target, cancellationSignal)
                    } else {
                        throw error
                    }
                }
            }
        }
        return file.asAssetFileDescriptor()
    }

    private fun openLocalDescriptor(
        asset: ImmichAsset,
        cancellationSignal: CancellationSignal?,
    ): ParcelFileDescriptor? {
        val localUri: Uri = localMedia.find(asset) ?: return null
        return runCatching {
            appContext.contentResolver.openFileDescriptor(localUri, "r", cancellationSignal)
        }.onFailure {
            if (it is OperationCanceledException) throw it
        }.getOrNull()
    }

    private fun openPersonThumbnail(
        personId: String,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor = downloadPreview("person:$personId", cancellationSignal) { config, target ->
        api.downloadPersonThumbnail(config, personId, target, cancellationSignal)
    }

    private fun downloadPreview(
        key: String,
        cancellationSignal: CancellationSignal?,
        download: (ImmichConfig, File) -> Unit,
    ): AssetFileDescriptor {
        diskCache.peek(MediaDiskCache.Area.PREVIEW, key)?.let { return it.asAssetFileDescriptor() }
        val config = requireConfig()
        val file = withSlot(previewSlots, PREVIEW_SLOT_WAIT_MS, "preview", cancellationSignal) {
            previewQueries.query {
                diskCache.getOrDownload(MediaDiskCache.Area.PREVIEW, key, cancellationSignal) { target ->
                    download(config, target)
                }
            }
        }
        return file.asAssetFileDescriptor()
    }

    /**
     * Runs [block] only if a download slot frees up quickly. Giving up leaves a blank tile that the
     * picker re-requests on the next scroll, which is far better than holding a binder thread.
     */
    private fun <T> withSlot(
        slots: Semaphore,
        waitMillis: Long,
        label: String,
        cancellationSignal: CancellationSignal?,
        block: () -> T,
    ): T {
        cancellationSignal?.throwIfCanceled()
        val acquired = acquireSlot(slots, waitMillis, cancellationSignal)
        if (!acquired) {
            throw FileNotFoundException("Immich $label download skipped: too many downloads in flight")
        }
        return try {
            cancellationSignal?.throwIfCanceled()
            block()
        } finally {
            slots.release()
        }
    }

    private fun acquireSlot(
        slots: Semaphore,
        waitMillis: Long,
        cancellationSignal: CancellationSignal?,
    ): Boolean {
        if (slots.tryAcquire()) return true
        val currentThread = Thread.currentThread()
        val waiting = AtomicBoolean(true)
        cancellationSignal?.setOnCancelListener {
            if (waiting.compareAndSet(true, false)) {
                currentThread.interrupt()
            }
        }
        var acquired = false
        try {
            acquired = slots.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            if (cancellationSignal?.isCanceled == true) {
                throw OperationCanceledException()
            }
            Thread.currentThread().interrupt()
            return false
        } finally {
            waiting.set(false)
            cancellationSignal?.setOnCancelListener(null)
            if (cancellationSignal?.isCanceled == true) {
                // Clear any interrupt delivered just as tryAcquire completed.
                Thread.interrupted()
            }
        }
        if (cancellationSignal?.isCanceled == true) {
            if (acquired) slots.release()
            throw OperationCanceledException()
        }
        return acquired
    }

    private fun File.asAssetFileDescriptor() = AssetFileDescriptor(
        ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY),
        0,
        length(),
    )

    private fun resolveAsset(
        assetId: String,
        cancellationSignal: CancellationSignal? = null,
    ): ImmichAsset? {
        synchronized(assetsLock) { assetsById[assetId] }?.let { return it }
        return try {
            remoteQueries.query { api.asset(requireConfig(), assetId, cancellationSignal) }
                ?.also { asset -> synchronized(assetsLock) { assetsById[asset.id] = asset } }
        } catch (error: OperationCanceledException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private fun remember(assets: List<ImmichAsset>) {
        if (assets.isEmpty()) return
        synchronized(assetsLock) {
            assets.forEach { assetsById[it.id] = it }
        }
    }

    private fun requireConfig(): ImmichConfig = credentials.load()
        ?: throw IllegalStateException("Connect an Immich server in the app first")

    private fun isReachabilityFailure(error: Exception): Boolean = when (error) {
        is OperationCanceledException -> false
        is IOException -> true
        is ImmichApiException -> error.statusCode == 408 || error.statusCode == 429 || error.statusCode >= 500
        else -> false
    }

    private fun <T> cached(value: Timed<T>?): T? = value
        ?.takeIf { System.currentTimeMillis() - it.createdAtMillis < METADATA_CACHE_TTL_MS }
        ?.value

    private fun cachedSearch(key: SearchKey): Page<ImmichAsset>? = synchronized(searchCacheLock) {
        val entry = searchCache[key] ?: return null
        if (System.currentTimeMillis() - entry.createdAtMillis < SEARCH_CACHE_TTL_MS) {
            entry.value
        } else {
            searchCache.remove(key)
            null
        }
    }

    private fun <T> awaitFuture(
        future: CompletableFuture<T>,
        cancellationSignal: CancellationSignal?,
    ): T {
        if (future.isDone) return unwrapFuture(future)
        cancellationSignal?.throwIfCanceled()
        val currentThread = Thread.currentThread()
        val waiting = AtomicBoolean(true)
        cancellationSignal?.setOnCancelListener {
            if (waiting.compareAndSet(true, false)) {
                currentThread.interrupt()
            }
        }
        return try {
            unwrapFuture(future)
        } catch (_: InterruptedException) {
            if (cancellationSignal?.isCanceled == true) {
                throw OperationCanceledException()
            }
            Thread.currentThread().interrupt()
            throw OperationCanceledException()
        } finally {
            waiting.set(false)
            cancellationSignal?.setOnCancelListener(null)
            if (cancellationSignal?.isCanceled == true) {
                Thread.interrupted()
            }
        }
    }

    private fun <T> unwrapFuture(future: CompletableFuture<T>): T = try {
        future.get()
    } catch (error: ExecutionException) {
        val cause = error.cause
        if (cause is Exception) throw cause else throw error
    }

    /**
     * A single transient 404 or 403 — a server mid-upgrade, a proxy hiccup — used to strand the app
     * in periodic-refresh mode until the connection was set up again. Probe the stream now and then
     * so a recovered server is picked up on its own.
     *
     * The probe deliberately discards the delta it fetches: nothing is acknowledged, so Immich
     * replays the same events on the next call through the normal path.
     */
    private fun syncStreamRecovered(config: ImmichConfig, now: Long): Boolean {
        if (now < syncState.syncStreamRetryAtMillis) return false
        return try {
            api.sync(config)
            syncState.markSyncStreamRecovered()
            Log.i(TAG, "Immich sync stream is reachable again, resuming delta sync")
            true
        } catch (_: Exception) {
            // Staying in fallback must not bump the collection epoch: a key that permanently lacks
            // the sync permission would otherwise trigger a full rebuild on every retry.
            syncState.syncStreamRetryAtMillis = now + SYNC_STREAM_RETRY_INTERVAL_MS
            false
        }
    }

    /**
     * Without the sync stream there is no push feed for deletions, so the library polls Immich's
     * updatedAfter / trashedAfter filters. Changing the collection id is the only way to drop
     * assets deleted outright (bypassing trash), but it makes MediaProvider throw its cache away
     * and rebuild from scratch, which empties the Immich tab while it runs. Do that rarely, and
     * refresh incrementally in between.
     */
    private fun refreshWithoutSyncStream(config: ImmichConfig, now: Long, force: Boolean): Boolean {
        if (force || now - syncState.lastCollectionResetMillis >= FALLBACK_RESET_INTERVAL_MS) {
            resetCollection(now)
            return true
        }
        val since = syncState.deltaCheckpointMillis
        if (since <= 0L) {
            // Nothing to compare against yet; the first full read happens through onQueryMedia.
            syncState.deltaCheckpointMillis = now
            return false
        }
        val result = try {
            pollDelta(config, since)
        } catch (error: Exception) {
            // Leave the checkpoint alone so the next poll still covers this window.
            Log.w(TAG, "Immich change poll failed: ${error.javaClass.simpleName}")
            return false
        }
        if (result.requiresFullReset) {
            resetCollection(now)
            return true
        }
        // Prefer the server's HTTP Date header so future updatedAfter/trashedAfter queries track
        // server time instead of phone clock time; fall back to `now` captured before the poll.
        val nextCheckpoint = result.serverTimeMillis ?: now
        syncState.record(result.delta, observedThroughMillis = now, nextCheckpointMillis = nextCheckpoint)
        if (result.delta.eventCount == 0) return false
        clearRuntimeCaches(clearFiles = false)
        return true
    }

    /**
     * Reconstructs what the sync stream would have reported, using the two filters that do work
     * with API-key auth. A trashed-asset page count beyond [MAX_DELTA_PAGES] sets
     * [PollDeltaResult.requiresFullReset] so the caller rebuilds rather than dropping deletions.
     */
    private fun pollDelta(config: ImmichConfig, since: Long): PollDeltaResult {
        val changed = api.assetsChangedSince(config, since, DELTA_PROBE_PAGE_SIZE)
        val trashed = linkedSetOf<String>()
        var pageToken: String? = null
        var page = 0
        var trashedOverflow = false
        while (page < MAX_DELTA_PAGES) {
            val result = api.assetIdsTrashedSince(config, since, DELTA_TRASH_PAGE_SIZE, pageToken)
            trashed += result.items
            pageToken = result.nextPageToken ?: break
            page++
        }
        if (pageToken != null) {
            trashedOverflow = true
        }
        val changedEvents = changed.page.items.size +
            if (changed.page.items.isEmpty() && changed.page.nextPageToken != null) 1 else 0
        return PollDeltaResult(
            delta = SyncDelta(
                eventCount = changedEvents + trashed.size,
                deletedAssetIds = trashed,
                acknowledgements = emptyList(),
            ),
            serverTimeMillis = changed.serverTimeMillis,
            requiresFullReset = trashedOverflow,
        )
    }

    private fun enableFallback(now: Long) {
        syncState.enableFallback(nowMillis = now, retryAtMillis = now + SYNC_STREAM_RETRY_INTERVAL_MS)
        clearRuntimeCaches(clearFiles = false)
    }

    private fun resetCollection(now: Long) {
        syncState.resetCollection(now)
        clearRuntimeCaches(clearFiles = false)
    }

    private fun resetQueryGates() {
        remoteQueries.reset()
        previewQueries.reset()
        searchQueries.reset()
        suggestionQueries.reset()
    }

    private fun clearRuntimeCaches(clearFiles: Boolean) {
        synchronized(assetsLock) { assetsById.clear() }
        synchronized(searchCacheLock) { searchCache.clear() }
        inFlightSearches.clear()
        albumCache = null
        peopleCache = null
        if (clearFiles) {
            lastSmartSearchWarmupMillis.set(0L)
            diskCache.clear()
        }
    }

    private data class SearchKey(val query: String, val assetType: String?)

    private data class PollDeltaResult(
        val delta: SyncDelta,
        val serverTimeMillis: Long?,
        val requiresFullReset: Boolean,
    )

    private data class Timed<T>(val createdAtMillis: Long, val value: T)

    companion object {
        const val PERSON_MEDIA_PREFIX = "person:"
        private const val TAG = "ImmichRepository"
        private val HEX: HexFormat = HexFormat.of()
        private const val MAX_CACHED_ASSETS = 4_096
        private const val SYNC_POLL_INTERVAL_MS = 30_000L
        // Trashed assets are already caught by the change poll; the rebuild only exists to drop
        // assets deleted outright. Each one empties the Immich tab while it runs, so keep it rare.
        private const val FALLBACK_RESET_INTERVAL_MS = 7L * 24L * 60L * 60L * 1_000L

        // Baselines are phone time, Immich's updatedAt is server time. Re-reading a few extra
        // assets is harmless; missing a change because the clocks disagree is not.
        private const val CLOCK_SKEW_MARGIN_MS = 10L * 60L * 1_000L
        // Immich 3.x refuses its sync endpoints for API-key auth outright, so this probe usually
        // never succeeds. Keep it rare: it only exists so a server that starts allowing it, or a
        // genuinely transient failure, is picked up without reconnecting.
        private const val SYNC_STREAM_RETRY_INTERVAL_MS = 24L * 60L * 60L * 1_000L
        const val SEARCH_RESULT_LIMIT = 50
        private const val MAX_CACHED_SEARCHES = 16
        private const val MAX_CONCURRENT_SEARCHES = 2
        private const val SEARCH_CACHE_TTL_MS = 60_000L
        private const val SMART_SEARCH_WARMUP_INTERVAL_MS = 3L * 60L * 1_000L

        private const val DELTA_PROBE_PAGE_SIZE = 20
        private const val DELTA_TRASH_PAGE_SIZE = 500
        private const val MAX_DELTA_PAGES = 5
        private const val METADATA_CACHE_TTL_MS = 5L * 60L * 1_000L
        private const val REMOTE_QUERY_RETRY_DELAY_MS = 30_000L

        private const val MAX_CONCURRENT_PREVIEW_DOWNLOADS = 4
        private const val MAX_CONCURRENT_ORIGINAL_DOWNLOADS = 2
        private const val PREVIEW_SLOT_WAIT_MS = 2_000L

        // Opening an original is an explicit pick, so it may wait for its turn.
        private const val ORIGINAL_SLOT_WAIT_MS = 60_000L

        // Short enough that a server coming back online recovers within one picker session.
        private const val PREVIEW_RETRY_DELAY_MS = 5_000L

        // Short: a search that just needed longer than usual must not stay blank for half a minute.
        private const val SEARCH_RETRY_DELAY_MS = 5_000L

        @Volatile
        private var instance: ImmichRepository? = null

        fun get(context: Context): ImmichRepository = instance ?: synchronized(this) {
            instance ?: ImmichRepository(context).also { instance = it }
        }
    }
}
