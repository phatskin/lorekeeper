package local.oss.chronicle.features.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.oss.chronicle.architecture.PlaybackStateStore
import local.oss.chronicle.data.local.BookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.EMPTY_AUDIOBOOK
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.asChapterList
import local.oss.chronicle.data.model.filterTransitionMarkers
import local.oss.chronicle.data.sources.plex.model.getDuration
import local.oss.chronicle.data.model.normalizeCanonical
import local.oss.chronicle.data.sources.plex.DownloadedMediaLocator
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton

/** Convert a persisted audiobook-absolute position into a position in one ordered track list. */
internal fun restoreTrackPositionFromBookPosition(
    savedBookPositionMs: Long,
    tracks: List<MediaItemTrack>,
): Pair<Int, Long> {
    val savedBookPosition = savedBookPositionMs.coerceAtLeast(0L)
    if (savedBookPosition > 0L && tracks.any { it.duration > 0L }) {
        var elapsed = 0L
        tracks.forEachIndexed { index, track ->
            val end = elapsed + track.duration
            if (savedBookPosition <= end || index == tracks.lastIndex) {
                return index to (savedBookPosition - elapsed).coerceIn(0L, track.duration.coerceAtLeast(0L))
            }
            elapsed = end
        }
    }
    val activeIndex = tracks.indices.maxByOrNull { tracks[it].lastViewedAt } ?: 0
    return activeIndex to tracks[activeIndex].progress
}

internal fun isPlaybackSnapshotAtLeastAsNew(
    candidateUpdatedAtMs: Long,
    persistedUpdatedAtMs: Long,
): Boolean = candidateUpdatedAtMs >= persistedUpdatedAtMs

/**
 * Single source of truth for playback state.
 *
 * This controller:
 * 1. Manages immutable PlaybackState with thread-safe updates
 * 2. Exposes state as StateFlow for reactive observation
 * 3. Debounces database writes to avoid excessive I/O
 * 4. Notifies listeners on chapter changes
 *
 * Design Principles:
 * - ExoPlayer position is authoritative
 * - All state updates go through this controller
 * - State is immutable; updates create new instances
 * - Database writes are debounced and asynchronous
 *
 * Usage:
 * ```
 * // Observe state reactively
 * playbackStateController.state.collect { state ->
 *     updateUI(state)
 * }
 *
 * // Update from player
 * playbackStateController.updatePosition(trackIndex, positionMs)
 * ```
 */
@Singleton
class PlaybackStateController
    @Inject
    constructor(
        private val bookRepository: BookRepository,
        private val prefsRepo: PrefsRepo,
        private val trackRepository: ITrackRepository? = null,
        private val downloadedMediaLocator: DownloadedMediaLocator? = null,
    ) : PlaybackStateStore {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val mutex = Mutex()

        private val _state = MutableStateFlow(PlaybackState.EMPTY)

        private val _nowPlaying = MutableStateFlow<NowPlayingState?>(null)

        /**
         * Current playback state as a StateFlow.
         * Observe this for reactive UI updates.
         */
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()

        /** Logical Now Playing state. Safe to observe without starting the playback service. */
        override val nowPlaying: StateFlow<NowPlayingState?> = _nowPlaying.asStateFlow()

        /**
         * Current state value (for non-reactive access).
         */
        override val currentState: PlaybackState
            get() = _state.value

        private val chapterChangeListeners = CopyOnWriteArrayList<OnChapterChangeListener>()

        // Debounce mechanism for DB writes
        private var dbWriteJob: Job? = null
        private var pendingWriteState: PlaybackState? = null
        private var pendingWriteStartedAtMs: Long = 0L
        private var lastPersistedState: PlaybackState? = null
        private var lastPersistedAtMs: Long = 0L
        private var finalPersistenceJob: Job? = null
        private val databaseWriteMutex = Mutex()

        init {
            // Rehydrate logical state eagerly for app/UI observers. This only reads Room and never
            // prepares Media3 or starts playback; an explicit media-session Play is still required.
            if (trackRepository != null) {
                scope.launch { restorePersistedState() }
            }
        }

        companion object {
            /** Minimum interval between database writes in milliseconds */
            const val DB_WRITE_DEBOUNCE_MS = 3000L

            /** Minimum position change to trigger a DB write in milliseconds */
            const val MIN_POSITION_CHANGE_FOR_PERSIST_MS = 1000L

            /** Hard upper bound for retaining a changed position only in memory. */
            const val DB_WRITE_MAX_INTERVAL_MS = 15_000L

            private const val TAG = "PlaybackStateController"

            const val FINAL_SNAPSHOT_SOURCE_EXPLICIT_STOP = "EXPLICIT_STOP"
            const val FINAL_SNAPSHOT_SOURCE_ON_DESTROY = "ON_DESTROY_FALLBACK"
        }

        // ========================
        // State Update Methods
        // ========================

        /**
         * Loads a new audiobook for playback.
         * This clears the current state and sets up the new audiobook.
         *
         * @param audiobook The audiobook to load
         * @param tracks List of tracks in the audiobook
         * @param chapters List of chapters in the audiobook
         * @param startTrackIndex Index of the track to start at (0-based)
         * @param startPositionMs Position within the track to start at
         */
        suspend fun loadAudiobook(
            audiobook: Audiobook,
            tracks: List<MediaItemTrack>,
            chapters: List<Chapter>,
            startTrackIndex: Int = 0,
            startPositionMs: Long = 0L,
        ) = mutex.withLock {
            Timber.d("$TAG: Loading audiobook: ${audiobook.title}")

            val newState =
                PlaybackState.fromAudiobook(
                    audiobook = audiobook,
                    tracks = tracks,
                    chapters = chapters,
                    startTrackIndex = startTrackIndex,
                    startPositionMs = startPositionMs,
                )

            val previousState = _state.value
            publish(newState)

            // Check for chapter change
            notifyChapterChangeIfNeeded(previousState, newState)

            // Persist immediately when loading new audiobook
            persistStateToDatabase(newState, force = true)
        }

        /**
         * Updates the current position from ExoPlayer.
         * This is the primary method called during playback to update position.
         *
         * @param trackIndex Current track index (0-based)
         * @param positionMs Position within the current track in milliseconds
         */
        suspend fun updatePosition(
            trackIndex: Int,
            positionMs: Long,
        ) = updatePositionInternal(trackIndex, positionMs, persist = true)

        /** Updates the live position while allowing the legacy debug-only persistence switch. */
        suspend fun updatePositionForProgress(
            trackIndex: Int,
            positionMs: Long,
            persist: Boolean,
        ) = updatePositionInternal(trackIndex, positionMs, persist)

        private suspend fun updatePositionInternal(
            trackIndex: Int,
            positionMs: Long,
            persist: Boolean,
        ) = mutex.withLock {
            val previousState = _state.value
            if (!previousState.hasMedia) return@withLock

            val newState = previousState.withPosition(trackIndex, positionMs)
            publish(newState)

            // Check for chapter change
            notifyChapterChangeIfNeeded(previousState, newState)

            // Debounced DB write. ProgressUpdater passes false only for its existing diagnostic
            // local-write-disable switch; normal playback keeps the controller as the single
            // local persistence owner.
            if (persist) scheduleDatabaseWrite(newState)
        }

        /**
         * Updates the playing state.
         * Called when playback starts or pauses.
         *
         * @param isPlaying Whether playback is currently active
         */
        suspend fun updatePlayingState(isPlaying: Boolean) =
            mutex.withLock {
                val previousState = _state.value
                if (!previousState.hasMedia) return@withLock

                publish(previousState.withPlayingState(isPlaying))

                // Persist transitions as well as pauses so the durable record includes the last
                // known playing/paused state. Restoration still explicitly starts paused.
                persistStateToDatabase(_state.value, force = true)
            }

        /**
         * Updates the playback speed.
         * Speed is persisted to SharedPreferences, not the database.
         *
         * @param speed Playback speed multiplier (0.5 to 3.0)
         */
        suspend fun updatePlaybackSpeed(speed: Float) =
            mutex.withLock {
                val previousState = _state.value
                if (!previousState.hasMedia) return@withLock

                publish(previousState.withPlaybackSpeed(speed))

                // Persist speed change to SharedPreferences
                persistPlaybackSpeed(speed)
            }

        /**
         * Clears the current playback state.
         * Called when playback is stopped or the service is destroyed.
         */
        suspend fun clear() =
            mutex.withLock {
                Timber.d("$TAG: Clearing playback state")

                // Persist current position before clearing
                val currentState = _state.value
                if (currentState.hasMedia) {
                    try {
                        persistStateToDatabaseNow(currentState)
                    } catch (t: Throwable) {
                        Timber.e(t, "$TAG: Failed to persist state before clear")
                    }
                }

                publish(PlaybackState.EMPTY)
                lastPersistedState = null
                dbWriteJob?.cancel()
                pendingWriteState = null
                pendingWriteStartedAtMs = 0L
            }

        /**
         * Captures and persists the final physical-track position before clearing logical state.
         * This runs on the controller scope, which survives MediaPlayerService.onDestroy().
         */
        @Synchronized
        fun persistFinalPositionAndClear(
            trackId: String,
            trackPositionMs: Long,
            source: String = FINAL_SNAPSHOT_SOURCE_ON_DESTROY,
        ): Job {
            finalPersistenceJob?.let { existingJob ->
                if (existingJob.isActive || !_state.value.hasMedia) return existingJob
            }

            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    mutex.withLock {
                        val currentState = _state.value
                        val trackIndex = currentState.tracks.indexOfFirst { it.id == trackId }
                        val finalState =
                            if (currentState.hasMedia && trackIndex >= 0) {
                                currentState
                                    .withPosition(trackIndex, trackPositionMs)
                                    .withPlayingState(false)
                            } else {
                                currentState
                            }

                        if (finalState.hasMedia) {
                            Timber.i(
                                "[PlaybackLifecycle] FINAL_SNAPSHOT_CAPTURED " +
                                    "source=$source " +
                                    "book=${finalState.audiobook?.id} track=${finalState.currentTrack?.id} " +
                                    "position=${finalState.currentTrackPositionMs}",
                            )
                            val persisted =
                                try {
                                    persistStateToDatabaseNow(finalState)
                                } catch (t: Throwable) {
                                    Timber.e(
                                        t,
                                        "[PlaybackLifecycle] FINAL_SNAPSHOT_PERSIST_FAILED source=$source",
                                    )
                                    null
                                }
                            if (persisted == null) {
                                // Retain the logical state so a later lifecycle boundary can retry
                                // instead of clearing the only durable copy after a failed write.
                                return@withLock
                            }
                            Timber.i(
                                "[PlaybackLifecycle] FINAL_SNAPSHOT_PERSISTED " +
                                    "source=$source outcome=${if (persisted) "APPLIED" else "ALREADY_NEWER"}",
                            )
                        } else {
                            Timber.d(
                                "[PlaybackLifecycle] FINAL_SNAPSHOT_SKIPPED " +
                                    "source=$source reason=no_media",
                            )
                        }

                        publish(PlaybackState.EMPTY)
                        lastPersistedState = null
                        dbWriteJob?.cancel()
                        pendingWriteState = null
                        pendingWriteStartedAtMs = 0L
                        Timber.i("[PlaybackLifecycle] FINAL_SNAPSHOT_CLEARED source=$source")
                    }
                }
            finalPersistenceJob = job
            job.start()
            return job
        }

        /**
         * Restores the last logical audiobook from Room. This never prepares a player or starts
         * playback; the caller must make an explicit play request to do that.
         *
         * @return true when a reconstructable audiobook was restored.
         */
        suspend fun restorePersistedState(): Boolean {
            finalPersistenceJob?.join()
            Timber.i("[PlaybackLifecycle] NOW_PLAYING_RESTORE")
            val repository = trackRepository ?: return false
            val restoredState =
                try {
                    val audiobook = bookRepository.getMostRecentlyPlayed()
                    if (audiobook.id == EMPTY_AUDIOBOOK.id) {
                        null
                    } else {
                        val tracks = repository.getPersistedTracksForAudiobookAsync(audiobook.id)
                        if (tracks.isEmpty()) {
                            null
                        } else {
                            val trackPosition = restoredTrackPosition(audiobook, tracks)
                            val persistedChapters =
                                bookRepository.getPersistedChaptersForBook(
                                    bookId = audiobook.id,
                                    trackIds = tracks.map { it.id }.toSet(),
                                )
                            val normalizedPersistedChapters =
                                persistedChapters
                                    .normalizeCanonical(trackOrder = tracks)
                                    .chapters
                                    .filterTransitionMarkers()
                            val chapters =
                                audiobook.chapters
                                    .normalizeCanonical(trackOrder = tracks)
                                    .chapters
                                    .filterTransitionMarkers()
                                    .ifEmpty {
                                        normalizedPersistedChapters.ifEmpty {
                                            tracks.asChapterList(audiobook.id)
                                        }
                                    }
                            PlaybackState.fromAudiobook(
                                audiobook = audiobook,
                                tracks = tracks,
                                chapters = chapters,
                                startTrackIndex = trackPosition.first,
                                startPositionMs = trackPosition.second,
                            )
                        }
                    }
                } catch (e: Exception) {
                    Timber.e(e, "$TAG: Failed to restore persisted Now Playing state")
                    null
                }

            if (restoredState == null) {
                Timber.d("[PlaybackLifecycle] NOW_PLAYING_RESTORE_FAILED reason=state_unavailable")
                return false
            }

            mutex.withLock {
                if (_state.value.hasMedia) {
                    return@withLock
                }
                publish(restoredState)
            }
            Timber.i(
                "[PlaybackLifecycle] NOW_PLAYING_RESTORE_SUCCESS book=${restoredState.audiobook?.id} " +
                    "track=${restoredState.currentTrack?.id} position=${restoredState.currentTrackPositionMs}",
            )
            Timber.i(
                "[PlaybackRestore] STATE_HYDRATED book=${restoredState.audiobook?.id?.substringAfterLast(':')} " +
                    "track=${restoredState.currentTrack?.id?.substringAfterLast(':')} " +
                    "bookPositionMs=${restoredState.bookPositionMs} " +
                    "chapter=${restoredState.currentChapterIndex} " +
                    "chapterPositionMs=${restoredState.currentChapterPositionMs} " +
                    "chapterDurationMs=${restoredState.currentChapterDurationMs}",
            )
            return true
        }

        private fun restoredTrackPosition(
            audiobook: Audiobook,
            tracks: List<MediaItemTrack>,
        ): Pair<Int, Long> = restoreTrackPositionFromBookPosition(audiobook.progress, tracks)

        // ========================
        // Read-Only Accessors
        // ========================

        /**
         * Returns the current position as a book position (absolute).
         */
        fun getBookPositionMs(): Long = _state.value.bookPositionMs

        /**
         * Returns the current track and position as a pair.
         */
        fun getCurrentTrackPosition(): Pair<Int, Long> {
            val state = _state.value
            return state.currentTrackIndex to state.currentTrackPositionMs
        }

        /**
         * Returns the current chapter, if any.
         */
        fun getCurrentChapter(): Chapter? = _state.value.currentChapter

        /**
         * Returns the current chapter index (0-based), or -1 if none.
         */
        fun getCurrentChapterIndex(): Int = _state.value.currentChapterIndex

        // ========================
        // Chapter Change Listeners
        // ========================

        /**
         * Adds a listener for chapter change events.
         */
        fun addChapterChangeListener(listener: OnChapterChangeListener) {
            chapterChangeListeners.add(listener)
        }

        /**
         * Removes a chapter change listener.
         */
        fun removeChapterChangeListener(listener: OnChapterChangeListener) {
            chapterChangeListeners.remove(listener)
        }

        private fun notifyChapterChangeIfNeeded(
            previousState: PlaybackState,
            newState: PlaybackState,
        ) {
            val previousChapter = previousState.currentChapter
            val newChapter = newState.currentChapter
            val newChapterIndex = newState.currentChapterIndex

            // Compare by chapter identity (startTimeOffset is unique per chapter)
            if (previousChapter?.startTimeOffset != newChapter?.startTimeOffset) {
                Timber.d("$TAG: Chapter changed from ${previousChapter?.title} to ${newChapter?.title}")
                chapterChangeListeners.forEach { listener ->
                    listener.onChapterChanged(previousChapter, newChapter, newChapterIndex)
                }
            }
        }

        // ========================
        // Database Persistence
        // ========================

        private fun scheduleDatabaseWrite(state: PlaybackState) {
            // Check if write is needed
            val lastPersisted = lastPersistedState
            if (lastPersisted != null &&
                !state.hasSignificantPositionChange(lastPersisted, MIN_POSITION_CHANGE_FOR_PERSIST_MS)
            ) {
                return
            }

            // Coalesce updates without repeatedly moving the write deadline. The old
            // implementation cancelled and restarted this delay on every playback tick, so a
            // continuously playing audiobook could remain dirty indefinitely.
            pendingWriteState = state
            if (dbWriteJob?.isActive == true) return

            pendingWriteStartedAtMs = System.currentTimeMillis()
            dbWriteJob =
                scope.launch {
                    try {
                        delay(DB_WRITE_DEBOUNCE_MS)
                        while (true) {
                            val snapshot = pendingWriteState ?: break
                            pendingWriteState = null
                            val persisted =
                                try {
                                    persistStateToDatabaseNow(snapshot)
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    Timber.e(error, "$TAG: Failed to persist coalesced state")
                                    false
                                }
                            if (!persisted) {
                                // Keep the newest failed snapshot available for a later lifecycle
                                // boundary or playback tick instead of permanently losing it.
                                if (pendingWriteState == null) pendingWriteState = snapshot
                                break
                            }

                            if (pendingWriteState == null) break
                            val elapsed = System.currentTimeMillis() - pendingWriteStartedAtMs
                            val remainingBound =
                                (DB_WRITE_MAX_INTERVAL_MS - elapsed).coerceAtLeast(0L)
                            delay(minOf(DB_WRITE_DEBOUNCE_MS, remainingBound))
                        }
                    } finally {
                        pendingWriteStartedAtMs = 0L
                        dbWriteJob = null
                    }
                }
        }

        private fun persistStateToDatabase(
            state: PlaybackState,
            force: Boolean,
        ) {
            if (state.audiobook == null) return

            // Skip if not significant change (unless forced)
            val lastPersisted = lastPersistedState
            if (!force && lastPersisted != null &&
                !state.hasSignificantPositionChange(lastPersisted, MIN_POSITION_CHANGE_FOR_PERSIST_MS)
            ) {
                return
            }

            scope.launch {
                try {
                    persistStateToDatabaseNow(state)
                } catch (e: Exception) {
                    Timber.e(e, "$TAG: Failed to persist state to database")
                }
            }
        }

        /** Performs one ordered, off-main-thread database write for a playback snapshot. */
        private suspend fun persistStateToDatabaseNow(state: PlaybackState): Boolean {
            val audiobook = state.audiobook ?: return false
            return databaseWriteMutex.withLock {
                if (!isPlaybackSnapshotAtLeastAsNew(state.lastUpdatedAtMs, lastPersistedAtMs)) {
                    Timber.w(
                        "$TAG: Ignoring stale playback snapshot " +
                            "updatedAt=${state.lastUpdatedAtMs} persistedAt=$lastPersistedAtMs",
                    )
                    return@withLock false
                }

                // PlaybackState.lastUpdatedAtMs is the event timestamp. Reusing it prevents a
                // delayed older coroutine from receiving a newer wall-clock timestamp and
                // overwriting a later position.
                val persistedAt = state.lastUpdatedAtMs
                val track = state.currentTrack
                val validation =
                    track?.let {
                        ProgressWritePolicy.validate(
                            expectedTrackId = it.id,
                            trackId = it.id,
                            bookId = audiobook.id,
                            trackPositionMs = state.currentTrackPositionMs,
                            trackDurationMs = it.duration,
                            bookPositionMs = state.bookPositionMs,
                            bookDurationMs = state.tracks.getDuration(),
                            provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT,
                        )
                    }
                if (validation == null || !validation.accepted) {
                    ProgressDiagnostics.record(
                        event = "POSITION_WRITE_REJECTED",
                        trackId = track?.id,
                        bookId = audiobook.id,
                        positionMs = state.currentTrackPositionMs,
                        reason = validation?.reason ?: "CURRENT_TRACK_UNAVAILABLE",
                        provenance = ProgressPositionProvenance.RESTORED_SNAPSHOT.name,
                    )
                    return@withLock false
                }
                // Both repositories dispatch their database operations to Dispatchers.IO.
                bookRepository.updateProgress(
                    bookId = audiobook.id,
                    currentTime = persistedAt,
                    progress = state.bookPositionMs,
                )
                trackRepository?.updateTrackProgress(
                        trackProgress = state.currentTrackPositionMs,
                        trackId = track.id,
                        lastViewedAt = persistedAt,
                    )
                lastPersistedAtMs = persistedAt
                lastPersistedState = state
                prefsRepo.nowPlayingWasPlaying = state.isPlaying
                Timber.d(
                    "$TAG: Persisted state - track=${state.currentTrackIndex}, " +
                        "trackPos=${state.currentTrackPositionMs}ms, bookPos=${state.bookPositionMs}ms",
                )
                Timber.i(
                    "[PlaybackLifecycle] NOW_PLAYING_PERSIST book=${audiobook.id} " +
                        "track=${state.currentTrack?.id} position=${state.currentTrackPositionMs} " +
                        "playing=${state.isPlaying}",
                )
                true
            }
        }

        private fun persistPlaybackSpeed(speed: Float) {
            scope.launch {
                try {
                    // Playback speed is stored globally in SharedPreferences
                    prefsRepo.playbackSpeed = speed
                    Timber.d("$TAG: Persisted playback speed: $speed")
                } catch (e: Exception) {
                    Timber.e(e, "$TAG: Failed to persist playback speed")
                }
            }
        }

        // ========================
        // Utility Methods
        // ========================

        /**
         * Updates state atomically using a transform function.
         * Use this for complex state updates that need to read current state.
         *
         * @param transform Function that takes the current state and returns the new state
         */
        suspend fun updateState(transform: (PlaybackState) -> PlaybackState) =
            mutex.withLock {
                val previousState = _state.value
                val newState = transform(previousState)
                publish(newState)

                notifyChapterChangeIfNeeded(previousState, newState)
                scheduleDatabaseWrite(newState)
            }

        /**
         * Performs an action with the current state, ensuring thread safety.
         * Use this when you need to read state and perform related actions atomically.
         */
        suspend fun <T> withState(action: (PlaybackState) -> T): T =
            mutex.withLock {
                action(_state.value)
            }

        private fun publish(newState: PlaybackState) {
            _state.value = newState
            _nowPlaying.value = newState.toNowPlayingState(prefsRepo, downloadedMediaLocator)
        }
    }
