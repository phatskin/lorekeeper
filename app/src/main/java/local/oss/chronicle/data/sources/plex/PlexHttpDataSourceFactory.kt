@file:Suppress("UnsafeOptInUsageError", "SyntheticAccessor")

package local.oss.chronicle.data.sources.plex

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.architecture.PlexRequestContext
import local.oss.chronicle.features.player.ChronicleMediaStructureProbe
import timber.log.Timber

/**
 * Custom HttpDataSource.Factory whose remote credential is supplied by the playback boundary.
 * No global token or route fallback is permitted.
 *
 * @param context Application context for user agent generation
 * @param plexPrefsRepo Repository providing stable client-header identity
 *
 * @see PlexInterceptor for the equivalent pattern used in Retrofit networking
 */
class PlexHttpDataSourceFactory(
    private val context: Context,
    private val plexPrefsRepo: PlexPrefsRepo,
) : HttpDataSource.Factory {
    private val frontRegionCache =
        FrontRegionCacheStore(frontRegionCacheRoot(context))
    /** Active remote request timing context; service-scoped and replaced for each new queue. */
    @Volatile
    var remotePlaybackTiming: RemotePlaybackTiming? = null

    @Volatile
    private var remotePlaybackTrackContexts: Map<String, RemotePlaybackTrackContext> = emptyMap()

    private val contextLock = Any()

    /** Supplies the immutable context already established by the playback boundary. */
    fun setPlaybackRequestContext(
        libraryId: String,
        context: PlexRequestContext,
    ) {
        synchronized(contextLock) {
            cachedRequestContext = context
        }
    }

    fun clearPlaybackRequestContext() {
        synchronized(contextLock) {
            cachedRequestContext = null
        }
    }

    /** Installs trace-only MediaItem identity metadata for the active playback queue. */
    fun setRemotePlaybackTrackContexts(contexts: List<RemotePlaybackTrackContext>) {
        remotePlaybackTrackContexts = contexts.associateBy { requestKey(it.sourceUri) }
    }

    fun clearRemotePlaybackTrackContexts() {
        remotePlaybackTrackContexts = emptyMap()
    }

    @Volatile
    private var cachedRequestContext: PlexRequestContext? = null

    companion object {
        /**
         * Client profile declares what audio formats this app can directly play.
         * Must match the profile in PlexInterceptor for consistency.
         */
        private const val CLIENT_PROFILE_EXTRA =
            "add-direct-play-profile(type=musicProfile&container=mp4,m4a,m4b,mp3,flac,ogg,opus&audioCodec=aac,mp3,flac,vorbis,opus&videoCodec=*&subtitleCodec=*)"
    }

    /**
     * Additional request properties that can be set by callers.
     * Note: These do NOT include the auth token, which comes from the active playback context.
     */
    private val additionalRequestProperties = mutableMapOf<String, String>()

    /**
     * Sets default request properties. This implementation stores them but does NOT
     * include auth tokens here - the active playback context owns token selection.
     */
    override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
        additionalRequestProperties.clear()
        additionalRequestProperties.putAll(defaultRequestProperties)
        return this
    }

    /**
     * Creates a new HttpDataSource using the stable playback context.
     * Called by ExoPlayer for each media source/data-source instance.
     *
     * The context is supplied at the playback boundary and is required for every remote source.
     */
    override fun createDataSource(): HttpDataSource {
        val factory = DefaultHttpDataSource.Factory()

        // Set user agent (static, safe to set once)
        factory.setUserAgent(Util.getUserAgent(context, APP_NAME))

        val requestContext = cachedRequestContext
        Timber.d(
            "[PlaybackDataSource] CREATE scheme=REMOTE contextRequired=true " +
                "contextPresent=${requestContext != null}",
        )
        requestContext
            ?: throw IllegalStateException("Remote Media3 data source requires an explicit PlexRequestContext")
        val authToken = requestContext.credential.value()

        if (BuildConfig.DEBUG) {
            Timber.d(
                "[TokenInjection] PlexHttpDataSourceFactory.createDataSource(): " +
                "tokenPresent=${authToken.isNotEmpty()} (source=playback-request-context), " +
                    "serverId=${requestContext.serverId}",
            )
        }

        // Build header map with FRESH token, merging with any additional properties
        val headers = buildHeaders(authToken)

        // Set headers on the factory
        factory.setDefaultRequestProperties(headers)

        val timingDataSource = TimingHttpDataSource(
            delegate = factory.createDataSource(),
            timing = remotePlaybackTiming,
            trackContexts = remotePlaybackTrackContexts,
        )
        return FrontRegionCacheDataSource(
            upstream = timingDataSource,
            cacheStore = frontRegionCache,
            identityProvider = { dataSpec ->
                val track = remotePlaybackTrackContexts[requestKey(dataSpec.uri.toString())]
                val path = dataSpec.uri.path?.takeIf { it.isNotBlank() } ?: ""
                track?.let {
                    FrontRegionCacheIdentity(
                        accountId = requestContext.accountId,
                        serverId = requestContext.serverId,
                        libraryId = it.libraryId.orEmpty(),
                        trackId = it.trackId,
                        mediaItemId = it.mediaItemId,
                        resourceKey = path,
                        resourceSize = it.resourceSize ?: 0L,
                        resourceUpdatedAt = it.resourceUpdatedAt ?: 0L,
                        durationMs = it.durationMs ?: 0L,
                        container = it.container.orEmpty(),
                    )
                }
            },
            diagnostics = { event, detail ->
                remotePlaybackTiming?.mark(event, detail, deduplicate = false)
            },
        )
    }

    /**
     * Build Plex-required HTTP headers with the current auth token.
     * Must include all headers required by Plex Media Server API.
     */
    private fun buildHeaders(authToken: String): Map<String, String> {
        val headers =
            mutableMapOf(
                "X-Plex-Platform" to "Android",
                "X-Plex-Provides" to "player",
                "X-Plex-Client-Name" to APP_NAME,
                "X-Plex-Client-Identifier" to plexPrefsRepo.uuid,
                "X-Plex-Version" to BuildConfig.VERSION_NAME,
                "X-Plex-Product" to APP_NAME,
                "X-Plex-Platform-Version" to Build.VERSION.RELEASE,
                "X-Plex-Device" to Build.MODEL,
                "X-Plex-Device-Name" to Build.MODEL,
                "X-Plex-Session-Identifier" to plexPrefsRepo.uuid,
                "X-Plex-Client-Profile-Extra" to CLIENT_PROFILE_EXTRA,
            )

        // Only add auth token if non-empty
        if (authToken.isNotEmpty()) {
            headers["X-Plex-Token"] = authToken
        }

        // Merge any additional request properties that were set externally
        headers.putAll(additionalRequestProperties)

        return headers
    }

    private fun requestKey(value: String): String = value.substringBefore('?').substringBefore('#')
}

private fun frontRegionCacheRoot(context: Context): File {
    val baseDirectory =
        usableDirectory(runCatching { context.cacheDir }.getOrNull())
            ?: usableDirectory(runCatching { context.filesDir }.getOrNull())
            ?: File(".")
    return File(baseDirectory, "chronicle_remote_mp4_front")
}

private fun usableDirectory(candidate: File?): File? {
    val path = candidate?.let { runCatching { it.path }.getOrNull() }
    return path?.takeIf { it.isNotBlank() }?.let(::File)
}

/** Adds safe per-open milestones without logging request URLs or headers. */
@SuppressLint("UnsafeOptInUsageError")
internal class TimingHttpDataSource(
    private val delegate: HttpDataSource,
    private val timing: RemotePlaybackTiming?,
    private val trackContexts: Map<String, RemotePlaybackTrackContext> = emptyMap(),
) : HttpDataSource {
    private var requestNumber = 0
    private var openSucceeded = false
    private var firstReadInvocationMarked = false
    private var firstMediaByteMarked = false
    private var eofObserved = false
    private var loadCompleted = false
    private var loadFailed = false
    private var closeMarked = false
    private var trackContext: RemotePlaybackTrackContext? = null
    private var mediaStructureProbe: ChronicleMediaStructureProbe? = null
    private var mediaStructureDiagnosticsDisabled = false
    private var mediaStructureFailureReported = false

    init {
        delegate.addTransferListener(
            object : TransferListener {
                override fun onTransferInitializing(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                ) {
                    timing?.markHttp(
                        requestNumber,
                        "MEDIA3_LOAD_INITIALIZING",
                        transferDetail(dataSpec, isNetwork),
                    )
                }

                override fun onTransferStart(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                ) {
                    timing?.markHttp(
                        requestNumber,
                        "MEDIA3_LOAD_STARTED",
                        transferDetail(dataSpec, isNetwork),
                    )
                }

                override fun onBytesTransferred(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                    bytesTransferred: Int,
                ) = Unit

                override fun onTransferEnd(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                ) {
                    loadCompleted = true
                    timing?.markHttp(
                        requestNumber,
                        "MEDIA3_LOAD_COMPLETED",
                        "bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L}",
                    )
                }
            },
        )
    }

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        requestNumber = timing?.beginHttpRequest() ?: 0
        openSucceeded = false
        firstReadInvocationMarked = false
        firstMediaByteMarked = false
        eofObserved = false
        loadCompleted = false
        loadFailed = false
        closeMarked = false
        trackContext = trackContexts[requestKey(dataSpec.uri.toString())]
        requestDataSpecPosition = dataSpec.position
        mediaStructureDiagnosticsDisabled = false
        mediaStructureFailureReported = false
        mediaStructureProbe =
            timing?.let { remoteTiming ->
                ChronicleMediaStructureProbe(
                    diagnostics = { event, detail ->
                        remoteTiming.markHttp(
                            requestNumber,
                            event,
                            detail,
                            deduplicate = false,
                        )
                    },
                    onAtom = { atom ->
                        remoteTiming.recordMediaStructureAtom(requestNumber, atom)
                    },
                )
            }
        timing?.markHttp(
            requestNumber,
            "REMOTE_HTTP_OPEN_START",
            requestDetail(dataSpec) + contextDetail(trackContext),
        )
        return try {
            val length = delegate.open(dataSpec)
            openSucceeded = true
            timing?.markHttp(requestNumber, "HTTP_STATUS", "status=${delegate.responseCode}")
            timing?.markHttp(
                requestNumber,
                "RESPONSE_HEADERS_COMPLETE",
                responseDetail(length),
            )
            timing?.markHttp(requestNumber, "REMOTE_HTTP_OPEN_COMPLETE")
            length
        } catch (error: IOException) {
            loadFailed = true
            // Do not include the exception message: URL-bearing messages can contain credentials.
            timing?.markHttp(
                requestNumber,
                "REMOTE_HTTP_OPEN_FAILED",
                "error=${error::class.java.simpleName}",
            )
            timing?.markHttp(
                requestNumber,
                "MEDIA3_LOAD_FAILED",
                "error=${error::class.java.simpleName} bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L}",
            )
            throw error
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (!firstReadInvocationMarked) {
            firstReadInvocationMarked = true
            timing?.markHttp(requestNumber, "FIRST_READ_INVOCATION", "requestedLength=$length")
        }
        return try {
            val bytesRead = delegate.read(buffer, offset, length)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                eofObserved = true
                timing?.markHttp(
                    requestNumber,
                    "EOF",
                    "bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L}",
                )
            } else if (bytesRead > 0) {
                timing?.recordHttpBytes(requestNumber, bytesRead)
                acceptMediaStructureSafely(buffer, offset, bytesRead, requestDataSpecPosition)
                if (requestDataSpecPosition <= Long.MAX_VALUE - bytesRead.toLong()) {
                    requestDataSpecPosition += bytesRead.toLong()
                } else {
                    disableMediaStructureDiagnostics(IllegalStateException("position_overflow"))
                }
                if (!firstMediaByteMarked) {
                    firstMediaByteMarked = true
                    timing?.markHttp(
                        requestNumber,
                        "FIRST_MEDIA_BYTE",
                        "bytes=$bytesRead totalBytes=${timing?.httpBytesRead(requestNumber) ?: 0L}",
                    )
                }
            }
            bytesRead
        } catch (error: IOException) {
            loadFailed = true
            timing?.markHttp(
                requestNumber,
                "MEDIA3_LOAD_FAILED",
                "error=${error::class.java.simpleName} bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L}",
            )
            throw error
        }
    }

    override fun getUri() = delegate.uri

    override fun close() {
        if (!closeMarked) {
            closeMarked = true
            finishMediaStructureSafely()
            if (openSucceeded && !loadCompleted && !loadFailed && !eofObserved) {
                timing?.markHttp(
                    requestNumber,
                    "MEDIA3_LOAD_CANCELLED",
                    "reason=closed_before_terminal_event bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L}",
                )
            }
            timing?.markHttp(
                requestNumber,
                "REMOTE_HTTP_CLOSE",
                "bytesRead=${timing?.httpBytesRead(requestNumber) ?: 0L} eof=$eofObserved",
            )
        }
        delegate.close()
    }

    override fun setRequestProperty(
        name: String,
        value: String,
    ) {
        delegate.setRequestProperty(name, value)
    }

    override fun clearRequestProperty(name: String) {
        delegate.clearRequestProperty(name)
    }

    override fun clearAllRequestProperties() {
        delegate.clearAllRequestProperties()
    }

    override fun getResponseCode(): Int = delegate.responseCode

    override fun getResponseHeaders() = delegate.responseHeaders

    private fun requestDetail(dataSpec: DataSpec): String =
        "scheme=${dataSpec.uri.scheme ?: "unknown"} host=${dataSpec.uri.host ?: "unknown"} " +
            "port=${dataSpec.uri.port} pathSegments=${dataSpec.uri.pathSegments.size} " +
            "queryPresent=${!dataSpec.uri.query.isNullOrEmpty()} method=${dataSpec.httpMethodString} " +
            "position=${dataSpec.position} length=${dataSpec.length} " +
            "rangeRequested=${dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET.toLong()} " +
            "byteStart=${dataSpec.position} byteEnd=${requestedByteEnd(dataSpec)}"

    private var requestDataSpecPosition: Long = 0L

    private fun acceptMediaStructureSafely(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        bufferPosition: Long,
    ) {
        if (mediaStructureDiagnosticsDisabled) return
        try {
            mediaStructureProbe?.accept(
                data = buffer,
                offset = offset,
                length = length,
                bufferPosition = bufferPosition,
            )
        } catch (error: Throwable) {
            disableMediaStructureDiagnostics(error)
        }
    }

    private fun finishMediaStructureSafely() {
        if (mediaStructureDiagnosticsDisabled) return
        try {
            mediaStructureProbe?.finish()
        } catch (error: Throwable) {
            disableMediaStructureDiagnostics(error)
        }
    }

    private fun disableMediaStructureDiagnostics(error: Throwable) {
        mediaStructureDiagnosticsDisabled = true
        mediaStructureProbe = null
        if (mediaStructureFailureReported) return
        mediaStructureFailureReported = true
        // This boundary is deliberately limited to the diagnostic call. The delegate read/open
        // paths remain outside it, so real HTTP/DataSource failures are still propagated.
        runCatching {
            timing?.markHttp(
                requestNumber,
                "MEDIA_STRUCTURE_DIAGNOSTIC_FAILED",
                "error=${error.javaClass.simpleName.take(80)} disabled=true",
                deduplicate = false,
            )
        }
    }

    private fun responseDetail(length: Long): String =
        "contentType=${safeContentType()} " +
            "contentLength=${headerValue("Content-Length") ?: length} " +
            "contentRange=${headerValue("Content-Range") ?: "unknown"}"

    private fun safeContentType(): String =
        headerValue("Content-Type")
            ?.substringBefore(';')
            ?.take(80)
            ?: "unknown"

    private fun headerValue(name: String): String? =
        delegate.responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.takeIf { it.length <= 120 }

    private fun transferDetail(dataSpec: DataSpec, isNetwork: Boolean): String =
        "network=$isNetwork position=${dataSpec.position} length=${dataSpec.length}"

    private fun contextDetail(context: RemotePlaybackTrackContext?): String =
        " book=${RemotePlaybackTiming.safeIdentity(context?.bookId)}" +
            " logicalTrack=${RemotePlaybackTiming.safeIdentity(context?.trackId)}" +
            " mediaItem=${RemotePlaybackTiming.safeIdentity(context?.mediaItemId)}" +
            " trackSequenceIndex=${context?.trackSequenceIndex ?: "unknown"}" +
            " requestedAbsoluteBookPositionMs=${context?.requestedAbsoluteBookPositionMs ?: "unknown"}" +
            " requestedTrackRelativePositionMs=${context?.requestedTrackRelativePositionMs ?: "unknown"}" +
            " canonicalChapter=${context?.canonicalChapterId ?: "unknown"}" +
            " canonicalChapterIndex=${context?.canonicalChapterIndex ?: "unknown"}" +
            " requestedChapterRelativePositionMs=${context?.requestedChapterRelativePositionMs ?: "unknown"}"

    private fun requestedByteEnd(dataSpec: DataSpec): String =
        if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            "unknown"
        } else {
            (dataSpec.position + dataSpec.length - 1).coerceAtLeast(dataSpec.position).toString()
        }

    private fun requestKey(value: String): String = value.substringBefore('?').substringBefore('#')
}
