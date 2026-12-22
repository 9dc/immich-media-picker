package com.immichpicker.app.data.dedup

import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import kotlin.math.abs

/**
 * Multi-layer deduplication engine that merges Immich remote assets and Android local MediaStore items
 * into a unified, duplicate-free list.
 *
 * Matching priority:
 * 1. Exact Immich `deviceAssetId` match against Android MediaStore ID (`localId.toString()` or `"name-size"`).
 * 2. Case-insensitive filename + exact file size match.
 * 3. Lazy SHA-1 Base64 checksum verification (for same-size or same-filename candidates).
 * 4. Case-insensitive filename + timestamp match (tolerates ±5s jitter and whole-hour timezone offsets).
 */
object MediaDeduplicator {

    private const val TIMESTAMP_TOLERANCE_MS = 5_000L
    private const val MAX_TIMEZONE_OFFSET_MS = 14L * 3_600_000L
    private const val ONE_HOUR_MS = 3_600_000L

    fun mergeAndDeduplicate(
        remoteItems: List<MediaItem>,
        localItems: List<MediaItem>,
        sortDescending: Boolean = true,
        localSha1Provider: ((MediaItem) -> String?)? = null
    ): List<MediaItem> {
        // First deduplicate remote items by remoteId and checksum
        val uniqueRemote = deduplicateRemoteOnly(remoteItems)
        if (localItems.isEmpty()) {
            return if (sortDescending) uniqueRemote.sortedByDescending { it.timestampMs } else uniqueRemote
        }
        if (uniqueRemote.isEmpty()) {
            return if (sortDescending) localItems.sortedByDescending { it.timestampMs } else localItems
        }

        // Index local items for fast O(1) lookup
        val localById = HashMap<String, MediaItem>(localItems.size)
        val localByNameSize = HashMap<String, MutableList<MediaItem>>(localItems.size)
        val localByName = HashMap<String, MutableList<MediaItem>>(localItems.size)
        val localBySize = HashMap<Long, MutableList<MediaItem>>(localItems.size)

        for (local in localItems) {
            local.localId?.let { localById[it.toString()] = local }
            val normName = normalizeFileName(local.displayName)
            if (normName.isNotEmpty()) {
                localByName.getOrPut(normName) { mutableListOf() }.add(local)
                if (local.sizeBytes > 0L) {
                    val key = "$normName|${local.sizeBytes}"
                    localByNameSize.getOrPut(key) { mutableListOf() }.add(local)
                }
            }
            if (local.sizeBytes > 0L) {
                localBySize.getOrPut(local.sizeBytes) { mutableListOf() }.add(local)
            }
        }

        val matchedLocalIds = HashSet<Long>()
        val sha1Cache = HashMap<Long, String?>()
        val merged = ArrayList<MediaItem>(uniqueRemote.size + localItems.size)

        fun getLocalSha1(candidate: MediaItem): String? {
            if (localSha1Provider == null) return null
            val id = candidate.localId ?: return null
            return sha1Cache.getOrPut(id) { localSha1Provider(candidate) }
        }

        for (remote in uniqueRemote) {
            val matchedLocal = findBestLocalMatch(
                remote = remote,
                localById = localById,
                localByNameSize = localByNameSize,
                localByName = localByName,
                localBySize = localBySize,
                alreadyMatchedIds = matchedLocalIds,
                getLocalSha1 = ::getLocalSha1
            )

            if (matchedLocal != null) {
                matchedLocal.localId?.let { matchedLocalIds.add(it) }
                merged.add(combine(remote, matchedLocal))
            } else {
                merged.add(remote)
            }
        }

        // Append remaining local-only items
        for (local in localItems) {
            val id = local.localId
            if (id == null || id !in matchedLocalIds) {
                merged.add(local)
            }
        }

        return if (sortDescending) {
            merged.sortedByDescending { it.timestampMs }
        } else {
            merged
        }
    }

    /**
     * Links a subset of remote items (e.g., from an Album, Person, or Search) against known local items
     * so matched items show as SYNCED and pick instantaneously from device storage, without appending
     * unrelated local items.
     */
    fun attachLocalCopies(
        remoteItems: List<MediaItem>,
        localItems: List<MediaItem>,
        localSha1Provider: ((MediaItem) -> String?)? = null
    ): List<MediaItem> {
        val uniqueRemote = deduplicateRemoteOnly(remoteItems)
        if (localItems.isEmpty() || uniqueRemote.isEmpty()) return uniqueRemote

        val localById = HashMap<String, MediaItem>(localItems.size)
        val localByNameSize = HashMap<String, MutableList<MediaItem>>(localItems.size)
        val localByName = HashMap<String, MutableList<MediaItem>>(localItems.size)
        val localBySize = HashMap<Long, MutableList<MediaItem>>(localItems.size)

        for (local in localItems) {
            local.localId?.let { localById[it.toString()] = local }
            val normName = normalizeFileName(local.displayName)
            if (normName.isNotEmpty()) {
                localByName.getOrPut(normName) { mutableListOf() }.add(local)
                if (local.sizeBytes > 0L) {
                    localByNameSize.getOrPut("$normName|${local.sizeBytes}") { mutableListOf() }.add(local)
                }
            }
            if (local.sizeBytes > 0L) {
                localBySize.getOrPut(local.sizeBytes) { mutableListOf() }.add(local)
            }
        }

        val usedLocalIds = HashSet<Long>()
        val sha1Cache = HashMap<Long, String?>()

        fun getLocalSha1(candidate: MediaItem): String? {
            if (localSha1Provider == null) return null
            val id = candidate.localId ?: return null
            return sha1Cache.getOrPut(id) { localSha1Provider(candidate) }
        }

        return uniqueRemote.map { remote ->
            val match = findBestLocalMatch(
                remote = remote,
                localById = localById,
                localByNameSize = localByNameSize,
                localByName = localByName,
                localBySize = localBySize,
                alreadyMatchedIds = usedLocalIds,
                getLocalSha1 = ::getLocalSha1
            )
            if (match != null) {
                match.localId?.let { usedLocalIds.add(it) }
                combine(remote, match)
            } else {
                remote
            }
        }
    }

    private fun deduplicateRemoteOnly(items: List<MediaItem>): List<MediaItem> {
        val seenIds = HashSet<String>(items.size)
        val seenChecksums = HashSet<String>(items.size)
        val result = ArrayList<MediaItem>(items.size)
        for (item in items) {
            val rid = item.remoteId ?: item.id
            if (!seenIds.add(rid)) continue
            val cs = item.checksum?.takeIf { it.isNotBlank() }
            if (cs != null && !seenChecksums.add(cs)) continue
            result.add(item)
        }
        return result
    }

    private fun findBestLocalMatch(
        remote: MediaItem,
        localById: Map<String, MediaItem>,
        localByNameSize: Map<String, List<MediaItem>>,
        localByName: Map<String, List<MediaItem>>,
        localBySize: Map<Long, List<MediaItem>>,
        alreadyMatchedIds: Set<Long>,
        getLocalSha1: (MediaItem) -> String?
    ): MediaItem? {
        fun isAvailable(candidate: MediaItem): Boolean {
            val id = candidate.localId ?: return true
            return id !in alreadyMatchedIds && candidate.type == remote.type
        }

        // Layer 1: Exact deviceAssetId -> MediaStore._ID
        val deviceAssetId = remote.deviceAssetId?.trim()
        if (!deviceAssetId.isNullOrEmpty()) {
            localById[deviceAssetId]?.takeIf(::isAvailable)?.let { return it }
            // Also check "<filename>-<size>" format used by immich-cli / web uploader
            val dashIdx = deviceAssetId.lastIndexOf('-')
            if (dashIdx > 0) {
                val parsedName = normalizeFileName(deviceAssetId.substring(0, dashIdx))
                val parsedSize = deviceAssetId.substring(dashIdx + 1).toLongOrNull()
                if (parsedSize != null && parsedSize > 0L) {
                    localByNameSize["$parsedName|$parsedSize"]
                        ?.firstOrNull(::isAvailable)
                        ?.let { return it }
                }
            }
        }

        val normName = normalizeFileName(remote.displayName)
        val remoteChecksum = remote.checksum?.takeIf { it.isNotBlank() }

        // Layer 2: Exact filename + exact size
        if (normName.isNotEmpty() && remote.sizeBytes > 0L) {
            val exactCandidates = localByNameSize["$normName|${remote.sizeBytes}"]
                ?.filter(::isAvailable)
                .orEmpty()
            if (exactCandidates.size == 1) {
                return exactCandidates.first()
            } else if (exactCandidates.size > 1) {
                if (remoteChecksum != null) {
                    exactCandidates.firstOrNull { getLocalSha1(it) == remoteChecksum }?.let { return it }
                }
                return exactCandidates.minByOrNull { abs(it.timestampMs - remote.timestampMs) }
            }
        }

        // Layer 3: Same filename + SHA-1 or close timestamp (handles missing EXIF size or timezone shifts)
        if (normName.isNotEmpty()) {
            val nameCandidates = localByName[normName]?.filter(::isAvailable).orEmpty()
            if (nameCandidates.isNotEmpty()) {
                // If sizes are both known and differ significantly, verify via SHA-1 only
                val compatible = nameCandidates.filter { candidate ->
                    remote.sizeBytes <= 0L || candidate.sizeBytes <= 0L || candidate.sizeBytes == remote.sizeBytes
                }
                if (remoteChecksum != null) {
                    compatible.firstOrNull { getLocalSha1(it) == remoteChecksum }?.let { return it }
                }
                compatible.firstOrNull { candidate ->
                    timestampsMatch(remote.timestampMs, candidate.timestampMs)
                }?.let { return it }
            }
        }

        // Layer 4: Renamed file with identical exact byte size + cryptographic SHA-1 match
        if (remoteChecksum != null && remote.sizeBytes > 0L) {
            val sizeCandidates = localBySize[remote.sizeBytes]?.filter(::isAvailable).orEmpty()
            // Cap SHA-1 probes to small candidate sets to stay snappy
            if (sizeCandidates.size in 1..4) {
                sizeCandidates.firstOrNull { getLocalSha1(it) == remoteChecksum }?.let { return it }
            }
        }

        return null
    }

    internal fun timestampsMatch(tsA: Long, tsB: Long): Boolean {
        if (tsA <= 0L || tsB <= 0L) return false
        val diff = abs(tsA - tsB)
        if (diff <= TIMESTAMP_TOLERANCE_MS) return true
        // Allow whole-hour timezone offset differences (common between MediaStore local time and Immich UTC)
        if (diff <= MAX_TIMEZONE_OFFSET_MS) {
            val remainder = diff % ONE_HOUR_MS
            if (remainder <= TIMESTAMP_TOLERANCE_MS || (ONE_HOUR_MS - remainder) <= TIMESTAMP_TOLERANCE_MS) {
                return true
            }
        }
        return false
    }

    internal fun normalizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        return base.lowercase()
    }

    private fun combine(remote: MediaItem, local: MediaItem): MediaItem {
        return remote.copy(
            id = remote.id,
            localId = local.localId,
            localUri = local.localUri,
            source = MediaSource.SYNCED,
            displayName = remote.displayName.ifBlank { local.displayName },
            mimeType = local.mimeType.ifBlank { remote.mimeType },
            timestampMs = if (remote.timestampMs > 0L) remote.timestampMs else local.timestampMs,
            sizeBytes = if (local.sizeBytes > 0L) local.sizeBytes else remote.sizeBytes,
            durationMs = if (local.durationMs > 0L) local.durationMs else remote.durationMs,
            width = if (local.width > 0) local.width else remote.width,
            height = if (local.height > 0) local.height else remote.height,
            isFavorite = remote.isFavorite || local.isFavorite,
            localBucketId = local.localBucketId,
            localBucketName = local.localBucketName
        )
    }
}
