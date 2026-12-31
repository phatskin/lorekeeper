package local.oss.chronicle.data.sources.plex

import android.annotation.SuppressLint
import android.content.Context
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import local.oss.chronicle.features.player.ChronicleMediaStructureProbe
import local.oss.chronicle.features.player.PlaybackStartTiming
import timber.log.Timber
import java.util.Locale

data class LocalPlaybackTraceContext(
    val bookId: String?,
    val trackId: String?,
    val mediaItemId: String?,
    val trackSequenceIndex: Int?,
)

/**
 * Selects the data source from the URI being opened, without eagerly creating the remote factory.
 *
 * [DefaultDataSource.Factory] eagerly creates its base factory's data source. Passing the
 * Plex-aware HTTP factory as that base therefore made local `file://` playback require a Plex
 * request context before Media3 had inspected the URI. This boundary keeps local schemes on
 * Media3's local path and invokes the Plex factory only for HTTP/HTTPS.
 */
@SuppressLint("UnsafeOptInUsageError")
class SchemeAwarePlaybackDataSourceFactory(
    context: Context,
    private val remoteFactory: HttpDataSource.Factory,
    localFactory: DataSource.Factory = DefaultDataSource.Factory(context),
    private val localTiming: PlaybackStartTiming? = null,
    private val localTraceContexts: Map<String, LocalPlaybackTraceContext> = emptyMap(),
) : DataSource.Factory {
    private val localFactory = localFactory

    override fun createDataSource(): DataSource =
        SchemeAwarePlaybackDataSource(localFactory, remoteFactory, localTiming, localTraceContexts)
}

@SuppressLint("UnsafeOptInUsageError")
internal class SchemeAwarePlaybackDataSource(
    private val localFactory: DataSource.Factory,
    private val remoteFactory: HttpDataSource.Factory,
    private val localTiming: PlaybackStartTiming? = null,
    private val localTraceContexts: Map<String, LocalPlaybackTraceContext> = emptyMap(),
) : DataSource {
    private var delegate: DataSource? = null
    private val transferListeners = mutableListOf<TransferListener>()
    private var openSequence = 0
    private var dataSpec: DataSpec? = null
    private var openedLength = 0L
    private var currentPosition = 0L
    private var bytesRead = 0L
    private var firstRead = false
    private var firstMediaBytes = false
    private var reachedEof = false
    private var nextProgressMilestone = 1L * 1024L * 1024L
    private var traceContext: LocalPlaybackTraceContext? = null
    private var structureProbe: ChronicleMediaStructureProbe? = null
    private var structureDiagnosticsDisabled = false
    private var structureFailureReported = false

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        check(delegate == null) { "Playback data source cannot be reopened" }
        val scheme = dataSpec.uri.scheme?.lowercase(Locale.US)
        val isRemote = scheme == "http" || scheme == "https"
        if (!isRemote) {
            openSequence += 1
            this.dataSpec = dataSpec
            currentPosition = dataSpec.position
            bytesRead = 0L
            firstRead = false
            firstMediaBytes = false
            reachedEof = false
            nextProgressMilestone = 1L * 1024L * 1024L
            traceContext = localTraceContexts[dataSpec.uri.toString()]
            structureDiagnosticsDisabled = false
            structureFailureReported = false
            structureProbe = ChronicleMediaStructureProbe(diagnostics = { event, detail ->
                localTiming?.mark(event, localDetail(detail.orEmpty()))
            })
            localTiming?.mark(
                "LOCAL_DATASOURCE_OPEN_START",
                localDetail("scheme=${scheme ?: "none"} position=${dataSpec.position} " +
                    "length=${dataSpec.length} open=$openSequence"),
            )
            if (openSequence > 1) {
                localTiming?.mark("LOCAL_DATASOURCE_REOPEN", localDetail("open=$openSequence"))
            }
        }
        val selected = if (isRemote) remoteFactory.createDataSource() else localFactory.createDataSource()
        delegate = selected
        transferListeners.forEach(selected::addTransferListener)
        if (!isRemote) {
            Timber.d("[PlaybackDataSource] OPEN scheme=LOCAL contextRequired=false")
        }
        return try {
            selected.open(dataSpec).also { length ->
                if (!isRemote) {
                    openedLength = length
                    localTiming?.mark(
                        "LOCAL_DATASOURCE_OPEN_COMPLETE",
                        localDetail("scheme=${scheme ?: "none"} openedLength=$length " +
                            "position=${dataSpec.position} length=${dataSpec.length} open=$openSequence"),
                    )
                }
            }
        } catch (error: Throwable) {
            if (!isRemote) {
                localTiming?.mark(
                    "LOCAL_DATASOURCE_OPEN_FAILED",
                    localDetail("scheme=${scheme ?: "none"} open=$openSequence " +
                        "error=${error.javaClass.simpleName}"),
                )
            }
            delegate = null
            throw error
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val result = requireDelegate().read(buffer, offset, length)
        if (dataSpec != null) {
            val readPosition = currentPosition
            if (!firstRead) {
                firstRead = true
                localTiming?.mark(
                    "LOCAL_FIRST_READ",
                    localDetail("open=$openSequence position=$currentPosition requestedLength=$length"),
                )
            }
            if (result == androidx.media3.common.C.RESULT_END_OF_INPUT) {
                reachedEof = true
                localTiming?.mark(
                    "LOCAL_DATASOURCE_EOF",
                    localDetail("open=$openSequence position=$currentPosition bytes=$bytesRead"),
                )
            } else if (result > 0) {
                acceptStructureProbeSafely(buffer, offset, result, readPosition)
                bytesRead += result.toLong()
                currentPosition += result.toLong()
                if (!firstMediaBytes) {
                    firstMediaBytes = true
                    localTiming?.mark(
                        "LOCAL_FIRST_MEDIA_BYTES",
                        localDetail("open=$openSequence position=$currentPosition bytes=$bytesRead"),
                    )
                }
                while (bytesRead >= nextProgressMilestone && nextProgressMilestone <= MAX_PROGRESS_BYTES) {
                    localTiming?.mark(
                        "LOCAL_READ_PROGRESS",
                        localDetail("open=$openSequence bytes=$bytesRead position=$currentPosition"),
                    )
                    nextProgressMilestone *= 4L
                }
            }
        }
        return result
    }

    override fun getUri() = requireDelegate().uri

    override fun getResponseHeaders() = requireDelegate().responseHeaders

    override fun close() {
        delegate?.close()
        if (dataSpec != null) {
            finishStructureProbeSafely()
            localTiming?.mark(
                "LOCAL_DATASOURCE_CLOSE",
                localDetail("open=$openSequence position=$currentPosition bytes=$bytesRead " +
                    "openedLength=$openedLength eof=$reachedEof"),
            )
        }
        delegate = null
        dataSpec = null
        traceContext = null
        structureProbe = null
    }

    private fun requireDelegate(): DataSource =
        checkNotNull(delegate) { "Playback data source has not been opened" }

    private fun acceptStructureProbeSafely(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        bufferPosition: Long,
    ) {
        if (structureDiagnosticsDisabled) return
        try {
            structureProbe?.accept(buffer, offset, length, bufferPosition)
        } catch (error: Throwable) {
            disableStructureDiagnostics(error)
        }
    }

    private fun finishStructureProbeSafely() {
        if (structureDiagnosticsDisabled) return
        try {
            structureProbe?.finish()
        } catch (error: Throwable) {
            disableStructureDiagnostics(error)
        }
    }

    private fun disableStructureDiagnostics(error: Throwable) {
        structureDiagnosticsDisabled = true
        structureProbe = null
        if (structureFailureReported) return
        structureFailureReported = true
        runCatching {
            localTiming?.mark(
                "MEDIA_STRUCTURE_DIAGNOSTIC_FAILED",
                localDetail("error=${error.javaClass.simpleName.take(80)} disabled=true"),
            )
        }
    }

    private fun localDetail(detail: String): String =
        detail +
            " track=${PlaybackStartTiming.safeTrackId(traceContext?.trackId)}" +
            " mediaItem=${PlaybackStartTiming.safeTrackId(traceContext?.mediaItemId)}" +
            " trackIndex=${traceContext?.trackSequenceIndex ?: "unknown"}"

    private companion object {
        const val MAX_PROGRESS_BYTES = 64L * 1024L * 1024L
    }
}
