@file:Suppress("UnsafeOptInUsageError")

package local.oss.chronicle.features.player

import android.annotation.SuppressLint
import android.net.Uri
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import timber.log.Timber

/**
 * The extractor policy shared by the player and manually-created progressive media sources.
 *
 * Disabling ID3 emission does not discard the MP3 seek metadata needed by Media3: Mp3Extractor
 * still peeks required gapless/seeking frames while avoiding construction of large artwork
 * metadata objects. No approximate byte seeking is enabled here.
 */
@SuppressLint("UnsafeOptInUsageError")
fun chronicleExtractorsFactory(): DefaultExtractorsFactory =
    DefaultExtractorsFactory()
        .setMp3ExtractorFlags(Mp3Extractor.FLAG_DISABLE_ID3_METADATA)

/**
 * Wraps the normal Media3 extractor list with bounded, credential-free diagnostics.
 *
 * The wrapper delegates every operation unchanged. It exists to answer which extractor was
 * selected, when the extractor publishes its seek map, and which seek points Media3 requests.
 * It deliberately does not expose sample payloads, URLs, or metadata values.
 */
@SuppressLint("UnsafeOptInUsageError")
fun chronicleTracingExtractorsFactory(
    diagnostics: (String, String?) -> Unit = { event, detail ->
        Timber.d("[PlaybackExtractor] $event${detail?.let { " $it" } ?: ""}")
    },
    extractorPosition: ((Long) -> Unit)? = null,
): ExtractorsFactory {
    val delegate = chronicleExtractorsFactory()
    return object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> =
            delegate.createExtractors().map { extractor ->
                TracingExtractor(extractor, diagnostics, extractorPosition)
            }.toTypedArray()

        override fun createExtractors(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
        ): Array<Extractor> =
            delegate.createExtractors(uri, responseHeaders).map { extractor ->
                TracingExtractor(extractor, diagnostics, extractorPosition)
            }.toTypedArray()
    }
}

internal class TracingExtractor(
    private val delegate: Extractor,
    private val diagnostics: (String, String?) -> Unit,
    private val extractorPosition: ((Long) -> Unit)?,
) : Extractor {
    private var selected = false
    private var seekRequests = 0
    private var currentReadStartPosition: Long? = null
    private var currentReadEndPosition: Long? = null
    private var seekMapPublishedInCurrentRead = false
    private var seekMapEverPublished = false
    private var lastExtractorSeekTimeUs: Long? = null
    private var loadPositionObservations = 0

    override fun sniff(input: ExtractorInput): Boolean {
        val accepted = delegate.sniff(input)
        if (accepted && !selected) {
            selected = true
            diagnostics(
                "MEDIA3_EXTRACTOR_SELECTED",
                "extractor=${delegate.javaClass.simpleName}",
            )
        }
        return accepted
    }

    override fun init(output: ExtractorOutput) {
        delegate.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int) = output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    seekMapPublishedInCurrentRead = true
                    seekMapEverPublished = true
                    diagnostics(
                        "MEDIA3_SEEK_MAP_CAUSE",
                        "extractor=${delegate.javaClass.simpleName} " +
                            "reason=extractor_output_seek_map_callback",
                    )
                    diagnostics(
                        "MEDIA3_SEEK_MAP_AVAILABLE",
                        "extractor=${delegate.javaClass.simpleName} " +
                            "seekMap=${seekMap.javaClass.simpleName} " +
                            "seekable=${seekMap.isSeekable} durationUs=${seekMap.durationUs} " +
                            "inputPositionBeforeRead=${currentReadStartPosition ?: "unknown"}",
                    )
                    output.seekMap(
                        object : SeekMap {
                            override fun isSeekable(): Boolean = seekMap.isSeekable

                            override fun getDurationUs(): Long = seekMap.durationUs

                            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                                val points = seekMap.getSeekPoints(timeUs)
                                if (seekRequests < MAX_SEEK_POINT_DIAGNOSTICS) {
                                    seekRequests += 1
                                    diagnostics(
                                        "MEDIA3_SEEK_POINTS",
                                        "extractor=${delegate.javaClass.simpleName} " +
                                            "requestedTimeMs=${timeUs / 1000L} " +
                                            "firstTimeMs=${points.first.timeUs / 1000L} " +
                                            "firstByte=${points.first.position} " +
                                            "secondTimeMs=${points.second.timeUs / 1000L} " +
                                            "secondByte=${points.second.position}",
                                    )
                                }
                                return points
                            }
                        },
                    )
                }
            },
        )
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        currentReadStartPosition = input.position
        if (loadPositionObservations < MAX_LOAD_POSITION_DIAGNOSTICS &&
            (currentReadEndPosition == null || currentReadStartPosition != currentReadEndPosition)
        ) {
            loadPositionObservations += 1
            diagnostics(
                "MEDIA3_LOAD_POSITION_SELECTED",
                "position=${currentReadStartPosition ?: "unknown"} " +
                    "cause=${if (currentReadEndPosition == null) "INITIAL" else "UNKNOWN"} " +
                    "pendingSeekMs=${lastExtractorSeekTimeUs?.div(1000L) ?: "unknown"} " +
                    "seekMapAvailable=$seekMapEverPublished " +
                    "extractorSeekRequired=${lastExtractorSeekTimeUs != null}",
            )
            lastExtractorSeekTimeUs = null
        }
        extractorPosition?.invoke(input.position)
        seekMapPublishedInCurrentRead = false
        val result = delegate.read(input, seekPosition)
        currentReadEndPosition = input.position
        extractorPosition?.invoke(input.position)
        if (seekMapPublishedInCurrentRead) {
            diagnostics(
                "MEDIA3_SEEK_MAP_READ_CONTEXT",
                "extractor=${delegate.javaClass.simpleName} " +
                    "inputPositionBeforeRead=${currentReadStartPosition ?: "unknown"} " +
                    "inputPositionAfterRead=${currentReadEndPosition ?: "unknown"}",
            )
        }
        if (result == Extractor.RESULT_SEEK) {
            diagnostics(
                "MEDIA3_EXTRACTOR_POSITION_REQUEST",
                "fromByte=${currentReadStartPosition ?: "unknown"} " +
                    "toByte=${seekPosition.position} " +
                    "reason=extractor_result_seek extractor=${delegate.javaClass.simpleName}",
            )
            diagnostics(
                "MEDIA3_EXTRACTOR_READ_SEEK",
                "extractor=${delegate.javaClass.simpleName} " +
                    "fromByte=${currentReadStartPosition ?: "unknown"} " +
                    "toByte=${seekPosition.position} " +
                    "inputPositionAfterRead=${currentReadEndPosition ?: "unknown"}",
            )
        }
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        lastExtractorSeekTimeUs = timeUs
        diagnostics(
            "MEDIA3_EXTRACTOR_SEEK",
            "extractor=${delegate.javaClass.simpleName} " +
                "fromByte=${currentReadEndPosition ?: "unknown"} " +
                "toByte=$position timeMs=${timeUs / 1000L}",
        )
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation

    private companion object {
        const val MAX_SEEK_POINT_DIAGNOSTICS = 8
        const val MAX_LOAD_POSITION_DIAGNOSTICS = 8
    }
}

/** Safe structural information for one atom header; no payload is retained.
 */
internal data class MediaStructureAtom(
    val type: String,
    val startOffset: Long,
    val declaredSize: Long,
    val endOffset: Long?,
    val depth: Int,
    val headerSize: Int = 8,
)

/**
 * Bounded, observational parser for ISO-BMFF atom headers.
 *
 * The parser keeps a logical absolute stream position separately from the caller's byte-array
 * offset. It never indexes a byte array with an absolute position and never retains payload
 * bytes. Non-zero/range reads and non-ISO-BMFF input are deliberately bypassed.
 */
internal class ChronicleMediaStructureProbe(
    private val diagnostics: (String, String?) -> Unit,
    private val onAtom: (MediaStructureAtom) -> Unit = {},
) {
    private var filePosition = 0L
    private var header = ByteArray(0)
    private var headerOffset = 0L
    private var headerExpected = 8
    private var stopped = false
    private var containerIdentified = false
    private var skipUntil: Long? = null
    private var prefix = ByteArray(0)
    private val containers = ArrayDeque<ContainerFrame>()

    private data class ContainerFrame(
        val type: String,
        val endOffset: Long?,
    )

    fun accept(
        data: ByteArray,
        offset: Int,
        length: Int,
        bufferPosition: Long,
    ) {
        if (stopped || length <= 0) return
        if (!isValidRange(data, offset, length)) {
            reject("reason=invalid_buffer_bounds")
            return
        }
        // A probe created for a byte-zero request may only consume contiguous bytes from that
        // request. A seek/range response is not a new file beginning and must not be interpreted
        // as one. This is intentionally a silent bypass for normal Media3 range reads.
        if (bufferPosition != filePosition) {
            stopped = true
            header = ByteArray(0)
            skipUntil = null
            return
        }

        appendPrefix(data, offset, length)

        var cursor = offset
        val end = offset + length // safe after isValidRange()
        while (!stopped && cursor < end) {
            closeCompletedContainers()
            val pendingSkip = skipUntil
            if (pendingSkip != null) {
                val remaining = pendingSkip - filePosition
                if (remaining <= 0L) {
                    skipUntil = null
                    continue
                }
                val skip = minOf(end - cursor, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (skip == 0) {
                    reject("reason=invalid_skip_bounds")
                    return
                }
                cursor += skip
                filePosition += skip
                if (filePosition >= pendingSkip) skipUntil = null
                continue
            }

            if (header.isEmpty()) {
                headerOffset = filePosition
                headerExpected = 8
            }
            val needed = headerExpected - header.size
            val take = minOf(needed, end - cursor)
            val headerPart = safeSlice(data, cursor.toLong(), take.toLong())
            if (headerPart == null || take <= 0) {
                reject("reason=invalid_header_slice")
                return
            }
            header += headerPart
            cursor += take
            filePosition += take
            if (header.size < headerExpected) continue

            val size32 = readUnsignedInt(header, 0)
            if (size32 == null) {
                reject("reason=invalid_atom_size")
                return
            }
            val type = fourCc(header, 4)
            if (type == null || type !in SUPPORTED_ATOM_TYPES) {
                reject("reason=unsupported_atom_type")
                return
            }
            if (headerOffset == 0L && type != "ftyp") {
                reject("reason=missing_ftyp")
                return
            }
            val atomSize = when (size32) {
                0L -> 0L
                1L -> {
                    if (headerExpected == 8) {
                        headerExpected = 16
                        continue
                    }
                    readLong(header, 8)?.also {
                        if (it <= 0L) {
                            reject("reason=invalid_extended_atom_size")
                            return
                        }
                    } ?: run {
                        reject("reason=invalid_extended_atom_size")
                        return
                    }
                }
                else -> size32
            }
            if (headerOffset == 0L && (type != "ftyp" || atomSize < MIN_FTYP_SIZE_BYTES)) {
                reject("reason=invalid_ftyp")
                return
            }
            val parentEnd = containers.lastOrNull()?.endOffset
            val endOffset =
                when {
                    atomSize == 0L -> parentEnd
                    atomSize < headerExpected -> {
                        reject("reason=atom_size_less_than_header offset=$headerOffset")
                        continue
                    }
                    atomSize > MAX_ATOM_SIZE_BYTES -> {
                        reject("reason=atom_size_exceeds_bound size=$atomSize offset=$headerOffset")
                        continue
                    }
                    safeAdd(headerOffset, atomSize) == null -> {
                        reject("reason=atom_end_overflow offset=$headerOffset size=$atomSize")
                        continue
                    }
                    parentEnd != null && safeAdd(headerOffset, atomSize)!! > parentEnd -> {
                        reject("reason=atom_exceeds_parent offset=$headerOffset size=$atomSize")
                        continue
                    }
                    else -> safeAdd(headerOffset, atomSize)
                }
            val atom =
                MediaStructureAtom(
                    type = type,
                    startOffset = headerOffset,
                    declaredSize = atomSize,
                    endOffset = endOffset,
                    depth = containers.size,
                    headerSize = headerExpected,
                )
            if (!containerIdentified) {
                containerIdentified = true
                val majorBrand = fourCc(prefix, 8) ?: "unknown"
                diagnostics(
                    "MEDIA_CONTAINER_IDENTIFIED",
                    "container=ISO_BMFF signature=ftyp majorBrand=$majorBrand",
                )
            }
            diagnostics(
                "MEDIA_STRUCTURE",
                "atom=${atom.type} offset=${atom.startOffset} size=${atom.declaredSize} " +
                    "end=${atom.endOffset ?: "unknown"} depth=${atom.depth}",
            )
            onAtom(atom)
            header = ByteArray(0)

            if (endOffset == null) {
                stopped = true
                continue
            }

            if (isContainer(type)) {
                containers.addLast(ContainerFrame(type, endOffset))
                skipUntil =
                    if (type == "meta") {
                        safeAdd(headerOffset, headerExpected.toLong() + 4L)
                    } else {
                        null
                    }
                if (endOffset == filePosition) closeCompletedContainers()
            } else {
                skipUntil = endOffset
            }
        }
    }

    /** Emits a bounded diagnostic when the byte-zero probe ends part-way through an atom header. */
    fun finish() {
        if (!stopped && header.isNotEmpty()) {
            diagnostics(
                "MEDIA_STRUCTURE_TRUNCATED",
                "offset=$headerOffset headerBytes=${header.size} expected=$headerExpected",
            )
        }
    }

    private fun closeCompletedContainers() {
        while (containers.isNotEmpty()) {
            val end = containers.last().endOffset ?: return
            if (filePosition < end) return
            if (filePosition > end) {
                reject("reason=container_boundary_overrun offset=$filePosition")
                return
            }
            containers.removeLast()
        }
    }

    private fun reject(reason: String) {
        diagnostics("MEDIA_STRUCTURE_REJECTED", reason)
        stopped = true
        header = ByteArray(0)
        skipUntil = null
    }

    private fun isContainer(type: String): Boolean =
        type in
            setOf(
                "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof",
                "traf", "mfra", "skip", "meta", "ilst", "udta", "ipro", "sinf", "schi",
            )

    private fun appendPrefix(data: ByteArray, offset: Int, length: Int) {
        if (prefix.size >= MAX_PREFIX_BYTES) return
        val take = minOf(length, MAX_PREFIX_BYTES - prefix.size)
        safeSlice(data, offset.toLong(), take.toLong())?.let { prefix += it }
    }

    private fun fourCc(data: ByteArray, offset: Int): String? =
        if (offset < 0 || offset > data.size - FOUR_CC_BYTES) {
            null
        } else {
            buildString(FOUR_CC_BYTES) {
                repeat(FOUR_CC_BYTES) { index -> append(data[offset + index].toInt().toChar()) }
            }.takeIf { value -> value.all { it.code in 0x20..0x7E } }
        }

    private fun readUnsignedInt(data: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset > data.size - 4) return null
        return (data[offset].toLong() and 0xFFL shl 24) or
            (data[offset + 1].toLong() and 0xFFL shl 16) or
            (data[offset + 2].toLong() and 0xFFL shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
    }

    private fun readLong(data: ByteArray, offset: Int): Long? {
        if (offset < 0 || offset > data.size - 8) return null
        var value = 0L
        repeat(8) { index ->
            if (value > (Long.MAX_VALUE ushr 8)) return null
            value = (value shl 8) or (data[offset + index].toLong() and 0xFFL)
        }
        return value
    }

    private fun safeSlice(data: ByteArray, sourceStart: Long, length: Long): ByteArray? {
        if (sourceStart < 0L || length < 0L || sourceStart > data.size.toLong()) return null
        if (length > data.size.toLong() - sourceStart) return null
        val start = sourceStart.toInt()
        val end = (sourceStart + length).toInt()
        return data.copyOfRange(start, end)
    }

    private fun isValidRange(data: ByteArray, offset: Int, length: Int): Boolean =
        offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset

    private fun safeAdd(left: Long, right: Long): Long? =
        if (left < 0L || right < 0L || left > Long.MAX_VALUE - right) null else left + right

    private companion object {
        const val FOUR_CC_BYTES = 4
        const val MAX_PREFIX_BYTES = 16
        // The probe only needs the size and major-brand fields. Some valid-in-practice server
        // responses omit the optional minor-version/compatible-brand tail, so accept the
        // compact 12-byte form while still rejecting a header-only arbitrary "ftyp" token.
        const val MIN_FTYP_SIZE_BYTES = 12L
        const val MAX_ATOM_SIZE_BYTES = 1L shl 40
        val SUPPORTED_ATOM_TYPES =
            setOf(
                "ftyp", "free", "skip", "wide", "mdat", "moov", "mvhd", "trak", "tkhd",
                "edts", "elst", "mdia", "mdhd", "hdlr", "minf", "vmhd", "smhd", "dinf",
                "dref", "stbl", "stsd", "stts", "stsc", "stsz", "stz2", "stco", "co64",
                "ctts", "stss", "sgpd", "sbgp", "mvex", "trex", "mehd", "moof", "mfhd",
                "traf", "tfhd", "tfdt", "trun", "mfra", "tfra", "mfro", "meta", "ilst",
                "udta", "pnot", "pdin", "sidx", "ssix", "styp", "prft", "uuid", "sinf",
                "frma", "schm", "schi", "tenc", "esds", "wave", "alac", "mp4a", "mp4v",
                "avc1", "avcC", "hvc1", "hev1", "dvc1", "dvvC", "btrt", "pasp", "chan", "data",
            )
    }
}
