package local.oss.chronicle.architecture

import local.oss.chronicle.BuildConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-only counters for architecture migration characterization.
 *
 * The object is deliberately local-process state. It is disabled in release builds, emits no
 * network telemetry, and is resettable by tests or a debug session.
 */
object MigrationBaselineCounters {
    enum class Key {
        PLEX_CONNECTION_ATTEMPTS,
        CONNECTION_CANDIDATE_PROBES,
        CONNECTION_RESOLVER_REQUESTS,
        UNKNOWN_RESOLVER_REQUESTS,
        PLAYBACK_SOURCE_DECISIONS,
        PLAYER_QUEUE_BUILDS,
        LOCAL_FILE_LOOKUPS,
        ARTWORK_ROUTE_RESOLUTIONS,
        PROGRESS_SYNC_SCHEDULES,
        RECONNECT_REQUESTS,
        AUTHORITATIVE_CONNECTION_REQUESTS,
        AUTHORITATIVE_CONNECTION_ATTEMPTS,
        SHARED_CONNECTION_REQUESTS,
        CONNECTION_ROUTE_REUSES,
        CONNECTION_ROUTE_INVALIDATIONS,
    }

    private val counters = ConcurrentHashMap<Key, AtomicLong>()

    fun increment(key: Key) {
        if (!BuildConfig.DEBUG) return
        counters.getOrPut(key) { AtomicLong() }.incrementAndGet()
    }

    fun value(key: Key): Long =
        if (BuildConfig.DEBUG) counters[key]?.get() ?: 0L else 0L

    fun snapshot(): Map<Key, Long> =
        if (BuildConfig.DEBUG) {
            Key.entries.associateWith(::value)
        } else {
            emptyMap()
        }

    fun reset() {
        if (BuildConfig.DEBUG) counters.clear()
    }
}
