package com.syncplay.android.files

import android.content.Context
import android.net.Uri
import androidx.core.content.edit

/**
 * Remembers where each video was left off.
 *
 * Backed by [android.content.SharedPreferences] rather than a database: this is a small
 * bounded map of primitives read once per file open, and a database would be scaffolding
 * around a hash map.
 *
 * Two deliberate refusals to resume, because both make the feature feel broken rather
 * than helpful: a position inside the opening [MIN_RESUME_SECONDS] is not worth restoring,
 * and one within [NEAR_END_SECONDS] of the end means the video was finished, so the next
 * open should start from the beginning.
 */
class ResumeStore(context: Context) {

    private val prefs = context.getSharedPreferences("resume_positions", Context.MODE_PRIVATE)

    /** Stored position in seconds, or null when there is nothing worth resuming. */
    fun positionFor(uri: Uri): Double? {
        val raw = prefs.getString(key(uri), null) ?: return null
        val entry = Entry.parse(raw) ?: return null
        return entry.position
    }

    /**
     * Record progress. Safe to call often — it writes only when the position has moved
     * enough to matter, so the 250 ms playback ticker can drive it directly.
     */
    fun save(uri: Uri, positionSeconds: Double, durationSeconds: Double) {
        if (durationSeconds <= 0 || positionSeconds.isNaN()) return

        // Finished, or as good as: drop the entry so it starts clean next time.
        if (positionSeconds >= durationSeconds - NEAR_END_SECONDS ||
            positionSeconds < MIN_RESUME_SECONDS
        ) {
            if (prefs.contains(key(uri))) prefs.edit { remove(key(uri)) }
            return
        }

        val existing = prefs.getString(key(uri), null)?.let { Entry.parse(it) }
        if (existing != null && kotlin.math.abs(existing.position - positionSeconds) < WRITE_EPSILON) {
            return
        }

        prefs.edit {
            putString(key(uri), Entry(positionSeconds, durationSeconds, now()).serialize())
        }
        pruneIfNeeded()
    }

    fun forget(uri: Uri) {
        prefs.edit { remove(key(uri)) }
    }

    /**
     * Keep the store bounded. Entries are dropped oldest-first, which for a media player
     * is the same as least-recently-watched.
     */
    private fun pruneIfNeeded() {
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val oldestFirst = all.entries
            .mapNotNull { e ->
                val entry = (e.value as? String)?.let { Entry.parse(it) } ?: return@mapNotNull null
                e.key to entry.updatedAt
            }
            .sortedBy { it.second }
        val excess = all.size - MAX_ENTRIES
        prefs.edit {
            oldestFirst.take(excess).forEach { remove(it.first) }
        }
    }

    private fun key(uri: Uri) = "pos:" + uri.toString()

    private fun now() = System.currentTimeMillis()

    private data class Entry(val position: Double, val duration: Double, val updatedAt: Long) {
        fun serialize() = "$position|$duration|$updatedAt"

        companion object {
            fun parse(raw: String): Entry? {
                val parts = raw.split('|')
                if (parts.size != 3) return null
                val position = parts[0].toDoubleOrNull() ?: return null
                val duration = parts[1].toDoubleOrNull() ?: return null
                val updatedAt = parts[2].toLongOrNull() ?: return null
                return Entry(position, duration, updatedAt)
            }
        }
    }

    companion object {
        const val MIN_RESUME_SECONDS = 15.0
        const val NEAR_END_SECONDS = 30.0

        /** Do not rewrite for sub-second movement; the ticker fires four times a second. */
        private const val WRITE_EPSILON = 3.0
        private const val MAX_ENTRIES = 200
    }
}
