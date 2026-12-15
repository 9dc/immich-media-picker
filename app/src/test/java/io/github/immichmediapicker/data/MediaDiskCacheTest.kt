package io.github.immichmediapicker.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor

class MediaDiskCacheTest {
    @Test
    fun `caches downloaded files and skips redundant downloads`() {
        val tempRoot = Files.createTempDirectory("immich-cache-test").toFile()
        try {
            val cache = MediaDiskCache(
                root = File(tempRoot, "immich_media"),
                pruneExecutor = Executor(Runnable::run),
            )
            var downloads = 0

            assertNull(cache.peek(MediaDiskCache.Area.PREVIEW, "k1"))
            val first = cache.getOrDownload(MediaDiskCache.Area.PREVIEW, "k1", null) { target ->
                downloads++
                target.writeBytes(ByteArray(32) { 1 })
            }
            val second = cache.getOrDownload(MediaDiskCache.Area.PREVIEW, "k1", null) {
                downloads++
                error("should not re-download")
            }

            assertEquals(1, downloads)
            assertEquals(first, second)
            assertNotNull(cache.peek(MediaDiskCache.Area.PREVIEW, "k1"))
            assertEquals(32L, cache.stats().previews.usedBytes)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `throttles lru mtime writes on repeated cache hits`() {
        val tempRoot = Files.createTempDirectory("immich-cache-lru").toFile()
        try {
            var now = 10_000_000L
            val cache = MediaDiskCache(
                root = File(tempRoot, "immich_media"),
                pruneExecutor = Executor(Runnable::run),
                nowMillis = { now },
            )
            val file = cache.getOrDownload(MediaDiskCache.Area.PREVIEW, "k1", null) { target ->
                target.writeBytes(ByteArray(16) { 2 })
            }
            file.setLastModified(now)

            now += 60_000L
            cache.peek(MediaDiskCache.Area.PREVIEW, "k1")
            assertEquals(10_000_000L, file.lastModified())

            now += 20L * 60L * 1_000L
            cache.peek(MediaDiskCache.Area.PREVIEW, "k1")
            assertEquals(now, file.lastModified())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `prunes oldest entries first and deletes stale part files`() {
        val tempRoot = Files.createTempDirectory("immich-cache-prune").toFile()
        try {
            val now = 10_000_000L
            val cacheDir = File(tempRoot, "immich_media/previews").apply { mkdirs() }
            val oldest = File(cacheDir, "oldest").apply {
                writeBytes(ByteArray(60))
                setLastModified(now - 30_000L)
            }
            val middle = File(cacheDir, "middle").apply {
                writeBytes(ByteArray(60))
                setLastModified(now - 20_000L)
            }
            val newest = File(cacheDir, "newest").apply {
                writeBytes(ByteArray(60))
                setLastModified(now - 10_000L)
            }
            val stalePart = File(cacheDir, "orphan.1.part").apply {
                writeBytes(ByteArray(10))
                setLastModified(now - 2L * 60L * 60L * 1_000L)
            }
            val activePart = File(cacheDir, "active.2.part").apply {
                writeBytes(ByteArray(10))
                setLastModified(now - 1_000L)
            }

            val cache = MediaDiskCache(
                root = File(tempRoot, "immich_media"),
                pruneExecutor = Executor(Runnable::run),
                nowMillis = { now },
            )
            cache.prune(cacheDir, maximumBytes = 100L, keep = newest)

            assertFalse(oldest.exists())
            assertFalse(middle.exists())
            assertTrue(newest.exists())
            assertFalse(stalePart.exists())
            assertTrue(activePart.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `clear removes both media cache and legacy http cache`() {
        val tempRoot = Files.createTempDirectory("immich-cache-clear").toFile()
        try {
            val mediaRoot = File(tempRoot, "immich_media")
            val legacyHttp = File(tempRoot, "immich_http").apply {
                mkdirs()
                File(this, "stale.bin").writeBytes(ByteArray(12))
            }
            val cache = MediaDiskCache(
                root = mediaRoot,
                legacyHttpCacheDir = legacyHttp,
                pruneExecutor = Executor {},
            )
            cache.getOrDownload(MediaDiskCache.Area.ORIGINAL, "o1", null) { it.writeBytes(ByteArray(24)) }

            cache.clear()

            assertFalse(mediaRoot.exists())
            assertFalse(legacyHttp.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
