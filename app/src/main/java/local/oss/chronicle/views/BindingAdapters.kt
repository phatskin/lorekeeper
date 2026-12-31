@file:Suppress("DEPRECATION")

package local.oss.chronicle.views

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import androidx.databinding.BindingAdapter
import com.facebook.cache.common.CacheKey
import com.facebook.drawee.backends.pipeline.Fresco
import com.facebook.drawee.generic.GenericDraweeHierarchy
import com.facebook.drawee.view.DraweeView
import com.facebook.imagepipeline.request.ImageRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import local.oss.chronicle.R
import local.oss.chronicle.application.Injector
import local.oss.chronicle.features.download.DownloadState
import timber.log.Timber

@BindingAdapter(value = ["srcRounded", "serverConnected", "libraryId"], requireAll = false)
fun bindImageRounded(
    draweeView: DraweeView<GenericDraweeHierarchy>,
    src: String?,
    serverConnected: Boolean,
    libraryId: String?,
) {
    if ((draweeView.context as Activity).isDestroyed) {
        return
    }

    val requestKey = "${libraryId.orEmpty()}|${src.orEmpty()}"
    val previousKey = draweeView.getTag(R.id.artwork_request_key) as? String
    val requestInFlight = draweeView.getTag(R.id.artwork_request_in_flight) == true
    if (previousKey == requestKey && (draweeView.controller != null || requestInFlight)) return
    if (previousKey != requestKey) {
        // A recycled holder must never retain another book's cover while its new request resolves.
        draweeView.controller = null
        draweeView.setTag(R.id.artwork_request_key, requestKey)
    }
    draweeView.setTag(R.id.artwork_request_in_flight, true)

    val config = Injector.get().plexConfig()

    CoroutineScope(Dispatchers.Main).launch {
        try {
            val resolvedLibraryId = libraryId
                ?: Injector.get().libraryRepository().getActiveLibrary()?.id
                ?: return@launch
            val url = config.makeThumbUriForLibrary(src ?: "", resolvedLibraryId) ?: return@launch
            if (draweeView.getTag(R.id.artwork_request_key) != requestKey) return@launch
            val request = ImageRequest.fromUri(url)
            val controller =
                Fresco.newDraweeControllerBuilder()
                    .setImageRequest(request)
                    .setOldController(draweeView.controller)
                    .build()
            draweeView.controller = controller
        } catch (e: Exception) {
            Timber.e(e, "Failed to load context-scoped thumbnail for libraryId=$libraryId")
        } finally {
            if (draweeView.getTag(R.id.artwork_request_key) == requestKey) {
                draweeView.setTag(R.id.artwork_request_in_flight, false)
            }
        }
    }
}

/**
 * A [CacheKey] which uses the query (everything after ?) in the URL as the key,
 * as opposed to the entire URL, so that caching will work regardless of the route
 * connecting the user to the server
 */
class UrlQueryCacheKey(private val url: Uri?) : CacheKey {
    override fun containsUri(uri: Uri): Boolean {
        return uri.query?.contains(url?.query ?: "") ?: false
    }

    // Seems to be primarily used for debugging
    override fun getUriString() = url?.query ?: ""

    override fun isResourceIdForDebugging() = false

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as UrlQueryCacheKey

        return url?.query == other.url?.query
    }

    override fun hashCode(): Int {
        return url?.query?.hashCode() ?: 0
    }

    override fun toString(): String {
        return "UrlQueryCacheKey(${url.safeCacheLogDescription()})"
    }
}

/** Deliberately omits the query string because it may contain Plex credentials. */
private fun Uri?.safeCacheLogDescription(): String =
    "host=${this?.host ?: "unknown"} path=${this?.path ?: "unknown"} " +
        "queryPresent=${!this?.query.isNullOrEmpty()}"

// NOTE: this will not work for Android versions HoneyComb and below, and DataBinding overrides the
// tag set on all outermost layouts in a data bound layout xml
@RequiresApi(Build.VERSION_CODES.ICE_CREAM_SANDWICH)
@BindingAdapter("specialTag")
fun bindTag(
    view: View,
    o: Any,
) {
    view.tag = o
}

@BindingAdapter("rainbowActivity")
fun bindRainbowActivity(
    view: RainbowActivityBar,
    active: Boolean?,
) {
    view.setActivityActive(active == true)
}

@BindingAdapter("downloadState")
fun bindDownloadState(
    view: DownloadProgressFillView,
    state: DownloadState?,
) {
    view.setDownloadState(state)
}

@BindingAdapter("downloadState")
fun bindDownloadStateLabel(
    view: DownloadStateView,
    state: DownloadState?,
) {
    view.setDownloadState(state)
}
