package local.oss.chronicle.features.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import local.oss.chronicle.data.sources.plex.PlexProgressReporter
import local.oss.chronicle.injection.scopes.ServiceScope
import javax.inject.Inject

/** Starts Plex play-queue reporting outside the player initialization critical path. */
@ServiceScope
class PlexPlaybackSessionStarter
    @Inject
    constructor(
        private val reporter: PlexProgressReporter,
        private val scope: CoroutineScope,
    ) {
        companion object {
            const val TIMEOUT_MILLIS = 5_000L
        }

        fun start(
            requestId: Long,
            bookId: String,
            libraryId: String,
        ) {
            scope.launch {
                try {
                    PlaybackStartTiming.asyncSessionStart(requestId)
                    val completed =
                        withTimeoutOrNull(TIMEOUT_MILLIS) {
                            reporter.startMediaSession(bookId, libraryId)
                            true
                        } ?: false
                    if (completed) {
                        PlaybackStartTiming.asyncSessionComplete(requestId, success = true)
                    } else {
                        PlaybackStartTiming.asyncSessionComplete(requestId, success = false)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    PlaybackStartTiming.asyncSessionComplete(requestId, success = false)
                }
            }
        }
    }
