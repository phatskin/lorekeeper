package local.oss.chronicle.features.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.R
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UpdateCoordinator @Inject constructor(
    private val repository: UpdateRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activityCount = 0
    private var sessionActive = false
    private var automaticNotificationShown = false
    private var visibleRelease: UpdateRelease? = null
    private var attachedBar: UpdateNotificationBar? = null
    private var newSessionJob: Job? = null

    fun attach(bar: UpdateNotificationBar, context: Context) {
        attachedBar = bar
        visibleRelease?.let { release ->
            bar.show(release, { showDetails(context, release, true) }, { dismiss(release) }, { hideAutomatic(release) })
        }
    }

    fun onActivityStarted(context: Context) {
        newSessionJob?.cancel()
        if (activityCount++ == 0 && !sessionActive) {
            sessionActive = true
            automaticNotificationShown = false
            scope.launch {
                when (val result = repository.checkForUpdates(force = false)) {
                    is UpdateCheckResult.Available -> maybeShow(context, result.release)
                    else -> Timber.d("No eligible application update: $result")
                }
            }
        }
    }

    fun onActivityStopped() {
        activityCount = (activityCount - 1).coerceAtLeast(0)
        if (activityCount == 0) {
            newSessionJob = scope.launch {
                delay(500L)
                if (activityCount == 0) {
                    sessionActive = false
                    visibleRelease = null
                    attachedBar?.hide()
                }
            }
        }
    }

    fun manualCheck(context: Context, onFinished: (UpdateCheckResult) -> Unit = {}) {
        scope.launch {
            val result = repository.checkForUpdates(force = true)
            if (result is UpdateCheckResult.Available) maybeShow(context, result.release)
            onFinished(result)
        }
    }

    private fun maybeShow(context: Context, release: UpdateRelease) {
        if (automaticNotificationShown || repository.isAcknowledged(release.versionCode)) return
        automaticNotificationShown = true
        visibleRelease = release
        attachedBar?.show(release, { showDetails(context, release, true) }, { dismiss(release) }, { hideAutomatic(release) })
    }

    private fun hideAutomatic(release: UpdateRelease) {
        if (visibleRelease?.versionCode == release.versionCode) {
            visibleRelease = null
            attachedBar?.hide()
        }
    }

    private fun dismiss(release: UpdateRelease) {
        repository.acknowledge(release.versionCode)
        hideAutomatic(release)
    }

    private fun showDetails(context: Context, release: UpdateRelease, acknowledge: Boolean) {
        if (acknowledge) dismiss(release)
        UpdateDetailsDialog.show(context, release)
    }
}
object UpdateDetailsDialog {
    fun show(context: Context, release: UpdateRelease) {
        val size = if (release.apkSizeBytes > 0) {
            String.format(java.util.Locale.US, "%.1f MB", release.apkSizeBytes / 1_000_000.0)
        } else {
            context.getString(R.string.update_size_unknown)
        }
        val date = release.releaseDate ?: context.getString(R.string.update_date_unknown)
        val notes = release.releaseNotes.ifBlank { context.getString(R.string.update_notes_unavailable) }
        val message = context.getString(
            R.string.update_details_message,
            BuildConfig.VERSION_NAME,
            release.version,
            date,
            size,
            notes,
        )
        androidx.appcompat.app.AlertDialog.Builder(context)
            .setTitle(R.string.update_details_title)
            .setMessage(message)
            .setNegativeButton(R.string.update_view_release) { _, _ -> open(context, release.releaseUrl) }
            .setPositiveButton(R.string.update_download) { _, _ -> open(context, release.downloadUrl) }
            .setOnDismissListener { }
            .show()
    }

    private fun open(context: Context, url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }.onFailure {
            Toast.makeText(context, R.string.update_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
