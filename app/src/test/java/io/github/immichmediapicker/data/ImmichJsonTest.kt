package io.github.immichmediapicker.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime

class ImmichJsonTest {
    @Test
    fun `parses current v3 asset response`() {
        val json = """
            {
              "assets": {
                "items": [{
                  "id": "asset-1",
                  "type": "VIDEO",
                  "originalMimeType": "video/quicktime",
                  "originalFileName": "VID_0001.MOV",
                  "fileCreatedAt": "2026-08-01T12:30:00.000Z",
                  "duration": 1250,
                  "width": 3840,
                  "height": 2160,
                  "isFavorite": true,
                  "isTrashed": false,
                  "isOffline": false,
                  "checksum": "abc=",
                  "exifInfo": {"fileSizeInByte": 987654, "orientation": "1"}
                }],
                "nextPage": null
              }
            }
        """.trimIndent()

        val page = ImmichJson.parseAssetPage(json, requestedPage = 1, requestedSize = 1)
        val asset = page.items.single()

        assertNull(page.nextPageToken)
        assertEquals("asset-1", asset.id)
        assertEquals("video/quicktime", asset.mimeType)
        assertEquals(1_250L, asset.durationMillis)
        assertEquals(987_654L, asset.sizeBytes)
        assertEquals(3_840, asset.width)
        assertEquals(Instant.parse("2026-08-01T12:30:00.000Z").toEpochMilli(), asset.dateTakenMillis)
        assertTrue(asset.isFavorite)
        assertTrue(asset.isVideo)
    }

    @Test
    fun `drops the video half of live photos`() {
        val json = """
            {
              "assets": {
                "items": [
                  {"id": "still", "type": "IMAGE", "visibility": "timeline", "livePhotoVideoId": "motion-old"},
                  {"id": "motion-new", "type": "VIDEO", "visibility": "hidden"},
                  {"id": "motion-old", "type": "VIDEO"},
                  {"id": "motion-v1", "type": "VIDEO", "isVisible": false},
                  {"id": "locked", "type": "IMAGE", "visibility": "locked"},
                  {"id": "archived", "type": "IMAGE", "visibility": "archive"}
                ]
              }
            }
        """.trimIndent()

        val page = ImmichJson.parseAssetPage(json, requestedPage = 1, requestedSize = 6)

        assertEquals(listOf("still", "archived"), page.items.map { it.id })
        assertEquals("2", page.nextPageToken)
    }

    @Test
    fun `parses v2 duration and EXIF dimensions`() {
        val json = """
            {
              "assets": {
                "items": [{
                  "id": "asset-2",
                  "type": "IMAGE",
                  "originalMimeType": "image/jpeg",
                  "originalFileName": "IMG_0002.jpg",
                  "fileCreatedAt": "2025-01-02T03:04:05.000Z",
                  "duration": "00:01:02.500000",
                  "deviceAssetId": "42",
                  "exifInfo": {
                    "fileSizeInByte": 12345,
                    "exifImageWidth": 4000,
                    "exifImageHeight": 3000,
                    "orientation": "6"
                  }
                }]
              }
            }
        """.trimIndent()

        val page = ImmichJson.parseAssetPage(json, requestedPage = 4, requestedSize = 1)
        val asset = page.items.single()

        assertEquals("5", page.nextPageToken)
        assertEquals(62_500L, asset.durationMillis)
        assertEquals(4_000, asset.width)
        assertEquals(3_000, asset.height)
        assertEquals(90, asset.orientationDegrees)
        assertEquals("42", asset.deviceAssetId)
        assertFalse(asset.isVideo)
    }

    @Test
    fun `drops trashed offline and unsupported assets`() {
        val json = """
            {"assets":{"items":[
              {"id":"trash","type":"IMAGE","isTrashed":true},
              {"id":"offline","type":"VIDEO","isOffline":true},
              {"id":"audio","type":"AUDIO"},
              {"id":"ok","type":"IMAGE","originalFileName":"ok.jpg"}
            ],"nextPage":null}}
        """.trimIndent()

        assertEquals(listOf("ok"), ImmichJson.parseAssetPage(json, 1, 100).items.map { it.id })
    }

    @Test
    fun `parses sync deletions and acknowledgements`() {
        val lines = """
            {"type":"AssetDeleteV1","data":{"assetId":"deleted-1"},"ack":"ack-1"}
            {"type":"AssetV1","data":{"id":"deleted-2","deletedAt":"2026-08-01T00:00:00Z","ack":"ack-2"}}
            {"type":"SyncCompleteV1","data":{},"ack":"ack-3"}
        """.trimIndent()

        val result = ImmichJson.parseSyncStream(lines)

        assertEquals(2, result.eventCount)
        assertEquals(setOf("deleted-1", "deleted-2"), result.deletedAssetIds)
        assertEquals(listOf("ack-1", "ack-2", "ack-3"), result.acknowledgements)
    }

    @Test
    fun `parses both user and server version response shapes`() {
        val current = ImmichJson.parseConnection(
            """{"id":"user-1","name":"Robin","email":"r@example.test"}""",
            """{"version":"3.1.0"}""",
        )
        val legacy = ImmichJson.parseConnection(
            """{"userId":"user-2","name":"Robin","userEmail":"old@example.test"}""",
            """{"major":2,"minor":7,"patch":5}""",
        )

        assertEquals("Robin (r@example.test)", current.accountName)
        assertEquals("3.1.0", current.serverVersion)
        assertEquals("user-2", legacy.accountId)
        assertEquals("2.7.5", legacy.serverVersion)
    }

    @Test
    fun `parses timestamps with positive negative and missing timezone offsets`() {
        val json = """
            {"assets":{"items":[
              {"id":"plus","type":"IMAGE","fileCreatedAt":"2026-08-01T14:30:00+02:00"},
              {"id":"minus","type":"IMAGE","fileCreatedAt":"2026-08-01T08:30:00-04:00"},
              {"id":"naive","type":"IMAGE","fileCreatedAt":"2026-08-01T12:30:00"}
            ],"nextPage":null}}
        """.trimIndent()

        val items = ImmichJson.parseAssetPage(json, 1, 10).items.associateBy { it.id }
        val expectedUtcMillis = OffsetDateTime.parse("2026-08-01T12:30:00Z").toInstant().toEpochMilli()

        assertEquals(expectedUtcMillis, items.getValue("plus").dateTakenMillis)
        assertEquals(expectedUtcMillis, items.getValue("minus").dateTakenMillis)
        assertEquals(expectedUtcMillis, items.getValue("naive").dateTakenMillis)
    }
}
