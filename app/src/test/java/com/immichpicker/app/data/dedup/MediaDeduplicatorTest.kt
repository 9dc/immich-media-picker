package com.immichpicker.app.data.dedup

import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDeduplicatorTest {

    private fun remote(
        id: String,
        name: String = "IMG_001.jpg",
        ts: Long = 1_700_000_000_000L,
        size: Long = 2_000_000L,
        deviceAssetId: String? = null,
        checksum: String? = null,
        isFavorite: Boolean = false,
        type: MediaType = MediaType.IMAGE
    ) = MediaItem(
        id = "remote:$id",
        remoteId = id,
        displayName = name,
        mimeType = if (type == MediaType.VIDEO) "video/mp4" else "image/jpeg",
        type = type,
        source = MediaSource.REMOTE,
        timestampMs = ts,
        sizeBytes = size,
        deviceAssetId = deviceAssetId,
        checksum = checksum,
        isFavorite = isFavorite,
        thumbnailUrl = "https://immich.test/api/assets/$id/thumbnail"
    )

    private fun local(
        localId: Long,
        name: String = "IMG_001.jpg",
        ts: Long = 1_700_000_000_000L,
        size: Long = 2_000_000L,
        isFavorite: Boolean = false,
        type: MediaType = MediaType.IMAGE
    ) = MediaItem(
        id = "local:$localId",
        localId = localId,
        displayName = name,
        mimeType = if (type == MediaType.VIDEO) "video/mp4" else "image/jpeg",
        type = type,
        source = MediaSource.LOCAL,
        timestampMs = ts,
        sizeBytes = size,
        isFavorite = isFavorite,
        localBucketName = "Camera"
    )

    @Test
    fun deduplicatesByDeviceAssetId() {
        val r = remote(id = "r1", name = "IMG_20261222.jpg", deviceAssetId = "10042", isFavorite = true)
        val l = local(localId = 10042L, name = "IMG_20261222.jpg", isFavorite = false)
        val localOnly = local(localId = 10043L, name = "Screenshot_1.png", ts = 1_700_000_100_000L)

        val merged = MediaDeduplicator.mergeAndDeduplicate(listOf(r), listOf(l, localOnly))

        assertEquals(2, merged.size)
        // Sorted descending by timestamp: localOnly first, then synced item
        assertEquals("local:10043", merged[0].id)
        assertEquals(MediaSource.LOCAL, merged[0].source)

        val synced = merged[1]
        assertEquals("remote:r1", synced.id)
        assertEquals(MediaSource.SYNCED, synced.source)
        assertEquals(10042L, synced.localId)
        assertTrue(synced.isFavorite)
        assertEquals("Camera", synced.localBucketName)
    }

    @Test
    fun deduplicatesByFilenameAndSizeCaseInsensitive() {
        val r = remote(id = "r1", name = "IMG_9999.HEIC", size = 4_567_890L)
        val l = local(localId = 55L, name = "img_9999.heic", size = 4_567_890L, isFavorite = true)

        val merged = MediaDeduplicator.mergeAndDeduplicate(listOf(r), listOf(l))

        assertEquals(1, merged.size)
        assertEquals(MediaSource.SYNCED, merged[0].source)
        assertTrue(merged[0].isFavorite)
    }

    @Test
    fun deduplicatesRenamedFileByExactSizeAndSha1Checksum() {
        val r = remote(id = "r1", name = "Vacation_Beach.jpg", size = 3_333_333L, checksum = "abc123SHA1==")
        val l = local(localId = 77L, name = "IMG20261222120000.jpg", size = 3_333_333L)

        val merged = MediaDeduplicator.mergeAndDeduplicate(
            remoteItems = listOf(r),
            localItems = listOf(l),
            localSha1Provider = { candidate ->
                if (candidate.localId == 77L) "abc123SHA1==" else null
            }
        )

        assertEquals(1, merged.size)
        assertEquals(MediaSource.SYNCED, merged[0].source)
        assertEquals(77L, merged[0].localId)
    }

    @Test
    fun deduplicatesWithWholeHourTimezoneOffsetWhenExifSizeMissing() {
        val utcTs = 1_700_000_000_000L
        val plusTwoHours = utcTs + 2L * 3_600_000L + 1_500L
        val r = remote(id = "r1", name = "PXL_100.jpg", ts = utcTs, size = 0L)
        val l = local(localId = 88L, name = "PXL_100.jpg", ts = plusTwoHours, size = 1_500_000L)

        val merged = MediaDeduplicator.mergeAndDeduplicate(listOf(r), listOf(l))

        assertEquals(1, merged.size)
        assertEquals(MediaSource.SYNCED, merged[0].source)
    }

    @Test
    fun doesNotMergeDifferentFilesWithSameNameAndDifferentSizes() {
        val r = remote(id = "r1", name = "image.jpg", size = 1_000_000L, ts = 1_700_000_000_000L)
        val l = local(localId = 99L, name = "image.jpg", size = 2_500_000L, ts = 1_700_000_000_000L)

        val merged = MediaDeduplicator.mergeAndDeduplicate(listOf(r), listOf(l))

        assertEquals(2, merged.size)
    }

    @Test
    fun suppressesDuplicateRemoteAssetsByChecksum() {
        val r1 = remote(id = "r1", name = "a.jpg", checksum = "SAME_HASH")
        val r2 = remote(id = "r2", name = "a_copy.jpg", checksum = "SAME_HASH")

        val merged = MediaDeduplicator.mergeAndDeduplicate(listOf(r1, r2), emptyList())

        assertEquals(1, merged.size)
        assertEquals("remote:r1", merged[0].id)
    }

    @Test
    fun attachLocalCopiesOnlyEnrichesMatchingRemoteItems() {
        val r1 = remote(id = "r1", name = "AlbumPic.jpg", deviceAssetId = "10")
        val r2 = remote(id = "r2", name = "CloudOnly.jpg")
        val l1 = local(localId = 10L, name = "AlbumPic.jpg")
        val unrelated = local(localId = 11L, name = "UnrelatedScreenshot.png")

        val linked = MediaDeduplicator.attachLocalCopies(listOf(r1, r2), listOf(l1, unrelated))

        assertEquals(2, linked.size)
        assertEquals(MediaSource.SYNCED, linked[0].source)
        assertEquals(10L, linked[0].localId)
        assertEquals(MediaSource.REMOTE, linked[1].source)
        assertEquals(null, linked[1].localId)
    }
}
