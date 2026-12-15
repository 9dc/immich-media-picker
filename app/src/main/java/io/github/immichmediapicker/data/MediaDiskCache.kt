package io.github.immichmediapicker.data

import android.content.Context
import android.os.CancellationSignal
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MediaDiskCache internal constructor(
    private val root: File,
    private val legacyHttpCacheDir: File? = null,
    private val pruneExecutor: Executor = PRUNE_EXECUTOR,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        root = File(context.applicationContext.cacheDir, "immich_media"),
        legacyHttpCacheDir = File(context.applicationContext.cacheDir, "immich_http"),
    )

    private val locks = Array(LOCK_STRIPE_COUNT) { Any() }
    private val bytesSincePrune = ConcurrentHashMap<Area, AtomicLong>()
    private val pruning = ConcurrentHashMap<Area, AtomicBoolean>()

    init {
        if (legacyHttpCacheDir?.exists() == true) {
            pruneExecutor.execute { legacyHttpCacheDir.deleteRecursively() }
        }
    }

    /**
     * Returns an already cached file without touching the network. Callers use this before
     * acquiring a download slot so that cache hits never queue behind a slow server.
     */
    fun peek(area: Area, key: String): File? =
        File(File(root, area.directory), key.sha256()).takeIf { it.isUsable() }?.touchForLru()

    fun getOrDownload(
        area: Area,
        key: String,
        cancellationSignal: CancellationSignal?,
        download: (File) -> Unit,
    ): File {
        val directory = File(root, area.directory).apply { mkdirs() }
        val target = File(directory, key.sha256())
        if (target.isUsable()) return target.touchForLru()
        synchronized(lockFor(area, key)) {
            if (target.isUsable()) return target.touchForLru()
            cancellationSignal?.throwIfCanceled()
            val temporary = File(directory, "${target.name}.${System.nanoTime()}.part")
            if (temporary.exists()) temporary.delete()
            try {
                download(temporary)
                check(temporary.isUsable()) { "Immich returned an empty media file" }
                if (!temporary.renameTo(target)) {
                    temporary.copyTo(target, overwrite = true)
                    temporary.delete()
                }
                schedulePruneIfDue(area, directory, target)
                return target
            } catch (error: Throwable) {
                temporary.delete()
                throw error
            }
        }
    }

    fun clear() {
        root.deleteRecursively()
        legacyHttpCacheDir?.deleteRecursively()
        bytesSincePrune.values.forEach { it.set(0L) }
    }

    fun stats(): CacheStats = CacheStats(
        previews = areaStats(Area.PREVIEW),
        originals = areaStats(Area.ORIGINAL),
    )

    private fun areaStats(area: Area): CacheAreaStats {
        val usedBytes = File(root, area.directory)
            .listFiles()
            ?.asSequence()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.sumOf { file -> runCatching { file.length() }.getOrDefault(0L) }
            ?: 0L
        return CacheAreaStats(usedBytes = usedBytes, maximumBytes = area.maximumBytes)
    }

    /**
     * Scanning the whole cache directory costs one stat per file, which is far too expensive to
     * repeat for every thumbnail on a binder thread. Amortise it over many downloads and run it
     * asynchronously so downloads never stall waiting for eviction.
     */
    private fun schedulePruneIfDue(area: Area, directory: File, keep: File) {
        val counter = bytesSincePrune.getOrPut(area) { AtomicLong() }
        val written = counter.addAndGet(keep.length())
        if (written < area.maximumBytes / PRUNE_INTERVAL_DIVISOR) return
        val guard = pruning.getOrPut(area) { AtomicBoolean() }
        if (!guard.compareAndSet(false, true)) return
        counter.set(0L)
        try {
            pruneExecutor.execute {
                try {
                    prune(directory, area.maximumBytes, keep)
                } finally {
                    guard.set(false)
                }
            }
        } catch (error: Throwable) {
            guard.set(false)
            throw error
        }
    }

    internal fun prune(directory: File, maximumBytes: Long, keep: File?) {
        val listing = directory.listFiles() ?: return
        val now = nowMillis()
        val entries = ArrayList<CachedEntry>(listing.size)
        var total = 0L
        for (file in listing) {
            if (!file.isFile) continue
            val lastModified = file.lastModified()
            if (file.name.endsWith(".part")) {
                if (now - lastModified >= ORPHAN_PART_MAX_AGE_MS) {
                    file.delete()
                }
                continue
            }
            val length = file.length()
            total += length
            entries.add(CachedEntry(file, length, lastModified))
        }
        if (total <= maximumBytes) return
        entries.sortBy(CachedEntry::lastModified)
        for (entry in entries) {
            if (total <= maximumBytes) return
            if (entry.file != keep && entry.file.delete()) {
                total -= entry.length
            }
        }
    }

    private fun lockFor(area: Area, key: String): Any =
        locks[(31 * area.ordinal + key.hashCode()) and (LOCK_STRIPE_COUNT - 1)]

    private fun File.isUsable() = isFile && length() > 0L

    private fun File.touchForLru(): File = apply {
        val now = nowMillis()
        if (now - lastModified() >= LRU_TOUCH_INTERVAL_MS) {
            setLastModified(now)
        }
    }

    private fun String.sha256(): String = HEX.formatHex(
        MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8)),
    )

    private data class CachedEntry(
        val file: File,
        val length: Long,
        val lastModified: Long,
    )

    enum class Area(val directory: String, val maximumBytes: Long) {
        PREVIEW("previews", 256L * 1024L * 1024L),
        ORIGINAL("originals", 2L * 1024L * 1024L * 1024L),
    }

    private companion object {
        const val PRUNE_INTERVAL_DIVISOR = 16L
        const val LOCK_STRIPE_COUNT = 64
        const val LRU_TOUCH_INTERVAL_MS = 15L * 60L * 1_000L
        const val ORPHAN_PART_MAX_AGE_MS = 60L * 60L * 1_000L
        val HEX: HexFormat = HexFormat.of()
        val PRUNE_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "immich-cache-prune").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}

data class CacheStats(
    val previews: CacheAreaStats,
    val originals: CacheAreaStats,
)

data class CacheAreaStats(
    val usedBytes: Long,
    val maximumBytes: Long,
)
