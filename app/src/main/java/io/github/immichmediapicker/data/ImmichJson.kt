package io.github.immichmediapicker.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlin.math.roundToLong

object ImmichJson {
    fun parseConnection(userJson: String, versionJson: String): ConnectionInfo {
        val user = JSONObject(userJson)
        val version = JSONObject(versionJson)
        val id = user.optString("id").ifBlank {
            user.optString("userId").ifBlank { "unknown" }
        }
        val name = user.optString("name")
        val email = user.optString("email").ifBlank { user.optString("userEmail") }
        val accountName = when {
            name.isNotBlank() && email.isNotBlank() -> "$name ($email)"
            email.isNotBlank() -> email
            name.isNotBlank() -> name
            else -> "Immich"
        }
        val versionText = version.optString("version").ifBlank {
            listOf(version.optInt("major", -1), version.optInt("minor", -1), version.optInt("patch", -1))
                .takeIf { it.none { part -> part < 0 } }
                ?.joinToString(".")
                ?: "unknown"
        }
        return ConnectionInfo(id, accountName, versionText)
    }

    fun parseAssetPage(json: String, requestedPage: Int, requestedSize: Int): Page<ImmichAsset> {
        val root = JSONObject(json)
        val assets = root.optJSONObject("assets") ?: root
        val array = assets.optJSONArray("items") ?: JSONArray()
        // The motion part of a live photo is a separate asset. Newer servers mark it hidden, older
        // ones only reveal it through the still's livePhotoVideoId, so drop those ids as well.
        val livePhotoVideoIds = buildSet {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.nullableString("livePhotoVideoId")?.let(::add)
            }
        }
        val items = buildList {
            for (index in 0 until array.length()) {
                parseAsset(array.optJSONObject(index))
                    ?.takeUnless { it.id in livePhotoVideoIds }
                    ?.let(::add)
            }
        }
        val explicitNext = if (assets.has("nextPage") && !assets.isNull("nextPage")) {
            assets.optString("nextPage").ifBlank { null }
        } else {
            null
        }
        // Count what the server sent, not what survived filtering, or a page that happened to
        // contain hidden assets would look like the last one.
        val next = explicitNext ?: if (!assets.has("nextPage") && array.length() >= requestedSize) {
            (requestedPage + 1).toString()
        } else {
            null
        }
        return Page(items, next)
    }

    /**
     * Ids only, without the filtering [parseAsset] applies. Trash queries exist precisely to report
     * assets that are trashed, which [parseAsset] drops on purpose.
     */
    fun parseAssetIdPage(json: String, requestedPage: Int, requestedSize: Int): Page<String> {
        val root = JSONObject(json)
        val assets = root.optJSONObject("assets") ?: root
        val array = assets.optJSONArray("items") ?: JSONArray()
        val items = buildList {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.optString("id")?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val explicitNext = if (assets.has("nextPage") && !assets.isNull("nextPage")) {
            assets.optString("nextPage").ifBlank { null }
        } else {
            null
        }
        val next = explicitNext ?: if (!assets.has("nextPage") && items.size >= requestedSize) {
            (requestedPage + 1).toString()
        } else {
            null
        }
        return Page(items, next)
    }

    fun parseAsset(json: String): ImmichAsset? = parseAsset(JSONObject(json))

    fun parseAlbums(json: String): List<ImmichAlbum> {
        val array = JSONArray(json)
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.optJSONObject(index) ?: continue
                val count = value.optInt("assetCount", 0)
                if (count <= 0) continue
                add(
                    ImmichAlbum(
                        id = value.optString("id"),
                        name = value.optString("albumName").ifBlank { "Untitled album" },
                        assetCount = count,
                        coverAssetId = value.nullableString("albumThumbnailAssetId"),
                        updatedAtMillis = parseInstant(value.optString("updatedAt")),
                    ),
                )
            }
        }.sortedByDescending { it.updatedAtMillis }
    }

    fun parsePeople(json: String): List<ImmichPerson> {
        val trimmed = json.trimStart()
        val array = if (trimmed.startsWith("[")) {
            JSONArray(json)
        } else {
            JSONObject(json).optJSONArray("people") ?: JSONArray()
        }
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.optJSONObject(index) ?: continue
                val id = value.optString("id")
                val name = value.optString("name").trim()
                if (id.isNotBlank() && name.isNotBlank() && !value.optBoolean("isHidden", false)) {
                    add(ImmichPerson(id, name))
                }
            }
        }.sortedBy { it.name.lowercase() }
    }

    fun parseSyncStream(jsonLines: String): SyncDelta {
        val deleted = linkedSetOf<String>()
        val acknowledgements = mutableListOf<String>()
        var events = 0
        jsonLines.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val event = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
            val type = event.optString("type")
            if (type != "SyncCompleteV1" && type != "SyncAckV1") events++
            val data = event.optJSONObject("data")
            if (type == "AssetDeleteV1" || type == "PartnerAssetDeleteV1") {
                data?.nullableString("assetId")?.let(deleted::add)
            } else if (type.startsWith("Asset") || type.startsWith("PartnerAsset")) {
                if (data?.nullableString("deletedAt") != null) {
                    data.nullableString("id")?.let(deleted::add)
                }
            }
            event.nullableString("ack")?.let(acknowledgements::add)
            data?.nullableString("ack")?.let(acknowledgements::add)
        }
        return SyncDelta(events, deleted, acknowledgements.distinct())
    }

    fun parseError(json: String, fallback: String): String {
        val parsed = runCatching { JSONObject(json) }.getOrNull() ?: return fallback
        val message = parsed.opt("message")
        val text = when (message) {
            is JSONArray -> buildList {
                for (index in 0 until message.length()) add(message.optString(index))
            }.joinToString("; ")
            is String -> message
            else -> parsed.optString("error", fallback)
        }
        return text.take(300).ifBlank { fallback }
    }

    private fun parseAsset(value: JSONObject?): ImmichAsset? {
        value ?: return null
        val id = value.optString("id")
        if (id.isBlank() || value.optBoolean("isTrashed", false) || value.optBoolean("isOffline", false)) {
            return null
        }
        // "hidden" is the video half of a live photo, "locked" is Immich's locked folder.
        val visibility = value.nullableString("visibility")
        if (visibility == "hidden" || visibility == "locked" || !value.optBoolean("isVisible", true)) {
            return null
        }
        val type = value.optString("type", "IMAGE")
        if (type != "IMAGE" && type != "VIDEO") return null
        val exif = value.optJSONObject("exifInfo")
        val mime = value.nullableString("originalMimeType") ?: when (type) {
            "VIDEO" -> "video/mp4"
            else -> "image/jpeg"
        }
        val rootWidth = value.optLong("width", 0L).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val rootHeight = value.optLong("height", 0L).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val width = rootWidth.takeIf { it > 0 }
            ?: exif?.optLong("exifImageWidth", 0L)?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()
            ?: 0
        val height = rootHeight.takeIf { it > 0 }
            ?: exif?.optLong("exifImageHeight", 0L)?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt()
            ?: 0
        val created = sequenceOf("fileCreatedAt", "localDateTime", "createdAt")
            .map(value::optString)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return ImmichAsset(
            id = id,
            mimeType = mime,
            dateTakenMillis = parseInstant(created),
            width = width,
            height = height,
            sizeBytes = (exif?.optLong("fileSizeInByte", 0L) ?: 0L).coerceAtLeast(1L),
            durationMillis = parseDuration(value.opt("duration")),
            isFavorite = value.optBoolean("isFavorite", false),
            orientationDegrees = parseOrientation(exif?.optString("orientation").orEmpty()),
            originalFileName = value.nullableString("originalFileName"),
            deviceAssetId = value.nullableString("deviceAssetId"),
        )
    }

    internal fun parseDuration(raw: Any?): Long {
        return when (raw) {
            null, JSONObject.NULL -> 0L
            is Number -> raw.toDouble().roundToLong().coerceAtLeast(0L)
            is String -> {
                val value = raw.trim()
                when {
                    value.isBlank() -> 0L
                    !value.contains(':') -> value.toDoubleOrNull()?.roundToLong()?.coerceAtLeast(0L) ?: 0L
                    else -> {
                        var seconds = 0.0
                        value.split(':').forEach { part ->
                            seconds = seconds * 60 + (part.toDoubleOrNull() ?: 0.0)
                        }
                        (seconds * 1_000).roundToLong().coerceAtLeast(0L)
                    }
                }
            }
            else -> 0L
        }
    }

    private fun parseOrientation(raw: String): Int {
        val numeric = raw.trim().toIntOrNull() ?: return when {
            raw.contains("90", ignoreCase = true) -> 90
            raw.contains("180", ignoreCase = true) -> 180
            raw.contains("270", ignoreCase = true) -> 270
            else -> 0
        }
        return when (numeric) {
            3 -> 180
            6 -> 90
            8 -> 270
            90, 180, 270 -> numeric
            else -> 0
        }
    }

    private fun parseInstant(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        return try {
            OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            runCatching { LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC).toEpochMilli() }
                .getOrDefault(0L)
        }
    }

    private fun JSONObject.nullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }
}
