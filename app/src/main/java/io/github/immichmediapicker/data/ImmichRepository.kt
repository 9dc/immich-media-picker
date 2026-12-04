package io.github.immichmediapicker.data

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import io.github.immichmediapicker.local.LocalMediaIndex
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class ImmichRepository private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val credentials = CredentialStore(appContext)
    private val syncState = SyncStateStore(appContext)
    private val api = ImmichApi(appContext)
    private val diskCache = MediaDiskCache(appContext)
    private val localMedia = LocalMediaIndex(appContext)
    private val assetsById = ConcurrentHashMap<String, ImmichAsset>()
    private val pollLock = Any()
    private val cacheLock = Any()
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
        remoteQueries.reset()
        previewQueries.reset()
        searchQueries.reset()
        suggestionQueries.reset()
        clearRuntimeCaches(clearFiles = true)
        return credentials.load() ?: error("The encrypted Immich connection could not be read back")
    }

    fun disconnect() {
        credentials.clear()
        syncState.reset()
        remoteQueries.reset()
        previewQueries.reset()
        searchQueries.reset()
        suggestionQueries.reset()
        clearRuntimeCaches(clearFiles = true)
    }

    fun collectionId(): String {
        val account = credentials.account() ?: return "immich-unconfigured-v1"
        val identity = "${account.serverUrl}|${account.accountId}|provider-v3|${syncState.collectionEpoch}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return "immich-$digest"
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

    /**
     * Purpose: poll changes within the provider job's cancellable execution window.
     * Invocation: ProviderWorkService; existing callers may omit cancellation.
     * Contract: cancellation reaches every HTTP branch and is not converted into sync fallback.
     * Verification: stop during stream, acknowledgments, or fallback paging; checkpoints must not
     * advance from an incomplete fallback page set.
     */
    fun pollChanges(force: Boolean = false, cancellationSignal: CancellationSignal? = null): Boolean {
        val config = credentials.load() ?: return false
        synchronized(pollLock) {
            cancellationSignal?.throwIfCanceled()
            val now = System.currentTimeMillis()
            if (!force && now - syncState.lastPollMillis < SYNC_POLL_INTERVAL_MS) return false
            syncState.lastPollMillis = now
            if (syncState.syncStreamUnavailable && !syncStreamRecovered(config, now, cancellationSignal)) {
                return refreshWithoutSyncStream(config, now, force, cancellationSignal)
            }
            return try {
                val delta = api.sync(config, cancellationSignal)
                cancellationSignal?.throwIfCanceled()
                val oldGeneration = syncState.generation
                syncState.record(delta, observedThroughMillis = now)
                if (delta.acknowledgements.isNotEmpty()) {
                    try {
                        api.acknowledge(config, delta.acknowledgements, cancellationSignal)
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
                cancellationSignal?.throwIfCanceled()
                Log.w(TAG, "Immich sync check failed: ${error.javaClass.simpleName}")
                false
            } catch (error: RuntimeException) {
                cancellationSignal?.throwIfCanceled()
                Log.w(TAG, "Immich sync check failed: ${error.javaClass.simpleName}")
                false
            }
        }
    }

    fun forceFullRefresh() {
        remoteQueries.reset()
        previewQueries.reset()
        searchQueries.reset()
        suggestionQueries.reset()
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
    fun queryAssets(pageSize: Int, pageToken: String?, sinceGeneration: Long? = null): Page<ImmichAsset> {
        val updatedAfter = sinceGeneration
            ?.let(syncState::generationBaseline)
            ?.let { (it - CLOCK_SKEW_MARGIN_MS).coerceAtLeast(0L) }
        val page = remoteQueries.query {
            api.assets(requireConfig(), pageToken, pageSize, updatedAfterMillis = updatedAfter)
        }
        remember(page.items)
        return page
    }

    fun queryAlbumAssets(albumId: String, pageSize: Int, pageToken: String?): Page<ImmichAsset> {
        val page = remoteQueries.query { api.assets(requireConfig(), pageToken, pageSize, albumId = albumId) }
        remember(page.items)
        return page
    }

    fun queryPersonAssets(personId: String, pageSize: Int, pageToken: String?): Page<ImmichAsset> {
        val page = remoteQueries.query { api.assets(requireConfig(), pageToken, pageSize, personId = personId) }
        remember(page.items)
        return page
    }

    /**
     * Smart search ranks by relevance, but the picker re-sorts whatever it receives by date taken,
     * so that ranking never survives to the grid. A long tail of weak matches therefore does not
     * appear at the bottom, it gets scattered through the results. Returning only the strongest
     * matches is what keeps them out, and paging would defeat the cap, so there is no next page.
     */
    fun search(query: String): Page<ImmichAsset> {
        if (query.isBlank()) return Page(emptyList(), null)
        val page = searchQueries.query {
            api.smartSearch(requireConfig(), query.trim(), null, SEARCH_RESULT_LIMIT)
        }
        val items = page.items.take(SEARCH_RESULT_LIMIT)
        remember(items)
        return Page(items, null)
    }

    fun albums(): List<ImmichAlbum> = cached(albumCache) ?: synchronized(cacheLock) {
        cached(albumCache) ?: remoteQueries.query { api.albums(requireConfig()) }.also {
            albumCache = Timed(System.currentTimeMillis(), it)
        }
    }

    fun people(): List<ImmichPerson> = cached(peopleCache) ?: synchronized(cacheLock) {
        cached(peopleCache) ?: remoteQueries.query { api.people(requireConfig()) }.also {
            peopleCache = Timed(System.currentTimeMillis(), it)
        }
    }

    fun searchPeople(prefix: String): List<ImmichPerson> {
        if (prefix.isBlank()) return people()
        return try {
            suggestionQueries.query { api.searchPeople(requireConfig(), prefix.trim()) }
        } catch (error: ImmichApiException) {
            if (error.statusCode == 404) {
                people().filter { it.name.contains(prefix, ignoreCase = true) }
            } else {
                throw error
            }
        }
    }

    fun localUri(asset: ImmichAsset): Uri? = localMedia.find(asset)

    fun invalidateLocalMedia() = localMedia.invalidate()

    fun warmLocalMediaIndex() = localMedia.warm()

    /**
     * Purpose: expose job-owned index execution separately from requesting a warmup.
     * Invocation: ProviderWorkService's index worker.
     * Contract: pass through its cancellation signal; warm() remains the only scheduling entry.
     * Verification: stop the index job while reading a cursor and confirm no candidate is published.
     */
    internal fun rebuildLocalMediaIndex(cancellationSignal: CancellationSignal) = localMedia.rebuild(cancellationSignal)

    @Throws(FileNotFoundException::class)
    fun openOriginal(assetId: String, cancellationSignal: CancellationSignal?): ParcelFileDescriptor {
        val config = requireConfig()
        val key = "original:$assetId"
        diskCache.peek(MediaDiskCache.Area.ORIGINAL, key)?.let {
            return ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val asset = resolveAsset(assetId)
        if (asset != null) {
            localMedia.find(asset)?.let { localUri ->
                runCatching {
                    appContext.contentResolver.openFileDescriptor(localUri, "r", cancellationSignal)
                }.getOrNull()?.let { return it }
            }
        }
        val file = withSlot(originalSlots, ORIGINAL_SLOT_WAIT_MS, "original") {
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
        if (!thumbnailOnly && resolveAsset(mediaId)?.isVideo == true) {
            return AssetFileDescriptor(
                openOriginal(mediaId, cancellationSignal),
                0,
                AssetFileDescriptor.UNKNOWN_LENGTH,
            )
        }
        val size = if (requestedSize.x <= 512 && requestedSize.y <= 512) "thumbnail" else "preview"
        return downloadPreview("preview:$mediaId:$size", cancellationSignal) { config, target ->
            api.downloadPreview(config, mediaId, size, target, cancellationSignal)
        }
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
        val file = withSlot(previewSlots, PREVIEW_SLOT_WAIT_MS, "preview") {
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
    private fun <T> withSlot(slots: Semaphore, waitMillis: Long, label: String, block: () -> T): T {
        if (!slots.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
            throw FileNotFoundException("Immich $label download skipped: too many downloads in flight")
        }
        return try {
            block()
        } finally {
            slots.release()
        }
    }

    private fun File.asAssetFileDescriptor() = AssetFileDescriptor(
        ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY),
        0,
        length(),
    )

    private fun resolveAsset(assetId: String): ImmichAsset? {
        assetsById[assetId]?.let { return it }
        return runCatching { remoteQueries.query { api.asset(requireConfig(), assetId) } }
            .getOrNull()
            ?.also { assetsById[it.id] = it }
    }

    private fun remember(assets: List<ImmichAsset>) {
        assets.forEach { assetsById[it.id] = it }
    }

    private fun requireConfig(): ImmichConfig = credentials.load()
        ?: throw IllegalStateException("Connect an Immich server in the app first")

    private fun isReachabilityFailure(error: Exception): Boolean = when (error) {
        is IOException -> true
        is ImmichApiException -> error.statusCode == 408 || error.statusCode == 429 || error.statusCode >= 500
        else -> false
    }

    private fun <T> cached(value: Timed<T>?): T? = value
        ?.takeIf { System.currentTimeMillis() - it.createdAtMillis < METADATA_CACHE_TTL_MS }
        ?.value

    /**
     * Without the sync stream there is no delta and no deletion feed, so the library can only be
     * re-read periodically. Changing the collection id is the only way to drop assets deleted on the
     * server, but it makes MediaProvider throw its cache away and rebuild from scratch, which
     * empties the Immich tab while it runs. Do that rarely, and refresh in place in between.
     */
    /**
     * A single transient 404 or 403 — a server mid-upgrade, a proxy hiccup — used to strand the app
     * in periodic-refresh mode until the connection was set up again. Probe the stream now and then
     * so a recovered server is picked up on its own.
     *
     * The probe deliberately discards the delta it fetches: nothing is acknowledged, so Immich
     * replays the same events on the next call through the normal path.
     * Purpose: recover sync support without outliving the current job.
     * Invocation: pollChanges when the stream is marked unavailable.
     * Contract: job cancellation must escape instead of installing another fallback retry time.
     * Verification: cancel a recovery probe before it updates the stored mode.
     */
    private fun syncStreamRecovered(
        config: ImmichConfig,
        now: Long,
        cancellationSignal: CancellationSignal?,
    ): Boolean {
        if (now < syncState.syncStreamRetryAtMillis) return false
        return try {
            api.sync(config, cancellationSignal)
            cancellationSignal?.throwIfCanceled()
            syncState.syncStreamUnavailable = false
            syncState.syncStreamRetryAtMillis = 0L
            Log.i(TAG, "Immich sync stream is reachable again, resuming delta sync")
            true
        } catch (error: Exception) {
            cancellationSignal?.throwIfCanceled()
            // Staying in fallback must not bump the collection epoch: a key that permanently lacks
            // the sync permission would otherwise trigger a full rebuild on every retry.
            syncState.syncStreamRetryAtMillis = now + SYNC_STREAM_RETRY_INTERVAL_MS
            false
        }
    }

    /**
     * Purpose: poll changes for restricted keys within the current job's execution window.
     * Invocation: pollChanges after a failed stream recovery probe.
     * Contract: cancellation preserves the checkpoint; only a completed bounded poll advances it.
     * Verification: stop between changed and trashed queries, then retry from the same checkpoint.
     */
    private fun refreshWithoutSyncStream(
        config: ImmichConfig,
        now: Long,
        force: Boolean,
        cancellationSignal: CancellationSignal?,
    ): Boolean {
        cancellationSignal?.throwIfCanceled()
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
        val delta = try {
            pollDelta(config, since, cancellationSignal)
        } catch (error: Exception) {
            cancellationSignal?.throwIfCanceled()
            // Leave the checkpoint alone so the next poll still covers this window.
            Log.w(TAG, "Immich change poll failed: ${error.javaClass.simpleName}")
            return false
        }
        // `now` was captured before the queries ran, so the next window overlaps slightly rather
        // than skipping anything changed while they were in flight.
        cancellationSignal?.throwIfCanceled()
        syncState.deltaCheckpointMillis = now
        syncState.lastFallbackRefreshMillis = now
        if (delta.eventCount == 0) return false
        syncState.record(delta, observedThroughMillis = now)
        clearRuntimeCaches(clearFiles = false)
        return true
    }

    /**
     * Reconstructs what the sync stream would have reported, using the two filters that do work
     * with API-key auth. A trashed-asset page count beyond [MAX_DELTA_PAGES] is reported as a bulk
     * change so the caller falls back to rebuilding rather than paging through it here.
     * Purpose: collect the bounded fallback delta with cancellable HTTP calls.
     * Invocation: refreshWithoutSyncStream on the job worker.
     * Contract: every page shares the job signal; an interrupted page set cannot be committed.
     * Verification: cancel during a trashed-assets page and check checkpoint preservation.
     */
    private fun pollDelta(config: ImmichConfig, since: Long, cancellationSignal: CancellationSignal?): SyncDelta {
        val changed = api.assetsChangedSince(config, since, DELTA_PAGE_SIZE, cancellationSignal)
        val trashed = linkedSetOf<String>()
        var pageToken: String? = null
        var page = 0
        while (page < MAX_DELTA_PAGES) {
            cancellationSignal?.throwIfCanceled()
            val result = api.assetIdsTrashedSince(config, since, DELTA_PAGE_SIZE, pageToken, cancellationSignal)
            trashed += result.items
            pageToken = result.nextPageToken ?: break
            page++
        }
        return SyncDelta(
            eventCount = changed.items.size + trashed.size,
            deletedAssetIds = trashed,
            acknowledgements = emptyList(),
        )
    }

    private fun enableFallback(now: Long) {
        syncState.syncStreamUnavailable = true
        syncState.syncStreamRetryAtMillis = now + SYNC_STREAM_RETRY_INTERVAL_MS
        resetCollection(now)
    }

    private fun resetCollection(now: Long) {
        syncState.lastFallbackRefreshMillis = now
        syncState.lastCollectionResetMillis = now
        syncState.deltaCheckpointMillis = now
        syncState.bumpCollectionEpoch(now)
        clearRuntimeCaches(clearFiles = false)
    }

    private fun clearRuntimeCaches(clearFiles: Boolean) {
        assetsById.clear()
        albumCache = null
        peopleCache = null
        if (clearFiles) diskCache.clear()
    }

    private data class Timed<T>(val createdAtMillis: Long, val value: T)

    companion object {
        const val PERSON_MEDIA_PREFIX = "person:"
        private const val TAG = "ImmichRepository"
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

        private const val DELTA_PAGE_SIZE = 500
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
