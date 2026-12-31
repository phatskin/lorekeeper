package local.oss.chronicle.features.player

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates MediaSession playback requests that can describe one user action.
 *
 * Android Auto commonly sends prepare followed by play. Both callbacks used to
 * launch an independent [AudiobookMediaSessionCallback] startup, which allowed
 * the shared track state to receive the same auto-rewind twice. This class keeps
 * that pairing explicit and makes the rewind claim idempotent.
 */
class PlaybackStartCoordinator(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val preparePlayJoinWindowMs: Long = DEFAULT_PREPARE_PLAY_JOIN_WINDOW_MS,
) {
    enum class Trigger {
        MEDIA_SESSION_PREPARE,
        MEDIA_SESSION_PLAY,
        RESTORE,
        INTERNAL_RETRY,
    }

    data class RequestKey(
        val bookId: String,
        val trackId: String,
        val startOffsetMs: Long,
    )

    class Session internal constructor(
        val logicalStartId: Long,
        val key: RequestKey,
        val trigger: Trigger,
        wantsPlayWhenReady: Boolean,
        val createdAtMs: Long,
    ) {
        private val playWhenReady = AtomicBoolean(wantsPlayWhenReady)
        private val rewindClaimed = AtomicBoolean(false)

        @Volatile
        var requestId: Long? = null

        @Volatile
        var completed: Boolean = false

        fun requestPlay() {
            playWhenReady.set(true)
        }

        fun shouldPlayWhenReady(): Boolean = playWhenReady.get()

        internal fun claimAutoRewind(): Boolean = rewindClaimed.compareAndSet(false, true)
    }

    data class RequestResult(
        val session: Session,
        val created: Boolean,
        val joined: Boolean,
        val superseded: Session?,
    )

    private var nextLogicalStartId = 0L
    private var activeSession: Session? = null

    @Synchronized
    fun request(
        key: RequestKey,
        trigger: Trigger,
        wantsPlayWhenReady: Boolean,
    ): RequestResult {
        val now = nowMs()
        val current = activeSession
        val canJoin =
            current != null &&
                current.key == key &&
                (current.completed.not() ||
                    (current.trigger == Trigger.MEDIA_SESSION_PREPARE &&
                        trigger == Trigger.MEDIA_SESSION_PLAY &&
                        now - current.createdAtMs <= preparePlayJoinWindowMs))

        if (canJoin) {
            if (wantsPlayWhenReady) current!!.requestPlay()
            return RequestResult(
                session = current!!,
                created = false,
                joined = true,
                superseded = null,
            )
        }

        val newSession =
            Session(
                logicalStartId = ++nextLogicalStartId,
                key = key,
                trigger = trigger,
                wantsPlayWhenReady = wantsPlayWhenReady,
                createdAtMs = now,
            )
        activeSession = newSession
        return RequestResult(
            session = newSession,
            created = true,
            joined = false,
            superseded = current,
        )
    }

    @Synchronized
    fun isCurrent(session: Session): Boolean = activeSession === session

    /** Claims the one automatic rewind allowed for this logical start. */
    fun claimAutoRewind(session: Session, savedProgressRequested: Boolean): Boolean =
        savedProgressRequested && isCurrent(session) && session.claimAutoRewind()

    @Synchronized
    fun complete(session: Session) {
        session.completed = true
    }

    companion object {
        const val DEFAULT_PREPARE_PLAY_JOIN_WINDOW_MS = 5_000L
    }
}
