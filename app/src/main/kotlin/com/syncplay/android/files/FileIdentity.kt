package com.syncplay.android.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.syncplay.core.protocol.Incoming
import com.syncplay.core.protocol.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlin.math.abs

/** Identity of the locally opened source, as the host would compute it. */
data class LocalSource(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val sha1: String,
) {
    val isValid: Boolean get() = sizeBytes > 0 && sha1.isNotEmpty()
}

/** Outcome of comparing our source against the host's. */
sealed interface Verification {
    data object NoHostInfo : Verification
    data object Pending : Verification
    data object Match : Verification
    data class Mismatch(val reason: String) : Verification

    /** The host is streaming a URL; content hashing does not apply. */
    data class UrlSource(val url: String) : Verification
}

object FileIdentity {

    /**
     * Bytes hashed for file identity. Matches `computePartialHashHexUtf8` on Windows —
     * hashing a whole movie would take minutes, and the first 2 MB is enough to tell two
     * different files apart in practice.
     */
    const val HASH_PREFIX_BYTES = 2 * 1024 * 1024

    /** Allowed disagreement between the two players' reported durations. */
    const val DURATION_TOLERANCE_SECONDS = 0.5

    suspend fun inspect(context: Context, uri: Uri): LocalSource? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = uri.lastPathSegment ?: "video"
        var size = -1L

        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let { name = cursor.getString(it) }
                    cursor.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let { size = cursor.getLong(it) }
                }
            }
        }

        if (size < 0) size = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull() ?: -1L

        val hash = partialSha1(context, uri) ?: return@withContext null
        if (size < 0) return@withContext null

        LocalSource(uri = uri, displayName = name, sizeBytes = size, sha1 = hash)
    }

    /**
     * SHA-1 of the first [HASH_PREFIX_BYTES] bytes, lowercase hex.
     *
     * Two details must match the C++ byte for byte or verification silently fails:
     * the digest covers only what was actually read (so a file under 2 MB hashes whole),
     * and the hex is **lowercase**.
     */
    private suspend fun partialSha1(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val digest = MessageDigest.getInstance("SHA-1")
                val buffer = ByteArray(64 * 1024)
                var remaining = HASH_PREFIX_BYTES
                var total = 0
                while (remaining > 0) {
                    val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    remaining -= read
                    total += read
                }
                if (total <= 0) return@use null
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }.getOrNull()
    }

    /**
     * Compare the host's declared source against ours.
     *
     * @param localDuration our player's duration, or null if not known yet
     */
    fun verify(
        host: Incoming.FileInfo?,
        local: LocalSource?,
        localDuration: Double?,
    ): Verification {
        if (host == null) return Verification.NoHostInfo
        if (host.isUrlSource) return Verification.UrlSource(host.sourceUrl.orEmpty())
        if (local == null) return Verification.Pending

        if (host.size != local.sizeBytes) {
            return Verification.Mismatch(
                "Different file size (host ${formatBytes(host.size)}, yours ${formatBytes(local.sizeBytes)})"
            )
        }
        if (host.hash.isEmpty() || !host.hash.equals(local.sha1, ignoreCase = true)) {
            return Verification.Mismatch("Different file contents")
        }
        if (localDuration == null) return Verification.Pending
        if (host.duration > 0 && abs(host.duration - localDuration) > DURATION_TOLERANCE_SECONDS) {
            // Worth surfacing rather than hiding: ExoPlayer and mpv occasionally disagree
            // slightly on container duration even for genuinely identical files.
            return Verification.Mismatch(
                "Duration differs by ${"%.1f".format(abs(host.duration - localDuration))}s"
            )
        }
        return Verification.Match
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> "%.0f MB".format(bytes / 1_048_576.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    /** Identity for a shared stream URL, mirroring how the host advertises one. */
    fun urlHash(url: String): String = Wire.URL_HASH_PREFIX + url
}
