package io.github.immichmediapicker.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ImmichUrlTest {
    @Test
    fun `normalizes root and api urls`() {
        assertEquals("https://immich.example.test", ImmichUrl.normalize(" https://immich.example.test/api/ "))
        assertEquals(
            "https://immich.example.test/gallery",
            ImmichUrl.normalize("https://immich.example.test/gallery/api?ignored=yes#fragment"),
        )
    }

    @Test
    fun `builds endpoint below a reverse proxy subpath`() {
        val endpoint = ImmichUrl.endpoint(
            "https://immich.example.test/gallery/api",
            "search",
            "metadata",
        )

        assertEquals("https://immich.example.test/gallery/api/search/metadata", endpoint.toString())
    }

    @Test
    fun `encodes endpoint path segments`() {
        val endpoint = ImmichUrl.endpoint("https://immich.example.test", "people", "id with space", "thumbnail")

        assertEquals("https://immich.example.test/api/people/id%20with%20space/thumbnail", endpoint.toString())
    }

    @Test
    fun `rejects credentials embedded in url`() {
        assertThrows(IllegalArgumentException::class.java) {
            ImmichUrl.normalize("https://user:password@immich.example.test")
        }
    }
}
