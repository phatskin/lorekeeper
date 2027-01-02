package local.oss.chronicle.features.update

data class UpdateRelease(
    val version: String,
    val versionCode: Int,
    val releaseChannel: String,
    val packageId: String,
    val apkSizeBytes: Long,
    val releaseDate: String?,
    val releaseNotes: String,
    val releaseUrl: String,
    val downloadUrl: String,
)
sealed class UpdateCheckResult {
    data class Available(val release: UpdateRelease) : UpdateCheckResult()
    data object NoUpdate : UpdateCheckResult()
    data class Failed(val reason: UpdateFailureReason) : UpdateCheckResult()
}

enum class UpdateFailureReason {
    NETWORK,
    RATE_LIMITED,
    MALFORMED_METADATA,
    INCOMPATIBLE_RELEASE,
}

data class CachedUpdate(
    val release: UpdateRelease,
    val checkedAtMs: Long,
)
