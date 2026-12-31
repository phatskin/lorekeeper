package local.oss.chronicle.data.sources.plex

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-local ordering guard for remote progress and scrobble mutations.
 *
 * WorkManager remains the durable retry mechanism. This coordinator closes the gap where a
 * replacement worker can start while an older worker is still inside an HTTP call. Keys are
 * library-scoped so two Plex libraries/accounts cannot serialize against one another by accident.
 */
object ProgressWriteCoordinator {
    private val nextOrderingId = AtomicLong(System.currentTimeMillis())
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val latestOrderingByKey = ConcurrentHashMap<String, Long>()

    fun key(libraryId: String, trackId: String): String = "$libraryId|$trackId"

    fun key(
        serverId: String,
        accountId: String,
        libraryId: String,
        trackId: String,
    ): String = ProgressSyncIdentity.key(serverId, accountId, libraryId, trackId)

    fun bookKey(libraryId: String, bookId: String): String = "$libraryId|book:$bookId"

    fun bookKey(
        serverId: String,
        accountId: String,
        libraryId: String,
        bookId: String,
    ): String = "plex-book|$serverId|$accountId|$libraryId|$bookId"

    fun nextOrderingId(): Long = nextOrderingId.incrementAndGet()

    fun markQueued(
        key: String,
        orderingId: Long,
    ): Long? = latestOrderingByKey.put(key, orderingId)

    fun current(key: String): Long? = latestOrderingByKey[key]

    fun clearIfLatest(
        key: String,
        orderingId: Long,
    ) {
        latestOrderingByKey.remove(key, orderingId)
    }

    /** A missing in-memory value is possible after process restart; WorkManager then owns order. */
    fun isLatest(
        key: String,
        orderingId: Long,
    ): Boolean = latestOrderingByKey[key]?.let { it == orderingId } ?: true

    suspend fun <T> withLock(
        key: String,
        block: suspend () -> T,
    ): T {
        val mutex = locks.getOrPut(key) { Mutex() }
        return mutex.withLock { block() }
    }
}
