package local.oss.chronicle.data.sources.plex

import android.content.SharedPreferences
import androidx.core.content.edit
import javax.inject.Inject
import javax.inject.Singleton

/** Durable mapping from a Plex track identity to the final file path reported by Fetch. */
@Singleton
class DownloadedMediaReferenceStore
    @Inject
    constructor(
        private val sharedPreferences: SharedPreferences,
    ) {
        data class VerificationSnapshot(
            val length: Long,
            val lastModified: Long,
            val fileKey: String?,
        )

        fun get(trackId: String): String? = sharedPreferences.getString(key(trackId), null)

        fun put(
            trackId: String,
            path: String,
            verifiedBytes: Long? = null,
        ) {
            sharedPreferences.edit {
                putString(key(trackId), path)
                if (verifiedBytes != null && verifiedBytes > 0L) {
                    putLong(verifiedBytesKey(trackId), verifiedBytes)
                } else {
                    remove(verifiedBytesKey(trackId))
                    remove(verifiedLengthKey(trackId))
                    remove(verifiedLastModifiedKey(trackId))
                    remove(verifiedFileKey(trackId))
                }
            }
        }

        fun verifiedBytes(trackId: String): Long? =
            sharedPreferences.getLong(verifiedBytesKey(trackId), 0L).takeIf { it > 0L }

        fun verificationSnapshot(trackId: String): VerificationSnapshot? {
            if (!sharedPreferences.contains(verifiedLengthKey(trackId)) ||
                !sharedPreferences.contains(verifiedLastModifiedKey(trackId))
            ) return null
            return VerificationSnapshot(
                length = sharedPreferences.getLong(verifiedLengthKey(trackId), 0L),
                lastModified = sharedPreferences.getLong(verifiedLastModifiedKey(trackId), 0L),
                fileKey = sharedPreferences.getString(verifiedFileKey(trackId), null),
            ).takeIf { it.length > 0L }
        }

        fun putVerified(
            trackId: String,
            path: String,
            verifiedBytes: Long?,
            snapshot: VerificationSnapshot,
        ) {
            sharedPreferences.edit {
                putString(key(trackId), path)
                if (verifiedBytes != null && verifiedBytes > 0L) {
                    putLong(verifiedBytesKey(trackId), verifiedBytes)
                } else {
                    remove(verifiedBytesKey(trackId))
                }
                putLong(verifiedLengthKey(trackId), snapshot.length)
                putLong(verifiedLastModifiedKey(trackId), snapshot.lastModified)
                if (snapshot.fileKey != null) {
                    putString(verifiedFileKey(trackId), snapshot.fileKey)
                } else {
                    remove(verifiedFileKey(trackId))
                }
            }
        }

        /** Updates a repaired path without discarding verification evidence for the same file. */
        fun updatePathPreservingVerification(trackId: String, path: String) {
            sharedPreferences.edit { putString(key(trackId), path) }
        }

        fun clearVerification(trackId: String) {
            sharedPreferences.edit {
                remove(verifiedBytesKey(trackId))
                remove(verifiedLengthKey(trackId))
                remove(verifiedLastModifiedKey(trackId))
                remove(verifiedFileKey(trackId))
            }
        }

        fun remove(trackId: String) {
            sharedPreferences.edit {
                remove(key(trackId))
                remove(verifiedBytesKey(trackId))
                remove(verifiedLengthKey(trackId))
                remove(verifiedLastModifiedKey(trackId))
                remove(verifiedFileKey(trackId))
            }
        }

        fun trackIds(): Set<String> =
            sharedPreferences.all.keys
                .filter { it.startsWith(KEY_PREFIX) }
                .mapTo(mutableSetOf()) { it.removePrefix(KEY_PREFIX) }

        private fun key(trackId: String): String = "$KEY_PREFIX$trackId"

        private fun verifiedBytesKey(trackId: String): String = "$VERIFIED_BYTES_PREFIX$trackId"

        private fun verifiedLengthKey(trackId: String): String = "$VERIFIED_LENGTH_PREFIX$trackId"

        private fun verifiedLastModifiedKey(trackId: String): String = "$VERIFIED_LAST_MODIFIED_PREFIX$trackId"

        private fun verifiedFileKey(trackId: String): String = "$VERIFIED_FILE_PREFIX$trackId"

        companion object {
            private const val KEY_PREFIX = "downloaded_media_reference:"
            private const val VERIFIED_BYTES_PREFIX = "downloaded_media_verified_bytes:"
            private const val VERIFIED_LENGTH_PREFIX = "downloaded_media_verified_length:"
            private const val VERIFIED_LAST_MODIFIED_PREFIX = "downloaded_media_verified_last_modified:"
            private const val VERIFIED_FILE_PREFIX = "downloaded_media_verified_file:"
        }
    }
