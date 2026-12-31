package local.oss.chronicle.data.sources.plex

import android.content.Context
import android.os.SystemClock
import androidx.core.content.ContextCompat
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.architecture.DownloadedMediaLocatorContract
import local.oss.chronicle.architecture.MigrationBaselineCounters
import timber.log.Timber
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single read/write storage contract for permanent Chronicle downloads.
 *
 * Fetch writes to [destinationFor]. Once a download completes, the exact Fetch-reported file is
 * persisted and becomes the first lookup source. Known Chronicle external-files directories are
 * bounded legacy locations; arbitrary device storage is never scanned.
 */
@Singleton
class DownloadedMediaLocator
    @Inject
    constructor(
        private val prefsRepo: PrefsRepo,
        private val referenceStore: DownloadedMediaReferenceStore,
        private val applicationContext: Context,
    ) : DownloadedMediaLocatorContract {
        private data class CachedInspection(
            val path: String,
            val length: Long,
            val lastModified: Long,
            val fileKey: String?,
            val trackSize: Long,
            val verifiedBytes: Long?,
            val inspection: CachedFileLocator.Inspection,
        )

        private data class FileIdentity(
            val length: Long,
            val lastModified: Long,
            val fileKey: String?,
        )

        private val trackLocks = ConcurrentHashMap<String, Any>()
        private val inspectionCache = ConcurrentHashMap<String, CachedInspection>()
        private val verificationReuseLogAt = ConcurrentHashMap<String, Long>()

        fun destinationFor(track: MediaItemTrack): File = CachedFileLocator.expectedFile(prefsRepo.cachedMediaDir, track)

        override fun locate(track: MediaItemTrack): CachedFileLocator.Inspection {
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.LOCAL_FILE_LOOKUPS)
            val authoritativePath = referenceStore.get(track.id)
            val authoritativeFile = authoritativePath?.let(::File)
            val verificationSnapshot = referenceStore.verificationSnapshot(track.id)
            val snapshotInvalidated = verificationSnapshot != null &&
                !matchesVerificationSnapshot(authoritativeFile, verificationSnapshot)
            if (snapshotInvalidated) {
                referenceStore.clearVerification(track.id)
                Timber.d(
                    "[Download] VERIFICATION_CACHE_INVALIDATED track=${safeTrackId(track.id)} " +
                        "reason=PERSISTED_FILE_IDENTITY_CHANGED",
                )
            }
            val verifiedBytes = if (snapshotInvalidated) {
                null
            } else {
                authoritativePath?.let { referenceStore.verifiedBytes(track.id) }
            }
            inspectionCache[track.id]?.let { cached ->
                val cachedFile = File(cached.path)
                if (cached.path == authoritativePath &&
                    cached.trackSize == track.size &&
                    cached.verifiedBytes == verifiedBytes &&
                    cachedFile.isFile &&
                    cachedFile.length() == cached.length &&
                    cachedFile.lastModified() == cached.lastModified &&
                    fileIdentity(cachedFile)?.fileKey == cached.fileKey
                ) {
                    logVerificationCacheReuse(track.id)
                    return cached.inspection
                }
                Timber.d(
                    "[Download] VERIFICATION_CACHE_INVALIDATED track=${safeTrackId(track.id)} " +
                        "reason=FILE_IDENTITY_OR_REFERENCE_CHANGED",
                )
            }
            val inspection =
                CachedFileLocator.inspect(
                    cacheDir = prefsRepo.cachedMediaDir,
                    track = track,
                    authoritativeFile = authoritativeFile,
                    legacyDirectories = knownChronicleDirectories(),
                    verifiedBytes = verifiedBytes,
                    forceStructuralScan = snapshotInvalidated,
                )

            Timber.d(
                "[LocalMedia] LOOKUP_START track=${safeTrackId(track.id)} " +
                    "referencePresent=${authoritativePath != null}",
            )
            Timber.d(
                "[LocalMedia] LOOKUP_AUTHORITATIVE track=${safeTrackId(track.id)} " +
                    "referencePresent=${authoritativePath != null} valid=${inspection.authoritativeValid} " +
                    "integrity=${inspection.authoritativeIntegrity}",
            )
            Timber.d(
                "[LocalMedia] LOOKUP_CANONICAL track=${safeTrackId(track.id)} " +
                    "exists=${inspection.canonicalExists}",
            )
            Timber.d(
                "[LocalMedia] LOOKUP_LEGACY track=${safeTrackId(track.id)} " +
                    "candidateCount=${inspection.legacyCandidateCount}",
            )

            val localFile = inspection.localFile
            if (localFile != null) {
                val persistedPath = referenceStore.get(track.id)
                if (persistedPath != localFile.absolutePath) {
                    // A path repair must not discard the verified transport size. MP3 downloads
                    // may be valid alternate representations whose size differs from Plex
                    // metadata; clearing this evidence makes the next restart classify them as
                    // partial even though the file just passed authoritative inspection.
                    if (verificationSnapshot != null && !snapshotInvalidated) {
                        referenceStore.updatePathPreservingVerification(track.id, localFile.absolutePath)
                    } else {
                        referenceStore.put(track.id, localFile.absolutePath, verifiedBytes)
                    }
                }
                Timber.d(
                    "[LocalMedia] LOOKUP_FOUND track=${safeTrackId(track.id)} " +
                        "method=${inspection.lookupMethod} integrity=${inspection.integrityStatus} " +
                        "actualBytes=${inspection.actualBytes ?: "unknown"} " +
                        "expectedBytesKnown=${inspection.expectedBytesKnown} " +
                        "sizeMatches=${inspection.sizeMatches ?: "unknown"}",
                )
            } else {
                Timber.d(
                    "[LocalMedia] LOOKUP_INVALID track=${safeTrackId(track.id)} " +
                        "integrity=${inspection.integrityStatus} actualBytes=${inspection.actualBytes ?: "unknown"} " +
                        "expectedBytesKnown=${inspection.expectedBytesKnown} " +
                        "sizeMatches=${inspection.sizeMatches ?: "unknown"} referencePreserved=${authoritativePath != null}",
                )
            }
            if (localFile != null) {
                inspectionCache[track.id] = CachedInspection(
                    path = localFile.absolutePath,
                    length = localFile.length(),
                    lastModified = localFile.lastModified(),
                    fileKey = fileIdentity(localFile)?.fileKey,
                    trackSize = track.size,
                    verifiedBytes = referenceStore.verifiedBytes(track.id),
                    inspection = inspection,
                )
                trimInspectionCacheIfNeeded()
            }
            return inspection.copy(localFile = localFile)
        }

        override fun persistCompleted(
            track: MediaItemTrack,
            file: File,
        ): Boolean {
            return withTrackLock(track.id) {
                persistCompletedLocked(track, file, transferEvidence = null)
            }
        }

        fun persistCompleted(
            track: MediaItemTrack,
            file: File,
            transferEvidence: DownloadedMediaIntegrity.TransferEvidence?,
        ): Boolean {
            return withTrackLock(track.id) {
                persistCompletedLocked(track, file, transferEvidence)
            }
        }

        private fun persistCompletedLocked(
            track: MediaItemTrack,
            file: File,
            transferEvidence: DownloadedMediaIntegrity.TransferEvidence?,
        ): Boolean {
            val staging = isStagingFile(track, file)
            val knownVerifiedBytes = referenceStore.verifiedBytes(track.id)
                .takeIf { referenceStore.get(track.id) == file.absolutePath }
            val directInspection = if (!staging) {
                inspectForCompletion(
                    track = track,
                    file = file,
                    expectedBytes = knownVerifiedBytes ?: track.size,
                    transferEvidence = transferEvidence,
                    reason = "DIRECT_FILE",
                )
            } else {
                null
            }
            val promotion = if (staging) {
                promoteStagingFile(track, file, transferEvidence)
            } else {
                null
            }
            val completionInspection = directInspection ?: promotion?.inspection
            val valid = if (staging) {
                promotion?.valid == true
            } else {
                val inspection = CachedFileLocator.inspect(
                    cacheDir = prefsRepo.cachedMediaDir,
                    track = track,
                    authoritativeFile = file,
                    legacyDirectories = emptyList(),
                    verifiedBytes = knownVerifiedBytes,
                )
                (inspection.authoritativeValid || completionInspection?.authoritative == true) &&
                    (inspection.localFile?.absolutePath == file.absolutePath || completionInspection?.authoritative == true)
            }
            if (valid) {
                val promoted = if (staging) destinationFor(track) else file
                val verifiedBytes = when {
                    promotion?.verifiedBytes != null -> promotion.verifiedBytes
                    completionInspection?.status == DownloadedMediaIntegrity.Status.VALID_ALTERNATE_REPRESENTATION ->
                        completionInspection.actualBytes
                    // Revalidating an existing alternate-representation file uses the persisted
                    // transport size and returns VALID. Preserve that evidence across startup
                    // reconciliation instead of erasing it with a null write.
                    knownVerifiedBytes != null && completionInspection?.actualBytes == knownVerifiedBytes ->
                        knownVerifiedBytes
                    staging -> referenceStore.verifiedBytes(track.id)
                    else -> null
                }
                val promotedIdentity = fileIdentity(promoted)
                if (promotedIdentity != null) {
                    referenceStore.putVerified(
                        trackId = track.id,
                        path = promoted.absolutePath,
                        verifiedBytes = verifiedBytes,
                        snapshot = DownloadedMediaReferenceStore.VerificationSnapshot(
                            length = promotedIdentity.length,
                            lastModified = promotedIdentity.lastModified,
                            fileKey = promotedIdentity.fileKey,
                        ),
                    )
                } else {
                    referenceStore.put(track.id, promoted.absolutePath, verifiedBytes)
                }
            }
            val inspection = CachedFileLocator.inspect(
                cacheDir = prefsRepo.cachedMediaDir,
                track = track,
                authoritativeFile = if (valid && staging) destinationFor(track) else file,
                legacyDirectories = emptyList(),
                verifiedBytes = if (valid) referenceStore.verifiedBytes(track.id) else null,
            )
            Timber.d(
                "[LocalMedia] DOWNLOAD_COMPLETE track=${safeTrackId(track.id)} " +
                    "localReferencePersisted=$valid fileValid=$valid integrity=${inspection.authoritativeIntegrity} " +
                    "actualBytes=${inspection.actualBytes ?: "unknown"} expectedBytesKnown=${inspection.expectedBytesKnown} " +
                    "sizeMatches=${inspection.sizeMatches ?: "unknown"}",
            )
            if (valid && inspection.localFile != null) {
                val cachedFile = inspection.localFile!!
                inspectionCache[track.id] = CachedInspection(
                    path = cachedFile.absolutePath,
                    length = cachedFile.length(),
                    lastModified = cachedFile.lastModified(),
                    fileKey = fileIdentity(cachedFile)?.fileKey,
                    trackSize = track.size,
                    verifiedBytes = referenceStore.verifiedBytes(track.id),
                    inspection = inspection,
                )
                trimInspectionCacheIfNeeded()
            } else {
                inspectionCache.remove(track.id)
            }
            return valid
        }

        /** Creates a unique same-directory staging destination for a new Fetch request. */
        fun stagingFor(track: MediaItemTrack): File {
            val canonical = destinationFor(track)
            return File(canonical.parentFile, ".${canonical.name}.chronicle-part-${UUID.randomUUID()}")
        }

        private fun isStagingFile(track: MediaItemTrack, file: File): Boolean =
            file.parentFile?.absolutePath == destinationFor(track).parentFile?.absolutePath &&
                file.name.startsWith(".${destinationFor(track).name}.chronicle-part-")

        private data class PromotionResult(
            val valid: Boolean,
            val inspection: DownloadedMediaIntegrity.Inspection?,
            val verifiedBytes: Long? = null,
        )

        /**
         * Promotes only a validated same-filesystem staging file. If the platform cannot provide an
         * atomic move, the staging file is left untouched and the canonical file is not replaced.
         */
        private fun promoteStagingFile(
            track: MediaItemTrack,
            staging: File,
            transferEvidence: DownloadedMediaIntegrity.TransferEvidence? = null,
        ): PromotionResult {
            val startedAt = SystemClock.elapsedRealtime()
            val result = run {
                val canonical = destinationFor(track)
                val existingVerifiedBytes = referenceStore.verifiedBytes(track.id)
                val existingInspection = DownloadedMediaIntegrity.inspect(
                    canonical,
                    existingVerifiedBytes ?: track.size,
                    formatHint = track.getCachedFileName(),
                )
                if (existingInspection.authoritative) {
                    return@run PromotionResult(true, existingInspection, existingVerifiedBytes)
                }
                if (!staging.isFile) return@run PromotionResult(false, null)
                if (staging.parentFile?.absolutePath != canonical.parentFile?.absolutePath) {
                    return@run PromotionResult(false, null)
                }
                val stagedInspection = inspectForCompletion(
                    track = track,
                    file = staging,
                    expectedBytes = track.size,
                    transferEvidence = transferEvidence,
                    reason = "STAGING_FILE",
                )
                if (!stagedInspection.authoritative) return@run PromotionResult(false, stagedInspection)
                val stagedIdentity = fileIdentity(staging) ?: return@run PromotionResult(false, stagedInspection)
                runCatching {
                    Files.move(
                        staging.toPath(),
                        canonical.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    val promotedInspection = DownloadedMediaIntegrity.inspect(
                        canonical,
                        stagedInspection.actualBytes ?: track.size,
                        formatHint = track.getCachedFileName(),
                    )
                    PromotionResult(
                        valid = promotedInspection.authoritative &&
                            sameFileIdentity(stagedIdentity, fileIdentity(canonical)),
                        inspection = promotedInspection,
                        verifiedBytes = stagedInspection.actualBytes.takeIf {
                            stagedInspection.status == DownloadedMediaIntegrity.Status.VALID_ALTERNATE_REPRESENTATION
                        },
                    )
                }.getOrElse { error ->
                    val promotedInspection = DownloadedMediaIntegrity.inspect(
                        canonical,
                        referenceStore.verifiedBytes(track.id) ?: track.size,
                        formatHint = track.getCachedFileName(),
                        transferEvidence = transferEvidence,
                    )
                    if (promotedInspection.authoritative) {
                        PromotionResult(
                            valid = true,
                            inspection = promotedInspection,
                            verifiedBytes = stagedInspection.actualBytes.takeIf {
                                stagedInspection.status == DownloadedMediaIntegrity.Status.VALID_ALTERNATE_REPRESENTATION
                            },
                        )
                    } else {
                        Timber.w(error, "[LocalMedia] ATOMIC_PROMOTION_REJECTED track=${safeTrackId(track.id)}")
                        PromotionResult(false, promotedInspection)
                    }
                }
            }
            Timber.i(
                "[Download] COMPLETION_TIMING stage=FILE_PROMOTION " +
                    "track=${safeTrackId(track.id)} elapsedMs=${(SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)} " +
                    "result=${result.valid}",
            )
            return result
        }

        private fun inspectForCompletion(
            track: MediaItemTrack,
            file: File,
            expectedBytes: Long,
            transferEvidence: DownloadedMediaIntegrity.TransferEvidence?,
            reason: String,
        ): DownloadedMediaIntegrity.Inspection {
            val startedAt = SystemClock.elapsedRealtime()
            val inspection = DownloadedMediaIntegrity.inspect(
                file = file,
                expectedBytes = expectedBytes,
                formatHint = track.getCachedFileName(),
                transferEvidence = transferEvidence,
            )
            Timber.i(
                "[Download] VERIFICATION track=${safeTrackId(track.id)} reason=$reason " +
                    "mode=${if (inspection.fullStructuralScan) "FULL_STRUCTURAL_SCAN" else "SIZE_AND_FORMAT"} " +
                    "status=${inspection.status.name} elapsedMs=" +
                    "${(SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)}",
            )
            return inspection
        }

        private fun fileIdentity(file: File): FileIdentity? = runCatching {
            if (!file.isFile) return null
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            FileIdentity(
                length = attributes.size(),
                lastModified = attributes.lastModifiedTime().toMillis(),
                fileKey = attributes.fileKey()?.toString(),
            )
        }.getOrNull()

        private fun sameFileIdentity(before: FileIdentity, after: FileIdentity?): Boolean =
            after != null &&
                before.length == after.length &&
                before.lastModified == after.lastModified &&
                (before.fileKey == null || after.fileKey == null || before.fileKey == after.fileKey)

        private fun matchesVerificationSnapshot(
            file: File?,
            snapshot: DownloadedMediaReferenceStore.VerificationSnapshot,
        ): Boolean {
            val identity = file?.let(::fileIdentity) ?: return false
            return identity.length == snapshot.length &&
                identity.lastModified == snapshot.lastModified &&
                (snapshot.fileKey == null || identity.fileKey == null || snapshot.fileKey == identity.fileKey)
        }

        private fun logVerificationCacheReuse(trackId: String) {
            val now = SystemClock.elapsedRealtime()
            val previous = verificationReuseLogAt.put(trackId, now)
            if (previous == null || now - previous >= VERIFICATION_REUSE_LOG_INTERVAL_MS) {
                Timber.d(
                    "[Download] VERIFICATION_CACHE_REUSED track=${safeTrackId(trackId)} " +
                        "elapsedMs=0",
                )
            }
        }

        /** Deletes only the resolved file for [track] and forgets its durable reference. */
        override fun delete(track: MediaItemTrack): Boolean {
            return withTrackLock(track.id) {
                val file = locate(track).fileForCleanup
                val deleted = file == null || !file.exists() || file.delete()
                if (deleted) clear(track.id)
                Timber.d(
                    "[LocalMedia] DELETE track=${safeTrackId(track.id)} " +
                        "resolved=${file != null} deleted=$deleted",
                )
                deleted
            }
        }

        /**
         * Deletes only a non-authoritative Fetch destination for a track. A valid permanent file
         * is deliberately retained when an unfinished group is cancelled.
         */
        fun deleteIncomplete(track: MediaItemTrack, candidate: File?): Boolean {
            return withTrackLock(track.id) {
                if (candidate == null) return@withTrackLock true
                val candidatePath = candidate.absolutePath
                val inspection = locate(track)
                if (inspection.localFile?.absolutePath == candidatePath) return@withTrackLock true
                val canonical = destinationFor(track)
                val sameCacheDirectory = candidate.parentFile?.absolutePath == canonical.parentFile?.absolutePath
                val isStaging = candidate.name.startsWith(".${canonical.name}.chronicle-part-")
                val isKnownInvalidFile = inspection.fileForCleanup?.absolutePath == candidatePath
                if (!sameCacheDirectory && !isKnownInvalidFile || (!isStaging && !isKnownInvalidFile && candidate != canonical)) {
                    return@withTrackLock false
                }
                val deleted = !candidate.exists() || candidate.delete()
                if (deleted && referenceStore.get(track.id) == candidatePath) clear(track.id)
                inspectionCache.remove(track.id)
                deleted
            }
        }

        fun clear(trackId: String) {
            referenceStore.remove(trackId)
            inspectionCache.remove(trackId)
        }

        fun referencedTrackIds(): Set<String> = referenceStore.trackIds()

        private fun knownChronicleDirectories(): List<File> {
            return ContextCompat.getExternalFilesDirs(applicationContext, null).filterNotNull()
        }

        private fun safeTrackId(trackId: String): String = trackId.substringAfterLast(':')

        private fun <T> withTrackLock(trackId: String, block: () -> T): T {
            val lock = trackLocks.computeIfAbsent(trackId) { Any() }
            return synchronized(lock, block)
        }

        private fun trimInspectionCacheIfNeeded() {
            if (inspectionCache.size > 512) {
                inspectionCache.keys.firstOrNull()?.let(inspectionCache::remove)
            }
        }

        private companion object {
            const val VERIFICATION_REUSE_LOG_INTERVAL_MS = 5_000L
        }
    }
