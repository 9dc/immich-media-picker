package io.github.immichmediapicker.data

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject

class SyncStateStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    val generation: Long
        get() = preferences.getLong(KEY_GENERATION, 1L)

    val collectionEpoch: Long
        get() = preferences.getLong(KEY_COLLECTION_EPOCH, 1L)

    var lastPollMillis: Long
        get() = preferences.getLong(KEY_LAST_POLL, 0L)
        set(value) { preferences.edit { putLong(KEY_LAST_POLL, value) } }

    var syncStreamUnavailable: Boolean
        get() = preferences.getBoolean(KEY_SYNC_UNAVAILABLE, false)
        set(value) { preferences.edit { putBoolean(KEY_SYNC_UNAVAILABLE, value) } }

    var lastFallbackRefreshMillis: Long
        get() = preferences.getLong(KEY_LAST_FALLBACK_REFRESH, 0L)
        set(value) { preferences.edit { putLong(KEY_LAST_FALLBACK_REFRESH, value) } }

    var lastCollectionResetMillis: Long
        get() = preferences.getLong(KEY_LAST_COLLECTION_RESET, 0L)
        set(value) { preferences.edit { putLong(KEY_LAST_COLLECTION_RESET, value) } }

    var syncStreamRetryAtMillis: Long
        get() = preferences.getLong(KEY_SYNC_STREAM_RETRY_AT, 0L)
        set(value) { preferences.edit { putLong(KEY_SYNC_STREAM_RETRY_AT, value) } }

    /** Window start for the next change poll. Only advanced once a poll actually succeeded. */
    var deltaCheckpointMillis: Long
        get() = preferences.getLong(KEY_DELTA_CHECKPOINT, 0L)
        set(value) { preferences.edit { putLong(KEY_DELTA_CHECKPOINT, value) } }

    @Synchronized
    fun reset() {
        preferences.edit {
            clear()
            putLong(KEY_GENERATION, 1L)
            putLong(KEY_COLLECTION_EPOCH, 1L)
        }
    }

    @Synchronized
    fun record(delta: SyncDelta): Long {
        if (delta.eventCount == 0) return generation
        val next = generation + 1L
        val deletions = readDeletions()
        delta.deletedAssetIds.forEach { deletions[it] = next }
        val oldestToKeep = (next - DELETION_GENERATIONS_TO_KEEP).coerceAtLeast(0L)
        deletions.entries.removeAll { it.value < oldestToKeep }
        preferences.edit {
            putLong(KEY_GENERATION, next)
            putString(KEY_DELETIONS, JSONObject(deletions as Map<*, *>).toString())
        }
        return next
    }

    @Synchronized
    fun deletedSince(previousGeneration: Long): List<String> =
        readDeletions().filterValues { it > previousGeneration }.keys.toList()

    /**
     * Advances the generation without touching the collection id, which asks MediaProvider for an
     * incremental sync. Rows are refreshed in place instead of being dropped and rebuilt.
     */
    @Synchronized
    fun bumpGeneration(): Long {
        val next = generation + 1L
        preferences.edit { putLong(KEY_GENERATION, next) }
        return next
    }

    @Synchronized
    fun bumpCollectionEpoch(): Long {
        val next = collectionEpoch + 1L
        preferences.edit {
            putLong(KEY_COLLECTION_EPOCH, next)
            putLong(KEY_GENERATION, 1L)
            remove(KEY_DELETIONS)
        }
        return next
    }

    private fun readDeletions(): MutableMap<String, Long> {
        val raw = preferences.getString(KEY_DELETIONS, null) ?: return linkedMapOf()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return linkedMapOf()
        return linkedMapOf<String, Long>().apply {
            json.keys().forEach { id -> put(id, json.optLong(id, 0L)) }
        }
    }

    private companion object {
        const val PREFERENCES = "immich_sync_state"
        const val KEY_GENERATION = "generation"
        const val KEY_COLLECTION_EPOCH = "collection_epoch"
        const val KEY_LAST_POLL = "last_poll"
        const val KEY_SYNC_UNAVAILABLE = "sync_unavailable"
        const val KEY_LAST_FALLBACK_REFRESH = "last_fallback_refresh"
        const val KEY_LAST_COLLECTION_RESET = "last_collection_reset"
        const val KEY_SYNC_STREAM_RETRY_AT = "sync_stream_retry_at"
        const val KEY_DELTA_CHECKPOINT = "delta_checkpoint"
        const val KEY_DELETIONS = "deletions"
        const val DELETION_GENERATIONS_TO_KEEP = 8L
    }
}
