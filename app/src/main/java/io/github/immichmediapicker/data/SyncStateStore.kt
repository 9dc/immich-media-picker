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
    fun markSyncStreamRecovered() {
        preferences.edit {
            putBoolean(KEY_SYNC_UNAVAILABLE, false)
            putLong(KEY_SYNC_STREAM_RETRY_AT, 0L)
        }
    }

    @Synchronized
    fun reset() {
        preferences.edit {
            clear()
            putLong(KEY_GENERATION, 1L)
            putLong(KEY_COLLECTION_EPOCH, 1L)
        }
    }

    /**
     * Records a detected change as a new generation. [observedThroughMillis] is the moment up to
     * which the change check looked, and becomes the new generation's baseline: everything changed
     * after it belongs to a later generation. See [generationBaseline].
     */
    @Synchronized
    fun record(delta: SyncDelta, observedThroughMillis: Long, nextCheckpointMillis: Long? = null): Long {
        if (delta.eventCount == 0) {
            if (nextCheckpointMillis != null) {
                preferences.edit { putLong(KEY_DELTA_CHECKPOINT, nextCheckpointMillis) }
            }
            return generation
        }
        val next = generation + 1L
        val deletions = readDeletions()
        delta.deletedAssetIds.forEach { deletions[it] = next }
        val oldestToKeep = (next - DELETION_GENERATIONS_TO_KEEP).coerceAtLeast(0L)
        deletions.entries.removeAll { it.value < oldestToKeep }
        val baselines = readBaselines()
        baselines[next] = observedThroughMillis
        val oldestBaselineToKeep = next - BASELINE_GENERATIONS_TO_KEEP
        baselines.keys.removeAll { it < oldestBaselineToKeep }
        preferences.edit {
            putLong(KEY_GENERATION, next)
            putString(KEY_DELETIONS, JSONObject(deletions as Map<*, *>).toString())
            putString(KEY_BASELINES, baselinesJson(baselines))
            if (nextCheckpointMillis != null) {
                putLong(KEY_DELTA_CHECKPOINT, nextCheckpointMillis)
            }
        }
        return next
    }

    /**
     * The time up to which [generation] already reflects every change, or null if unknown. An
     * incremental sync from that generation only needs the assets updated after this moment.
     */
    @Synchronized
    fun generationBaseline(generation: Long): Long? = readBaselines()[generation]

    @Synchronized
    fun deletedSince(previousGeneration: Long): List<String> =
        readDeletions().filterValues { it > previousGeneration }.keys.toList()

    @Synchronized
    fun enableFallback(nowMillis: Long, retryAtMillis: Long): Long {
        val next = collectionEpoch + 1L
        preferences.edit {
            putBoolean(KEY_SYNC_UNAVAILABLE, true)
            putLong(KEY_SYNC_STREAM_RETRY_AT, retryAtMillis)
            putLong(KEY_LAST_COLLECTION_RESET, nowMillis)
            putLong(KEY_DELTA_CHECKPOINT, nowMillis)
            putLong(KEY_COLLECTION_EPOCH, next)
            putLong(KEY_GENERATION, 1L)
            remove(KEY_DELETIONS)
            putString(KEY_BASELINES, baselinesJson(mapOf(1L to nowMillis)))
        }
        return next
    }

    @Synchronized
    fun resetCollection(nowMillis: Long): Long {
        val next = collectionEpoch + 1L
        preferences.edit {
            putLong(KEY_LAST_COLLECTION_RESET, nowMillis)
            putLong(KEY_DELTA_CHECKPOINT, nowMillis)
            putLong(KEY_COLLECTION_EPOCH, next)
            putLong(KEY_GENERATION, 1L)
            remove(KEY_DELETIONS)
            // The rebuild that follows reads the whole library after this moment.
            putString(KEY_BASELINES, baselinesJson(mapOf(1L to nowMillis)))
        }
        return next
    }

    private fun readBaselines(): MutableMap<Long, Long> {
        val raw = preferences.getString(KEY_BASELINES, null) ?: return linkedMapOf()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return linkedMapOf()
        return linkedMapOf<Long, Long>().apply {
            json.keys().forEach { key ->
                val generation = key.toLongOrNull() ?: return@forEach
                val millis = json.optLong(key, -1L)
                if (millis >= 0L) put(generation, millis)
            }
        }
    }

    private fun baselinesJson(baselines: Map<Long, Long>): String =
        JSONObject().apply { baselines.forEach { (generation, millis) -> put(generation.toString(), millis) } }
            .toString()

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
        const val KEY_LAST_COLLECTION_RESET = "last_collection_reset"
        const val KEY_SYNC_STREAM_RETRY_AT = "sync_stream_retry_at"
        const val KEY_DELTA_CHECKPOINT = "delta_checkpoint"
        const val KEY_DELETIONS = "deletions"
        const val KEY_BASELINES = "generation_baselines"
        const val DELETION_GENERATIONS_TO_KEEP = 8L

        // Older baselines only turn an incremental sync into a full re-read, never a reset.
        const val BASELINE_GENERATIONS_TO_KEEP = 64L
    }
}
