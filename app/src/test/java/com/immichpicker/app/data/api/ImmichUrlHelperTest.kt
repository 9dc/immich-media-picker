package com.immichpicker.app.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmichUrlHelperTest {

    @Test
    fun normalizesPublicAndLocalUrls() {
        assertEquals("https://photos.example.com", ImmichUrlHelper.normalizeBaseUrl("photos.example.com"))
        assertEquals("https://photos.example.com", ImmichUrlHelper.normalizeBaseUrl("https://photos.example.com/api/"))
        assertEquals("http://192.168.1.50:2283", ImmichUrlHelper.normalizeBaseUrl("192.168.1.50:2283/"))
        assertEquals("http://100.80.12.5:2283", ImmichUrlHelper.normalizeBaseUrl("100.80.12.5:2283/api"))
        assertEquals(
            "https://home.example.com/immich/api/search/smart",
            ImmichUrlHelper.apiEndpoint("https://home.example.com/immich/api/", "/search/smart")
        )
    }

    @Test
    fun parsesDurationsCorrectly() {
        assertEquals(83_450L, ImmichParsers.parseDurationMs("0:01:23.450000"))
        assertEquals(3_661_000L, ImmichParsers.parseDurationMs("1:01:01.000"))
        assertEquals(135_000L, ImmichParsers.parseDurationMs("02:15"))
        assertEquals(0L, ImmichParsers.parseDurationMs("0:00:00.00000"))
    }

    @Test
    fun parsesIsoTimestamps() {
        val ms = ImmichParsers.parseIsoTimestampMs("2026-12-22T15:22:53.000Z")
        assertTrue(ms > 1_700_000_000_000L)
        assertEquals(ms, ImmichParsers.parseIsoTimestampMs("2026-12-22T15:22:53"))
    }

    @Test
    fun infersMimeTypes() {
        assertEquals("image/heic", ImmichParsers.inferMimeType("IMG_001.HEIC", null, isVideo = false))
        assertEquals("video/quicktime", ImmichParsers.inferMimeType("clip.MOV", "application/octet-stream", isVideo = true))
        assertEquals("image/png", ImmichParsers.inferMimeType("shot.jpg", "image/png", isVideo = false))
    }
}
