package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.model.MediaItemTrack
import java.io.File

/** Shared filesystem inspection for permanent Chronicle track downloads. */
object CachedFileLocator {
    enum class LookupMethod { AUTHORITATIVE, CANONICAL, STAGING, LEGACY, NONE }

    data class Inspection(
        val expectedFile: File,
        private val observedFile: File?,
        val localFile: File?,
        val lookupMethod: LookupMethod = LookupMethod.NONE,
        val authoritativeReferencePresent: Boolean = false,
        val authoritativeValid: Boolean = false,
        val authoritativeIntegrity: DownloadedMediaIntegrity.Status = DownloadedMediaIntegrity.Status.MISSING,
        val canonicalExists: Boolean = false,
        val legacyCandidateCount: Int = 0,
        val integrity: DownloadedMediaIntegrity.Inspection =
            DownloadedMediaIntegrity.Inspection(
                status = DownloadedMediaIntegrity.Status.MISSING,
                actualBytes = null,
                expectedBytes = null,
            ),
    ) {
        private val reportedFile: File?
            get() = localFile ?: observedFile

        val fileExists: Boolean
            get() = reportedFile?.exists() == true

        val fileReadable: Boolean
            get() = reportedFile?.canRead() == true

        val nonEmpty: Boolean
            get() = (reportedFile?.length() ?: 0L) > 0L

        val isValid: Boolean
            get() = integrity.authoritative && localFile?.isFile == true && localFile.canRead()

        val authoritativeInvalid: Boolean
            get() = authoritativeReferencePresent && !authoritativeValid

        val integrityStatus: DownloadedMediaIntegrity.Status
            get() = integrity.status

        val actualBytes: Long?
            get() = integrity.actualBytes

        val expectedBytes: Long?
            get() = integrity.expectedBytes

        val expectedBytesKnown: Boolean
            get() = integrity.expectedBytesKnown

        val sizeMatches: Boolean?
            get() = integrity.sizeMatches

        /** The file that a user-initiated delete/repair may safely remove, including invalid media. */
        val fileForCleanup: File?
            get() = (localFile ?: observedFile)?.takeIf(File::isFile)
    }

    /**
     * Finds a valid permanent download using the canonical expected filename first. The ID-only
     * fallback preserves downloads when Plex changes the media-part extension after a metadata
     * refresh; it never changes the download database semantics.
     */
    fun inspect(
        cacheDir: File,
        track: MediaItemTrack,
        authoritativeFile: File? = null,
        legacyDirectories: List<File> = emptyList(),
        verifiedBytes: Long? = null,
        forceStructuralScan: Boolean = false,
    ): Inspection {
        val validationBytes = verifiedBytes?.takeIf { it > 0L } ?: track.size
        val expectedFile = File(cacheDir, track.getCachedFileName())
        val canonicalCandidates =
            sequenceOf(expectedFile)
                .plus(
                    cacheDir.listFiles().orEmpty().asSequence().filter { candidate ->
                        candidate != expectedFile && (
                            candidateMatchesTrack(candidate, track) ||
                                stagingCandidateMatches(candidate, expectedFile)
                            )
                    },
                ).toList()
        val legacyCandidates =
            legacyDirectories
                .distinctBy(File::getAbsolutePath)
                .sortedBy(File::getAbsolutePath)
                .flatMap { directory ->
                    directory.listFiles().orEmpty().filter { candidate ->
                        candidate != expectedFile && candidateMatchesTrack(candidate, track)
                    }
                }
        val candidates =
            sequenceOf(authoritativeFile)
                .filterNotNull()
                .plus(canonicalCandidates)
                .plus(legacyCandidates)
                .distinctBy(File::getAbsolutePath)
                .toList()
        val observedFile = candidates.firstOrNull(File::exists)
        val candidateInspections = candidates.map { candidate ->
            candidate to DownloadedMediaIntegrity.inspect(
                candidate,
                validationBytes,
                formatHint = track.getCachedFileName(),
                    forceStructuralScan = forceStructuralScan,
            )
        }
        val localCandidate = candidateInspections.firstOrNull { (_, inspection) -> inspection.authoritative }
        val localFile = localCandidate?.first
        val authoritativeInspection = authoritativeFile
            ?.let { authority ->
                DownloadedMediaIntegrity.inspect(
                    authority,
                    validationBytes,
                    formatHint = track.getCachedFileName(),
                    forceStructuralScan = forceStructuralScan,
                )
            }
        val selectedInspection = localCandidate?.second
            ?: observedFile?.let { observed ->
                candidateInspections.firstOrNull { (candidate, _) -> candidate.absolutePath == observed.absolutePath }?.second
            }
            ?: DownloadedMediaIntegrity.inspect(null, validationBytes)
        val lookupMethod =
            when {
                localFile == null -> LookupMethod.NONE
                authoritativeFile?.absolutePath == localFile.absolutePath -> LookupMethod.AUTHORITATIVE
                localFile.absolutePath == expectedFile.absolutePath -> LookupMethod.CANONICAL
                stagingCandidateMatches(localFile, expectedFile) -> LookupMethod.STAGING
                else -> LookupMethod.LEGACY
            }
        return Inspection(
            expectedFile = expectedFile,
            observedFile = observedFile,
            localFile = localFile,
            lookupMethod = lookupMethod,
            authoritativeReferencePresent = authoritativeFile != null,
            authoritativeValid = authoritativeInspection?.authoritative == true,
            authoritativeIntegrity = authoritativeInspection?.status ?: DownloadedMediaIntegrity.Status.MISSING,
            canonicalExists = expectedFile.exists(),
            legacyCandidateCount = legacyCandidates.size,
            integrity = selectedInspection,
        )
    }

    fun expectedFile(
        cacheDir: File,
        track: MediaItemTrack,
    ): File = File(cacheDir, track.getCachedFileName())

    private fun candidateMatchesTrack(
        candidate: File,
        track: MediaItemTrack,
    ): Boolean = candidate.name == track.id || MediaItemTrack.getTrackIdFromFileName(candidate.name) == track.id

    private fun stagingCandidateMatches(
        candidate: File,
        expectedFile: File,
    ): Boolean = candidate.name.startsWith(".${expectedFile.name}.chronicle-part-")
}
