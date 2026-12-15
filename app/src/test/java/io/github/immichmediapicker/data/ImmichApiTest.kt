package io.github.immichmediapicker.data

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ImmichApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: ImmichApi
    private lateinit var config: ImmichConfig

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = ImmichApi()
        config = ImmichConfig(
            serverUrl = server.url("/").toString().trimEnd('/'),
            apiKey = "secret-key-123",
            accountId = "user-1",
            accountName = "Robin",
            serverVersion = "3.0.0",
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `probe authenticates against version and users endpoints`() {
        server.enqueue(MockResponse().setBody("""{"version":"3.2.1"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"u1","name":"Robin","email":"r@example.test"}"""))

        val (url, info) = api.probe(server.url("/api/").toString(), "  secret-key-123  ")

        assertEquals(config.serverUrl, url)
        assertEquals("u1", info.accountId)
        assertEquals("Robin (r@example.test)", info.accountName)
        assertEquals("3.2.1", info.serverVersion)

        val versionReq = server.takeRequest()
        assertEquals("/api/server/version", versionReq.path)
        assertEquals("secret-key-123", versionReq.getHeader("x-api-key"))
        assertTrue(versionReq.getHeader("User-Agent").orEmpty().startsWith("ImmichMediaPicker/"))

        val userReq = server.takeRequest()
        assertEquals("/api/users/me", userReq.path)
        assertEquals("secret-key-123", userReq.getHeader("x-api-key"))
    }

    @Test
    fun `albums issues a single GET request and parses sorted albums`() {
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"id":"a1","albumName":"Old","assetCount":5,"albumThumbnailAssetId":"c1","updatedAt":"2026-01-01T00:00:00Z"},
                  {"id":"a2","albumName":"New","assetCount":12,"albumThumbnailAssetId":"c2","updatedAt":"2026-08-01T00:00:00+02:00"},
                  {"id":"empty","albumName":"Empty","assetCount":0,"albumThumbnailAssetId":"c3","updatedAt":"2026-09-01T00:00:00Z"}
                ]
                """.trimIndent(),
            ),
        )

        val albums = api.albums(config)

        assertEquals(1, server.requestCount)
        assertEquals("/api/albums", server.takeRequest().path)
        assertEquals(listOf("a2", "a1"), albums.map { it.id })
    }

    @Test
    fun `smartSearch sends query and parses results`() {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "assets": {
                    "items": [
                      {"id":"s1","type":"IMAGE","originalMimeType":"image/jpeg","fileCreatedAt":"2026-08-01T10:00:00+02:00"}
                    ],
                    "nextPage": null
                  }
                }
                """.trimIndent(),
            ),
        )

        val page = api.smartSearch(config, query = "hund", pageToken = null, pageSize = 50)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/search/smart", req.path)
        assertEquals("secret-key-123", req.getHeader("x-api-key"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"query\":\"hund\""))
        assertTrue(body.contains("\"size\":50"))
        assertEquals(listOf("s1"), page.items.map { it.id })
    }

    @Test
    fun `assetsChangedSince extracts server Date header`() {
        server.enqueue(
            MockResponse()
                .addHeader("Date", "Sat, 01 Aug 2026 12:00:00 GMT")
                .setBody("""{"assets":{"items":[{"id":"n1","type":"IMAGE"}],"nextPage":null}}"""),
        )

        val probe = api.assetsChangedSince(config, sinceMillis = 1_700_000_000_000L, pageSize = 20)

        assertEquals(listOf("n1"), probe.page.items.map { it.id })
        assertNotNull(probe.serverTimeMillis)
        assertEquals(1_785_585_600_000L, probe.serverTimeMillis)
    }

    @Test
    fun `download endpoints stream bytes to destination file`() {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(okio.Buffer().write(payload)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(byteArrayOf(1, 2, 3, 4))))

        val tempDir = Files.createTempDirectory("immich-api-dl").toFile()
        try {
            val previewFile = File(tempDir, "preview.bin")
            val playbackFile = File(tempDir, "playback.mp4")

            api.downloadPreview(config, "asset-9", "thumbnail", previewFile, null)
            api.downloadVideoPlayback(config, "asset-9", playbackFile, null)

            assertArrayEquals(payload, previewFile.readBytes())
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), playbackFile.readBytes())

            assertEquals("/api/assets/asset-9/thumbnail?size=thumbnail", server.takeRequest().path)
            assertEquals("/api/assets/asset-9/video/playback", server.takeRequest().path)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `strips api key when redirected to another origin`() {
        val otherServer = MockWebServer()
        otherServer.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", otherServer.url("/leaked").toString()),
            )
            otherServer.enqueue(MockResponse().setBody("[]"))

            val albums = api.albums(config)

            assertEquals(emptyList<ImmichAlbum>(), albums)
            assertEquals("secret-key-123", server.takeRequest().getHeader("x-api-key"))
            assertNull(otherServer.takeRequest().getHeader("x-api-key"))
        } finally {
            otherServer.shutdown()
        }
    }
}
