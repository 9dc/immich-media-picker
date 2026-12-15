package io.github.immichmediapicker.local

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import io.github.immichmediapicker.data.ImmichAsset
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class LocalMediaIndex(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val warmScheduled = AtomicBoolean(false)
    private val stale = AtomicBoolean(false)
    private val warmExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "immich-local-media-index").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    private var snapshot: Snapshot? = null

    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            invalidate()
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            invalidate()
        }
    }

    init {
        appContext.contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            mediaObserver,
        )
        appContext.contentResolver.registerContentObserver(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            true,
            mediaObserver,
        )
    }

    fun hasFullAccess(): Boolean = hasImagePermission() && hasVideoPermission()

    fun hasAnyMediaPermission(): Boolean = hasImagePermission() || hasVideoPermission()

    /**
     * Marks the index stale while keeping the previous snapshot available for ongoing cursor reads,
     * then refreshes in the background so taking a photo never blanks local-first matching.
     */
    fun invalidate() {
        stale.set(true)
        if (snapshot != null) warm()
    }

    /** Drops the snapshot immediately; used when media permissions themselves change. */
    fun reset() {
        stale.set(false)
        snapshot = null
    }

    fun warm() {
        if (!hasAnyMediaPermission() || !warmScheduled.compareAndSet(false, true)) return
        warmExecutor.execute {
            try {
                rebuildIfNeeded()
            } finally {
                warmScheduled.set(false)
            }
        }
    }

    /**
     * Captures the current snapshot and permissions once per cursor page so per-row lookups never
     * repeat permission checks hundreds of times.
     */
    fun matcher(): Matcher {
        val current = readySnapshot()
        if (current == null) {
            warm()
            return Matcher(null, canReadImages = false, canReadVideos = false)
        }
        return Matcher(
            snapshot = current,
            canReadImages = hasImagePermission(),
            canReadVideos = hasVideoPermission(),
        )
    }

    fun find(asset: ImmichAsset): Uri? = matcher().find(asset)

    private fun hasImagePermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED

    private fun hasVideoPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED

    private fun rebuildIfNeeded(): Snapshot {
        val now = System.currentTimeMillis()
        val isStale = stale.getAndSet(false)
        if (!isStale) {
            snapshot?.takeIf { now - it.createdAtMillis < CACHE_TTL_MS }?.let { return it }
        }
        synchronized(lock) {
            if (!isStale) {
                snapshot?.takeIf { now - it.createdAtMillis < CACHE_TTL_MS }?.let { return it }
            }
            return buildSnapshot(now).also { snapshot = it }
        }
    }

    private fun readySnapshot(): Snapshot? {
        val current = snapshot ?: return null
        if (stale.get() || System.currentTimeMillis() - current.createdAtMillis >= CACHE_TTL_MS) {
            warm()
        }
        return current
    }

    private fun buildSnapshot(createdAtMillis: Long): Snapshot {
        val items = mutableListOf<LocalItem>()
        if (hasImagePermission()) {
            queryCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, items)
        }
        if (hasVideoPermission()) {
            queryCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, items)
        }
        return Snapshot.from(createdAtMillis, items)
    }

    private fun queryCollection(
        collection: Uri,
        isVideo: Boolean,
        destination: MutableList<LocalItem>,
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        try {
            appContext.contentResolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.IS_PENDING}=0",
                null,
                null,
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
                val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    val size = cursor.getLong(sizeColumn)
                    if (size <= 0L) continue
                    val id = cursor.getLong(idColumn)
                    val mimeType = cursor.getString(mimeColumn).orEmpty()
                    destination += LocalItem(
                        id = id,
                        isVideo = isVideo,
                        normalizedName = name.lowercase(Locale.ROOT),
                        sizeBytes = size,
                        dateTakenMillis = cursor.getLong(dateColumn),
                        mimeFamily = mimeType.substringBefore('/'),
                    )
                }
            }
        } catch (_: SecurityException) {
            // The user may switch from full to selected-photo access while the provider is alive.
        }
    }

    class Matcher internal constructor(
        private val snapshot: Snapshot?,
        private val canReadImages: Boolean,
        private val canReadVideos: Boolean,
    ) {
        fun find(asset: ImmichAsset): Uri? {
            val index = snapshot ?: return null
            if (asset.isVideo) {
                if (!canReadVideos) return null
            } else {
                if (!canReadImages) return null
            }
            val match = index.match(asset) ?: return null
            val collection = if (match.isVideo) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            return ContentUris.withAppendedId(collection, match.id)
        }
    }

    internal data class ExactKey(val normalizedName: String, val size: Long)

    internal data class LocalItem(
        val id: Long,
        val isVideo: Boolean,
        val normalizedName: String,
        val sizeBytes: Long,
        val dateTakenMillis: Long,
        val mimeFamily: String,
    )

    internal data class Snapshot(
        val createdAtMillis: Long,
        val exact: Map<ExactKey, List<LocalItem>>,
        val byName: Map<String, List<LocalItem>>,
        val byMediaStoreId: Map<Long, LocalItem>,
    ) {
        fun match(asset: ImmichAsset): LocalItem? {
            val normalizedName = asset.originalFileName?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.lowercase(Locale.ROOT)
            // Assets the Immich app uploaded from this phone carry the MediaStore row id they came
            // from, which beats guessing from name and size. Ids are only unique per device, so a
            // corroborating name or size keeps another phone's upload from matching by coincidence.
            asset.deviceAssetId?.toLongOrNull()
                ?.let { byMediaStoreId[it] }
                ?.takeIf { it.corroborates(asset, normalizedName) }
                ?.let { return it }
            if (normalizedName == null) return null
            if (asset.sizeBytes > 1L) {
                val exactMatches = exact[ExactKey(normalizedName, asset.sizeBytes)].orEmpty()
                if (exactMatches.size == 1) return exactMatches[0]
                selectByDate(exactMatches, asset.dateTakenMillis)?.let { return it }
            }
            val assetMimeFamily = asset.mimeType.substringBefore('/')
            val sameName = byName[normalizedName].orEmpty()
                .filter { it.mimeFamily == assetMimeFamily }
            return selectByDate(sameName, asset.dateTakenMillis)
        }

        private fun LocalItem.corroborates(asset: ImmichAsset, normalizedFileName: String?): Boolean {
            if (normalizedFileName != null && normalizedName == normalizedFileName) return true
            return asset.sizeBytes > 1L && sizeBytes == asset.sizeBytes
        }

        private fun selectByDate(candidates: List<LocalItem>, dateTakenMillis: Long): LocalItem? {
            if (dateTakenMillis <= 0L || candidates.isEmpty()) return null
            var match: LocalItem? = null
            for (candidate in candidates) {
                if (candidate.dateTakenMillis > 0L && abs(candidate.dateTakenMillis - dateTakenMillis) <= DATE_TOLERANCE_MS) {
                    if (match != null) return null
                    match = candidate
                }
            }
            return match
        }

        companion object {
            fun from(createdAtMillis: Long, items: List<LocalItem>): Snapshot = Snapshot(
                createdAtMillis = createdAtMillis,
                exact = items.groupBy { ExactKey(it.normalizedName, it.sizeBytes) },
                byName = items.groupBy { it.normalizedName },
                byMediaStoreId = items.associateBy { it.id },
            )
        }
    }

    private companion object {
        const val CACHE_TTL_MS = 30L * 60L * 1_000L
        const val DATE_TOLERANCE_MS = 2_000L
    }
}
