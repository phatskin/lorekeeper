package local.oss.chronicle.features.player

/**
 * Separates Chronicle's own phone-side MediaBrowser from external media clients.
 *
 * The phone UI and Android Auto intentionally share MediaPlayerService, but the Android Auto
 * opt-in must only gate external clients. Package and UID matching is deliberately exact so this
 * policy cannot turn an arbitrary caller into a trusted phone connection.
 */
internal object MediaBrowserAccessPolicy {
    fun isOwnPhoneClient(
        clientPackageName: String,
        clientUid: Int,
        ownPackageName: String,
        ownUid: Int,
    ): Boolean =
        clientPackageName == ownPackageName && clientUid == ownUid

    fun allowsBrowserAccess(
        isOwnPhoneClient: Boolean,
        isClientLegal: Boolean,
        allowAuto: Boolean,
    ): Boolean = isClientLegal && (isOwnPhoneClient || allowAuto)
}
