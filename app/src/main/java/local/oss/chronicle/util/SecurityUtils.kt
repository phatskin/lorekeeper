package local.oss.chronicle.util

/**
 * Security utilities for safe handling of sensitive data in logging and debugging.
 */
object SecurityUtils {
    private val sensitiveUrlParameter =
        Regex("(?i)([?&](?:X-Plex-Token|access_token|auth_token|token|authorization)=)[^&#\\s]+")

    /** Redacts authentication query values before a URL is written to diagnostics. */
    fun redactSensitiveUrl(value: String): String =
        sensitiveUrlParameter.replace(value) { match -> "${match.groupValues[1]}<redacted>" }
}
