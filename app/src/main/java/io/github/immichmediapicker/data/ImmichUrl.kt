package io.github.immichmediapicker.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object ImmichUrl {
    fun normalize(input: String): String {
        val parsed = input.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Enter a valid http:// or https:// URL")
        require(parsed.scheme == "http" || parsed.scheme == "https") {
            "Only HTTP and HTTPS server URLs are supported"
        }
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
            "Do not put credentials in the server URL"
        }
        val segments = parsed.pathSegments
            .filter { it.isNotBlank() }
            .let { values -> if (values.lastOrNull().equals("api", ignoreCase = true)) values.dropLast(1) else values }
        val builder = parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
        segments.forEach(builder::addPathSegment)
        return builder.build()
            .toString()
            .trimEnd('/')
    }

    fun endpoint(serverUrl: String, vararg pathSegments: String): HttpUrl {
        val base = "${normalize(serverUrl)}/api/".toHttpUrlOrNull()
            ?: error("Invalid normalized Immich URL")
        return endpoint(base, *pathSegments)
    }

    fun endpoint(apiBaseUrl: HttpUrl, vararg pathSegments: String): HttpUrl {
        if (pathSegments.isEmpty()) return apiBaseUrl
        return apiBaseUrl.newBuilder().apply {
            pathSegments.forEach(::addPathSegment)
        }.build()
    }
}
