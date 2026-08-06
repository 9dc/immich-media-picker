package io.github.immichmediapicker.data

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.immichmediapicker.local.LocalMediaIndex
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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
        clearRuntimeCaches(clearFiles = true)
        return credentials.load() ?: error("The encrypted Immich connection could not be read back")
    }

    fun disconnect() {
        credentials.clear()
        syncState.reset()
        remoteQueries.reset()
        clearRuntimeCaches(clearFiles = true)
    }

    fun collectionId(): String {
        val config = credentials.load() ?: return "immich-unconfigured-v1"
        val identity = "${config.serverUrl}|${config.accountId}|provider-v3|${syncState.collectionEpoch}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return "immich-$digest"
    }

    fun generation(): Long = syncState.generation

    fun accountName(): String = credentials.load()?.accountName ?: "Immich — setup required"

    fun pollChanges(force: Boolean = false): Boolean {
        val config = credentials.load() ?: return false
        synchronized(pollLock) {
            val now = System.currentTimeMillis()
            if (!force && now - syncState.lastPollMillis < SYNC_POLL_INTERVAL_MS) return false
            syncState.lastPollMillis = now
            if (syncState.syncStreamUnavailable) {
                if (force || now - syncState.lastFallbackRefreshMillis >= FALLBACK_REFRESH_INTERVAL_MS) {
                    syncState.lastFallbackRefreshMillis = now
                    syncState.bumpCollectionEpoch()
                    clearRuntimeCaches(clearFiles = false)
                    return true
                }
                return false
            }
            return try {
                val delta = api.sync(config)
                val oldGeneration = syncState.generation
                syncState.record(delta)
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
        remoteQueries.reset()
        syncState.bumpCollectionEpoch()
        syncState.lastFallbackRefreshMillis = System.currentTimeMillis()
        clearRuntimeCaches(clearFiles = false)
    }

    fun cacheStats(): CacheStats = diskCache.stats()

    fun deletedSince(generation: Long): List<String> = syncState.deletedSince(generation)

    fun queryAssets(pageSize: Int, pageToken: String?): Page<ImmichAsset> {
        val page = remoteQueries.query { api.assets(requireConfig(), pageToken, pageSize) }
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

    fun search(query: String, pageSize: Int, pageToken: String?): Page<ImmichAsset> {
        if (query.isBlank()) return Page(emptyList(), null)
        val page = remoteQueries.query { api.smartSearch(requireConfig(), query.trim(), pageToken, pageSize) }
        remember(page.items)
        return page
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
            remoteQueries.query { api.searchPeople(requireConfig(), prefix.trim()) }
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

    @Throws(FileNotFoundException::class)
    fun openOriginal(assetId: String, cancellationSignal: CancellationSignal?): ParcelFileDescriptor {
        val config = requireConfig()
        val asset = resolveAsset(assetId)
        if (asset != null) {
            localMedia.find(asset)?.let { localUri ->
                runCatching {
                    appContext.contentResolver.openFileDescriptor(localUri, "r", cancellationSignal)
                }.getOrNull()?.let { return it }
            }
        }
        val file = diskCache.getOrDownload(
            MediaDiskCache.Area.ORIGINAL,
            "original:$assetId",
            cancellationSignal,
        ) { target -> api.downloadOriginal(config, assetId, target, cancellationSignal) }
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
        val asset = resolveAsset(mediaId)
        if (asset?.isVideo == true && !thumbnailOnly) {
            return AssetFileDescriptor(
                openOriginal(mediaId, cancellationSignal),
                0,
                AssetFileDescriptor.UNKNOWN_LENGTH,
            )
        }
        val size = if (requestedSize.x <= 512 && requestedSize.y <= 512) "thumbnail" else "preview"
        val config = requireConfig()
        val file = diskCache.getOrDownload(
            MediaDiskCache.Area.PREVIEW,
            "preview:$mediaId:$size",
            cancellationSignal,
        ) { target -> api.downloadPreview(config, mediaId, size, target, cancellationSignal) }
        return file.asAssetFileDescriptor()
    }

    private fun openPersonThumbnail(
        personId: String,
        cancellationSignal: CancellationSignal?,
    ): AssetFileDescriptor {
        val config = requireConfig()
        val file = diskCache.getOrDownload(
            MediaDiskCache.Area.PREVIEW,
            "person:$personId",
            cancellationSignal,
        ) { target -> api.downloadPersonThumbnail(config, personId, target, cancellationSignal) }
        return file.asAssetFileDescriptor()
    }

    private fun File.asAssetFileDescriptor() = AssetFileDescriptor(
        ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY),
        0,
        length(),
    )

    private fun resolveAsset(assetId: String): ImmichAsset? {
        assetsById[assetId]?.let { return it }
        return runCatching { api.asset(requireConfig(), assetId) }.getOrNull()?.also { assetsById[it.id] = it }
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

    private fun enableFallback(now: Long) {
        syncState.syncStreamUnavailable = true
        syncState.lastFallbackRefreshMillis = now
        syncState.bumpCollectionEpoch()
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
        private const val FALLBACK_REFRESH_INTERVAL_MS = 15L * 60L * 1_000L
        private const val METADATA_CACHE_TTL_MS = 5L * 60L * 1_000L
        private const val REMOTE_QUERY_RETRY_DELAY_MS = 30_000L

        @Volatile
        private var instance: ImmichRepository? = null

        fun get(context: Context): ImmichRepository = instance ?: synchronized(this) {
            instance ?: ImmichRepository(context).also { instance = it }
        }
    }
}
