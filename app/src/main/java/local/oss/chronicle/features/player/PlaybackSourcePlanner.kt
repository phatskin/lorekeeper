package local.oss.chronicle.features.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.architecture.PlaybackSourcePlannerContract
import local.oss.chronicle.architecture.MigrationBaselineCounters
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.CachedFileLocator
import local.oss.chronicle.data.sources.plex.DownloadedMediaLocator
import local.oss.chronicle.features.download.DownloadWriterDiagnostics
import timber.log.Timber
import javax.inject.Inject

/**
 * Plans playback sources from local filesystem state first.
 *
 * Filesystem inspection runs on IO and has no Plex dependencies. Remote URL resolution is supplied
 * separately to [completePlan], so a fully local queue cannot invoke it.
 */
class PlaybackSourcePlanner
    @Inject
    constructor(
        private val prefsRepo: PrefsRepo,
        private val downloadedMediaLocator: DownloadedMediaLocator? = null,
    ) : PlaybackSourcePlannerContract {
        override suspend fun planLocalSources(
            tracks: List<MediaItemTrack>,
            preferredTrackId: String?,
        ): LocalPlaybackPlan =
            withContext(Dispatchers.IO) {
                val reconciliations = mutableListOf<CacheReconciliation>()
                val referencedTrackIds = downloadedMediaLocator?.referencedTrackIds().orEmpty()
                val candidates =
                    tracks.map { track ->
                        val inspectFilesystem =
                            preferredTrackId == null ||
                                track.id == preferredTrackId ||
                                track.cached ||
                                track.id in referencedTrackIds
                        val inspection =
                            if (inspectFilesystem) {
                                downloadedMediaLocator?.locate(track)
                                    ?: CachedFileLocator.inspect(prefsRepo.cachedMediaDir, track)
                            } else {
                                null
                            }
                        val localFile = inspection?.localFile?.takeIf { inspection.isValid }
                        val normalizedCached = localFile != null

                        if (track.cached != normalizedCached) {
                            reconciliations += CacheReconciliation(track.id, normalizedCached)
                            Timber.d(
                                "[LocalMedia] CACHE_REPAIRED track=${track.id.substringAfterLast(':')} " +
                                    "cached=$normalizedCached",
                            )
                        }

                        LocalPlaybackCandidate(
                            track = track.copy(cached = normalizedCached),
                            localFile = localFile,
                            databaseCached = track.cached,
                            fileExists = inspection?.fileExists == true,
                            fileReadable = inspection?.fileReadable == true,
                            fileNonEmpty = inspection?.nonEmpty == true,
                            integrity = inspection?.integrityStatus
                                ?: local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity.Status.MISSING,
                            authoritativeReferencePresent = inspection?.authoritativeReferencePresent == true,
                            authoritativeInvalid = inspection?.authoritativeInvalid == true,
                        )
                    }

                LocalPlaybackPlan(
                    candidates = candidates,
                    cacheReconciliations = reconciliations,
                )
            }

        override suspend fun completePlan(
            requestId: Long,
            bookId: String,
            localPlan: LocalPlaybackPlan,
            networkAvailable: Boolean,
            remoteUrlProvider: suspend (MediaItemTrack) -> String,
        ): PlaybackSourcePlan {
            MigrationBaselineCounters.increment(MigrationBaselineCounters.Key.PLAYBACK_SOURCE_DECISIONS)
            val entries =
                localPlan.candidates.map { candidate ->
                    val source = when {
                        candidate.localFile != null ->
                            PlaybackSource.LocalFile(candidate.track.id, candidate.localFile)
                        networkAvailable ->
                            PlaybackSource.RemoteUrl(
                                trackId = candidate.track.id,
                                uri = remoteUrlProvider(candidate.track),
                            )
                        else -> PlaybackSource.UnavailableOffline(candidate.track.id)
                    }
                    DownloadWriterDiagnostics.sourceSelected(bookId, candidate, source)
                    PlannedTrackSource(candidate.track, source)
                }

            return PlaybackSourcePlan(
                requestId = requestId,
                bookId = bookId,
                entries = entries,
            )
        }

        suspend fun reconcileCacheState(
            localPlan: LocalPlaybackPlan,
            updateCachedStatus: suspend (trackId: String, cached: Boolean) -> Int,
        ) {
            withContext(Dispatchers.IO) {
                localPlan.cacheReconciliations.forEach { reconciliation ->
                    runCatching {
                        updateCachedStatus(reconciliation.trackId, reconciliation.cached)
                    }.onFailure { error ->
                        Timber.w(
                            error,
                            "[PlaybackSource] Cache reconciliation failed for track=${reconciliation.trackId}",
                        )
                    }
                }
            }
        }
    }
