package local.oss.chronicle.features.player

import javax.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import local.oss.chronicle.injection.scopes.ServiceScope

/** Service-scoped source state for future source-aware recovery and current diagnostics. */
@ServiceScope
class PlaybackSourceRegistry
    @Inject
    constructor() {
        private val sources = ConcurrentHashMap<String, PlaybackSource>()

        @Volatile
        var currentRequestId: Long? = null
            private set

        @Volatile
        var currentRequestWasRestored: Boolean = false
            private set

        @Volatile
        private var restoredReadyLogged = false

        @Volatile
        private var restoredStartedLogged = false

        fun replace(
            plan: PlaybackSourcePlan,
            restored: Boolean = false,
        ) {
            sources.clear()
            plan.entries.forEach { entry -> sources[entry.track.id] = entry.source }
            currentRequestId = plan.requestId
            currentRequestWasRestored = restored
            restoredReadyLogged = false
            restoredStartedLogged = false
        }

        fun sourceFor(trackId: String): PlaybackSource? = sources[trackId]

        fun markRestoredReadyLogged(): Boolean {
            if (!currentRequestWasRestored || restoredReadyLogged) return false
            restoredReadyLogged = true
            return true
        }

        fun markRestoredStartedLogged(): Boolean {
            if (!currentRequestWasRestored || restoredStartedLogged) return false
            restoredStartedLogged = true
            return true
        }

        fun clear() {
            sources.clear()
            currentRequestId = null
            currentRequestWasRestored = false
            restoredReadyLogged = false
            restoredStartedLogged = false
        }
    }
