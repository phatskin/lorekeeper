package local.oss.chronicle.features.update

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

interface UpdateTransport {
    suspend fun get(url: String): HttpResponse
}
data class HttpResponse(val statusCode: Int, val body: String)

class UrlConnectionUpdateTransport @Inject constructor() : UpdateTransport {
    override suspend fun get(url: String): HttpResponse = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Lorekeeper/${BuildConfig.VERSION_NAME}")
        }
        try {
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            HttpResponse(connection.responseCode, body)
        } finally {
            connection.disconnect()
        }
    }
}
@Singleton
class UpdateRepository @Inject constructor(
    context: Context,
    private val transport: UpdateTransport,
) {
    private val preferences: SharedPreferences =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    suspend fun checkForUpdates(force: Boolean = false): UpdateCheckResult {
        val cached = cachedUpdate()
        if (!force && cached != null && System.currentTimeMillis() - cached.checkedAtMs < REFRESH_INTERVAL_MS) {
            return eligibleResult(cached.release)
        }
        return runCatching {
            val releasesResponse = transport.get(RELEASES_URL)
            when {
                releasesResponse.statusCode == 403 || releasesResponse.statusCode == 429 ->
                    UpdateCheckResult.Failed(UpdateFailureReason.RATE_LIMITED)
                releasesResponse.statusCode !in 200..299 ->
                    UpdateCheckResult.Failed(UpdateFailureReason.NETWORK)
                else -> fetchBestRelease(releasesResponse.body)
            }
        }.getOrElse {
            Timber.w(it, "Update check failed")
            UpdateCheckResult.Failed(UpdateFailureReason.NETWORK)
        }.also { result ->
            if (result is UpdateCheckResult.Available) {
                cache(result.release)
            } else if (result is UpdateCheckResult.NoUpdate) {
                preferences.edit { putLong(KEY_LAST_CHECKED_AT, System.currentTimeMillis()) }
            }
        }
    }

    fun cachedUpdate(): CachedUpdate? {
        val json = preferences.getString(KEY_CACHED_RELEASE, null) ?: return null
        val release = runCatching { releaseFromJson(JSONObject(json)) }.getOrNull() ?: return null
        return CachedUpdate(release, preferences.getLong(KEY_LAST_CHECKED_AT, 0L))
    }

    fun isAcknowledged(versionCode: Int): Boolean =
        preferences.getInt(KEY_ACKNOWLEDGED_VERSION, -1) == versionCode

    fun acknowledge(versionCode: Int) {
        preferences.edit { putInt(KEY_ACKNOWLEDGED_VERSION, versionCode) }
    }

    private suspend fun fetchBestRelease(releasesJson: String): UpdateCheckResult {
        val releases = runCatching { JSONArray(releasesJson) }.getOrNull()
            ?: return UpdateCheckResult.Failed(UpdateFailureReason.MALFORMED_METADATA)
        val candidates = (0 until releases.length())
            .mapNotNull { releases.optJSONObject(it) }
            .filter { !it.optBoolean("draft", true) }
            .sortedByDescending { it.optString("published_at") }

        var sawCompatibleRelease = false
        var sawMalformedCompatibleRelease = false
        for (releaseJson in candidates) {
            val assets = releaseJson.optJSONArray("assets") ?: continue
            val metadataAsset = (0 until assets.length())
                .asSequence()
                .mapNotNull { assets.optJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".json", ignoreCase = true) }
                ?: continue
            val metadataUrl = metadataAsset.optString("browser_download_url")
                .takeIf { it.startsWith("https://", ignoreCase = true) } ?: continue
            val metadataResponse = transport.get(metadataUrl)
            if (metadataResponse.statusCode !in 200..299) continue
            val parsed = UpdateMetadataParser.parse(metadataResponse.body, releaseJson.toString())
            if (parsed == null) {
                sawMalformedCompatibleRelease = true
                continue
            }
            if (!isCompatiblePackage(parsed.packageId)) continue
            sawCompatibleRelease = true
            cache(parsed)
            if (UpdateEligibility.isNewer(BuildConfig.VERSION_CODE, parsed.versionCode)) {
                return UpdateCheckResult.Available(parsed)
            }
        }
        return if (sawMalformedCompatibleRelease && !sawCompatibleRelease) {
            UpdateCheckResult.Failed(UpdateFailureReason.MALFORMED_METADATA)
        } else {
            UpdateCheckResult.NoUpdate
        }
    }

    private fun eligibleResult(release: UpdateRelease): UpdateCheckResult =
        if (isCompatiblePackage(release.packageId) && UpdateEligibility.isNewer(BuildConfig.VERSION_CODE, release.versionCode)) {
            UpdateCheckResult.Available(release)
        } else {
            UpdateCheckResult.NoUpdate
        }

    private fun isCompatiblePackage(packageId: String): Boolean =
        UpdateEligibility.isCompatiblePackage(BuildConfig.APPLICATION_ID, packageId, BuildConfig.DEBUG)

    private fun cache(release: UpdateRelease) {
        preferences.edit {
            putString(KEY_CACHED_RELEASE, releaseToJson(release).toString())
            putLong(KEY_LAST_CHECKED_AT, System.currentTimeMillis())
        }
    }

    private fun releaseToJson(release: UpdateRelease) = JSONObject().apply {
        put("version", release.version)
        put("versionCode", release.versionCode)
        put("releaseChannel", release.releaseChannel)
        put("packageId", release.packageId)
        put("apkSizeBytes", release.apkSizeBytes)
        put("releaseDate", release.releaseDate)
        put("releaseNotes", release.releaseNotes)
        put("releaseUrl", release.releaseUrl)
        put("downloadUrl", release.downloadUrl)
    }

    private fun releaseFromJson(json: JSONObject) = UpdateRelease(
        version = json.getString("version"),
        versionCode = json.getInt("versionCode"),
        releaseChannel = json.optString("releaseChannel", "UNKNOWN"),
        packageId = json.getString("packageId"),
        apkSizeBytes = json.optLong("apkSizeBytes", 0L),
        releaseDate = json.optString("releaseDate").takeIf { it.isNotBlank() },
        releaseNotes = json.optString("releaseNotes"),
        releaseUrl = json.getString("releaseUrl"),
        downloadUrl = json.getString("downloadUrl"),
    )

    companion object {
        const val REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1_000L
        const val RELEASES_URL = "https://api.github.com/repos/phatskin/lorekeeper/releases?per_page=20"
        const val PUBLIC_PACKAGE_ID = "com.phatskin.lorekeeper"
        private const val PREFERENCES_NAME = "lorekeeper_updates"
        private const val KEY_CACHED_RELEASE = "cached_release"
        private const val KEY_LAST_CHECKED_AT = "last_checked_at"
        private const val KEY_ACKNOWLEDGED_VERSION = "acknowledged_version_code"
    }
}
