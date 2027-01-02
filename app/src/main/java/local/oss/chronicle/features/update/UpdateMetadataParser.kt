package local.oss.chronicle.features.update

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

object UpdateMetadataParser {
    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    private val metadataAdapter = moshi.adapter(ReleaseMetadataJson::class.java)
    private val releaseAdapter = moshi.adapter(GithubReleaseJson::class.java)

    fun parse(metadataJson: String, releaseJson: String): UpdateRelease? {
        return try {
            val metadata = metadataAdapter.fromJson(metadataJson) ?: return null
            val release = releaseAdapter.fromJson(releaseJson) ?: return null
            val version = metadata.version?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val versionCode = metadata.versionCode?.takeIf { it >= 0 } ?: return null
            val packageId = metadata.packageId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val apkFilename = metadata.apkFilename?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val apkUrl = release.assets.firstOrNull { it.name == apkFilename }
                ?.browserDownloadUrl
                ?.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?: return null
            val releaseUrl = release.htmlUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
                ?: return null
            UpdateRelease(
                version = version,
                versionCode = versionCode,
                releaseChannel = metadata.releaseChannel ?: "UNKNOWN",
                packageId = packageId,
                apkSizeBytes = (metadata.apkSizeBytes ?: 0L).coerceAtLeast(0L),
                releaseDate = release.publishedAt?.takeIf { it.isNotBlank() },
                releaseNotes = release.body?.trim().orEmpty(),
                releaseUrl = releaseUrl,
                downloadUrl = apkUrl,
            )
        } catch (_: Exception) {
            null
        }
    }
}

@JsonClass(generateAdapter = false)
private data class ReleaseMetadataJson(
    val version: String? = null,
    val versionCode: Int? = null,
    val releaseChannel: String? = null,
    val packageId: String? = null,
    val apkFilename: String? = null,
    val apkSizeBytes: Long? = null,
)
@JsonClass(generateAdapter = false)
private data class GithubReleaseJson(
    @Json(name = "published_at") val publishedAt: String? = null,
    @Json(name = "html_url") val htmlUrl: String? = null,
    val body: String? = null,
    val assets: List<GithubAssetJson> = emptyList(),
)
@JsonClass(generateAdapter = false)
private data class GithubAssetJson(
    val name: String = "",
    @Json(name = "browser_download_url") val browserDownloadUrl: String? = null,
)
