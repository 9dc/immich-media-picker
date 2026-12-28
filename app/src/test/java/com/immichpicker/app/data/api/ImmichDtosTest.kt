package com.immichpicker.app.data.api

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmichDtosTest {

    private val json = Json { encodeDefaults = false }

    @Test
    fun searchRequestsAlwaysSendWithExif() {
        val metadata = json.encodeToString(SearchMetadataRequestDto(withExif = true))
        val smart = json.encodeToString(SearchSmartRequestDto(query = "beach", withExif = true))

        assertTrue(metadata, metadata.contains("\"withExif\":true"))
        assertTrue(smart, smart.contains("\"withExif\":true"))
    }
}
