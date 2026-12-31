package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.model.PlexLibrary
import local.oss.chronicle.data.model.ServerModel
import local.oss.chronicle.data.sources.plex.model.PlexUser
import javax.inject.Inject

/** A non-persisted implementation of [PlexPrefsRepo] */
class FakePlexPrefsRepo
    @Inject
    constructor() : PlexPrefsRepo {
        override var accountAuthToken: String = ""

        override var user: PlexUser? = null

        override var library: PlexLibrary? = null

        override var server: ServerModel? = null

        override var serverAccountId: String? = null
        override var serverLastKnownGoodUri: String? = null
        override var serverLastKnownGoodAt: Long? = null

        override var oAuthTempId: Long = 0L
        override var serverListLastRefreshed: Long = 0L
        override val uuid: String = ""

        override fun clear() {
            accountAuthToken = ""
            user = null
            library = null
            server = null
            serverAccountId = null
            serverLastKnownGoodUri = null
            serverLastKnownGoodAt = null
            oAuthTempId = 0L
            serverListLastRefreshed = 0L
        }

    }
