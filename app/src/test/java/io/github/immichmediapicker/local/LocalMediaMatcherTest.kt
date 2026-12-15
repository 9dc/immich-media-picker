package io.github.immichmediapicker.local

import io.github.immichmediapicker.data.ImmichAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalMediaMatcherTest {
    @Test
    fun `matches by deviceAssetId only when corroborated by name or size`() {
        val local = LocalMediaIndex.LocalItem(
            id = 42L,
            isVideo = false,
            normalizedName = "img_0042.jpg",
            sizeBytes = 500_000L,
            dateTakenMillis = 1_000_000L,
            mimeFamily = "image",
        )
        val snapshot = LocalMediaIndex.Snapshot.from(0L, listOf(local))

        val matching = asset(
            originalFileName = "IMG_0042.JPG",
            sizeBytes = 1L,
            deviceAssetId = "42",
        )
        val differentDevice = asset(
            originalFileName = "OTHER.JPG",
            sizeBytes = 999_999L,
            deviceAssetId = "42",
        )

        assertEquals(42L, snapshot.match(matching)?.id)
        assertNull(snapshot.match(differentDevice))
    }

    @Test
    fun `matches by exact filename and size and disambiguates duplicates by date`() {
        val first = LocalMediaIndex.LocalItem(
            id = 1L,
            isVideo = false,
            normalizedName = "photo.jpg",
            sizeBytes = 123_456L,
            dateTakenMillis = 10_000L,
            mimeFamily = "image",
        )
        val second = LocalMediaIndex.LocalItem(
            id = 2L,
            isVideo = false,
            normalizedName = "photo.jpg",
            sizeBytes = 123_456L,
            dateTakenMillis = 50_000L,
            mimeFamily = "image",
        )
        val snapshot = LocalMediaIndex.Snapshot.from(0L, listOf(first, second))

        val query = asset(
            originalFileName = "PHOTO.jpg",
            sizeBytes = 123_456L,
            dateTakenMillis = 51_500L,
        )

        assertEquals(2L, snapshot.match(query)?.id)
    }

    @Test
    fun `falls back to filename mime family and date tolerance when size is missing`() {
        val localVideo = LocalMediaIndex.LocalItem(
            id = 7L,
            isVideo = true,
            normalizedName = "clip.mp4",
            sizeBytes = 9_000_000L,
            dateTakenMillis = 100_000L,
            mimeFamily = "video",
        )
        val snapshot = LocalMediaIndex.Snapshot.from(0L, listOf(localVideo))

        val matchingVideo = asset(
            mimeType = "video/mp4",
            originalFileName = "CLIP.MP4",
            sizeBytes = 1L,
            dateTakenMillis = 101_000L,
        )
        val wrongMime = asset(
            mimeType = "image/jpeg",
            originalFileName = "CLIP.MP4",
            sizeBytes = 1L,
            dateTakenMillis = 101_000L,
        )

        assertEquals(7L, snapshot.match(matchingVideo)?.id)
        assertNull(snapshot.match(wrongMime))
    }

    private fun asset(
        id: String = "asset-1",
        mimeType: String = "image/jpeg",
        dateTakenMillis: Long = 0L,
        sizeBytes: Long = 1L,
        originalFileName: String? = null,
        deviceAssetId: String? = null,
    ) = ImmichAsset(
        id = id,
        mimeType = mimeType,
        dateTakenMillis = dateTakenMillis,
        width = 0,
        height = 0,
        sizeBytes = sizeBytes,
        durationMillis = 0L,
        isFavorite = false,
        orientationDegrees = 0,
        originalFileName = originalFileName,
        deviceAssetId = deviceAssetId,
    )
}
