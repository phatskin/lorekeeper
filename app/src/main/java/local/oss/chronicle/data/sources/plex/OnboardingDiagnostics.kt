package local.oss.chronicle.data.sources.plex

import timber.log.Timber

/** Structured onboarding milestones. Values are deliberately credential- and address-free. */
object OnboardingDiagnostics {
    fun authStart() = log("AUTH_START")

    fun authResult(success: Boolean, reason: String? = null) =
        log("AUTH_RESULT success=$success${reason?.let { " reason=${safeReason(it)}" } ?: ""}")

    fun callbackReceived() = log("CALLBACK_RECEIVED")

    fun accountReady() = log("ACCOUNT_READY")

    fun serverDiscoveryStart() = log("SERVER_DISCOVERY_START")

    fun serverDiscoveryResult(count: Int) = log("SERVER_DISCOVERY_RESULT count=$count")

    fun serverState(state: String, count: Int? = null, reason: String? = null) {
        val details = mutableListOf<String>()
        count?.let { details += "count=$it" }
        reason?.let { details += "reason=${safeReason(it)}" }
        log("SERVER_STATE state=$state${if (details.isEmpty()) "" else " ${details.joinToString(" ")}"}")
    }

    fun serverSelected() = log("SERVER_SELECTED")

    fun libraryDiscoveryStart() = log("LIBRARY_DISCOVERY_START")

    fun libraryDiscoveryResult(count: Int) = log("LIBRARY_DISCOVERY_RESULT count=$count")

    fun libraryStateError(reason: String) = log("LIBRARY_STATE state=ERROR reason=${safeReason(reason)}")

    private fun log(message: String) = Timber.i("[Onboarding] $message")

    private fun safeReason(value: String): String =
        value
            .uppercase()
            .replace(Regex("[^A-Z0-9_\\-]"), "_")
            .take(64)
}
