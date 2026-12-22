package com.immichpicker.app.data.api

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

object ImmichUrlHelper {
    /**
     * Normalizes user-entered Immich server URLs into a clean origin + optional subpath
     * without trailing slashes or duplicate `/api`.
     *
     * Examples:
     * - "photos.example.com" -> "https://photos.example.com"
     * - "http://192.168.1.50:2283/" -> "http://192.168.1.50:2283"
     * - "https://example.com/immich/api/" -> "https://example.com/immich"
     */
    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            val isLocalHost = trimmed.startsWith("localhost", ignoreCase = true) ||
                trimmed.startsWith("127.") ||
                trimmed.startsWith("10.") ||
                trimmed.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(trimmed) ||
                Regex("^100\\.(6[4-9]|[7-9][0-9]|1[0-1][0-9]|12[0-7])\\.").containsMatchIn(trimmed)
            if (isLocalHost) "http://$trimmed" else "https://$trimmed"
        }
        var cleaned = withScheme.trimEnd('/')
        if (cleaned.endsWith("/api", ignoreCase = true)) {
            cleaned = cleaned.dropLast(4).trimEnd('/')
        }
        return cleaned
    }

    fun apiEndpoint(baseUrl: String, path: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return "$normalized/api$cleanPath"
    }

    fun assetThumbnailUrl(baseUrl: String, assetId: String, size: String = "thumbnail"): String =
        apiEndpoint(baseUrl, "/assets/$assetId/thumbnail?size=$size")

    fun assetOriginalUrl(baseUrl: String, assetId: String): String =
        apiEndpoint(baseUrl, "/assets/$assetId/original")

    fun personThumbnailUrl(baseUrl: String, personId: String): String =
        apiEndpoint(baseUrl, "/people/$personId/thumbnail")
}

object ImmichParsers {
    /**
     * Parses Immich ISO-8601 timestamps (with Z, offset, or local datetime) to epoch millis.
     */
    fun parseIsoTimestampMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return try {
            Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: Exception) {
                try {
                    LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC).toEpochMilli()
                } catch (_: Exception) {
                    0L
                }
            }
        }
    }

    /**
     * Parses Immich video duration strings like "0:01:23.450000" or "00:12.5" to milliseconds.
     */
    fun parseDurationMs(raw: String?): Long {
        if (raw.isNullOrBlank() || raw == "0:00:00.00000") return 0L
        val parts = raw.trim().split(":")
        return try {
            when (parts.size) {
                3 -> {
                    val hours = parts[0].toLong()
                    val minutes = parts[1].toLong()
                    val seconds = parts[2].toDouble()
                    ((hours * 3600 + minutes * 60) * 1000L) + (seconds * 1000.0).toLong()
                }
                2 -> {
                    val minutes = parts[0].toLong()
                    val seconds = parts[1].toDouble()
                    (minutes * 60 * 1000L) + (seconds * 1000.0).toLong()
                }
                1 -> (parts[0].toDouble() * 1000.0).toLong()
                else -> 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun inferMimeType(fileName: String, rawMime: String?, isVideo: Boolean): String {
        if (!rawMime.isNullOrBlank() && rawMime != "application/octet-stream") {
            return rawMime
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "dng" -> "image/x-adobe-dng"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            else -> if (isVideo) "video/mp4" else "image/jpeg"
        }
    }
}
