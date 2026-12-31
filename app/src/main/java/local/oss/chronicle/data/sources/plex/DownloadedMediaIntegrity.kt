package local.oss.chronicle.data.sources.plex

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * The only validity contract used for a permanent Chronicle download.
 *
 * A known Plex byte count is the normal integrity boundary. When a direct Fetch response proves
 * a different representation size, MP3 files may use the separate transport-plus-frame contract;
 * this is recorded as [Status.VALID_ALTERNATE_REPRESENTATION], never inferred from Fetch status
 * alone. A missing expected count is an explicit weaker contract retained for older metadata and
 * test fixtures.
 */
object DownloadedMediaIntegrity {
    enum class Status {
        MISSING,
        EMPTY,
        PARTIAL,
        SIZE_MISMATCH,
        FORMAT_INVALID,
        VALID,
        VALID_ALTERNATE_REPRESENTATION,
        UNKNOWN_EXPECTED_SIZE,
        UNREADABLE,
    }

    data class Inspection(
        val status: Status,
        val actualBytes: Long?,
        val expectedBytes: Long?,
        val formatChecked: Boolean = false,
        val formatPlausible: Boolean? = null,
        /** True only when the complete MP3 frame structure was walked. */
        val fullStructuralScan: Boolean = false,
    ) {
        val expectedBytesKnown: Boolean
            get() = expectedBytes != null

        val sizeMatches: Boolean?
            get() = if (expectedBytesKnown) actualBytes == expectedBytes else null

        val authoritative: Boolean
            get() = status == Status.VALID ||
                status == Status.VALID_ALTERNATE_REPRESENTATION ||
                status == Status.UNKNOWN_EXPECTED_SIZE
    }

    fun inspect(
        file: File?,
        expectedBytes: Long,
        formatHint: String? = null,
        transferEvidence: TransferEvidence? = null,
        forceStructuralScan: Boolean = false,
    ): Inspection {
        val expected = expectedBytes.takeIf { it > 0L }
        if (file == null || !file.exists()) {
            return Inspection(Status.MISSING, actualBytes = null, expectedBytes = expected)
        }
        if (!file.isFile || !file.canRead()) {
            return Inspection(Status.UNREADABLE, actualBytes = null, expectedBytes = expected)
        }

        val actual = runCatching { file.length() }.getOrNull()
        if (actual == null) {
            return Inspection(Status.UNREADABLE, actualBytes = null, expectedBytes = expected)
        }
        if (actual == 0L) {
            return Inspection(Status.EMPTY, actualBytes = actual, expectedBytes = expected)
        }
        val format = formatHint ?: file.name
        val formatCheck = inspectKnownFormat(file, actual, format)
        if (formatCheck != null && !formatCheck) {
            return Inspection(
                status = Status.FORMAT_INVALID,
                actualBytes = actual,
                expectedBytes = expected,
                formatChecked = true,
                formatPlausible = false,
            )
        }
        val structuralScan = if (
            forceStructuralScan &&
            formatCheck == true &&
            format.substringAfterLast('.', "").lowercase(Locale.ROOT) == "mp3"
        ) {
            Mp3StructureIntegrity.isComplete(file)
        } else {
            null
        }
        if (forceStructuralScan && structuralScan == false) {
            return Inspection(
                status = Status.FORMAT_INVALID,
                actualBytes = actual,
                expectedBytes = expected,
                formatChecked = true,
                formatPlausible = false,
                fullStructuralScan = true,
            )
        }
        if (expected == null) {
            return Inspection(
                Status.UNKNOWN_EXPECTED_SIZE,
                actualBytes = actual,
                expectedBytes = null,
                formatChecked = formatCheck != null,
                formatPlausible = formatCheck,
                fullStructuralScan = structuralScan != null,
            )
        }
        return when {
            actual == expected -> Inspection(
                Status.VALID,
                actual,
                expected,
                formatChecked = formatCheck != null,
                formatPlausible = formatCheck,
                fullStructuralScan = structuralScan != null,
            )
            transferEvidence?.isCompleteFor(actual) == true &&
                formatCheck == true &&
                formatHint.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT) == "mp3" &&
                (structuralScan ?: Mp3StructureIntegrity.isComplete(file)) -> Inspection(
                Status.VALID_ALTERNATE_REPRESENTATION,
                actual,
                expected,
                formatChecked = true,
                formatPlausible = true,
                fullStructuralScan = true,
            )
            actual < expected -> Inspection(
                Status.PARTIAL,
                actual,
                expected,
                formatChecked = formatCheck != null,
                formatPlausible = formatCheck,
                fullStructuralScan = structuralScan != null,
            )
            else -> Inspection(
                Status.SIZE_MISMATCH,
                actual,
                expected,
                formatChecked = formatCheck != null,
                formatPlausible = formatCheck,
                fullStructuralScan = structuralScan != null,
            )
        }
    }

    data class TransferEvidence(
        val completed: Boolean,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) {
        fun isCompleteFor(fileBytes: Long): Boolean =
            completed && downloadedBytes > 0L && downloadedBytes == totalBytes && fileBytes == totalBytes
    }

    /**
     * A bounded plausibility check, not a decoder and not a full integrity hash. Very small test
     * and legacy fixtures are intentionally left to the size contract; real downloaded media is
     * checked at the beginning of the file before it can become authoritative.
     */
    private fun inspectKnownFormat(file: File, length: Long, formatHint: String): Boolean? {
        if (length < MIN_FORMAT_VALIDATION_BYTES) return null
        val extension = formatHint.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension !in MP4_EXTENSIONS && extension != "mp3") return null
        val prefixLength = minOf(PREFIX_BYTES.toLong(), length).toInt()
        val prefix = ByteArray(prefixLength)
        RandomAccessFile(file, "r").use { input ->
            input.readFully(prefix)
        }
        return if (extension == "mp3") {
            hasMp3Header(prefix)
        } else {
            hasIsoBmffHeader(prefix, length)
        }
    }

    private fun hasMp3Header(prefix: ByteArray): Boolean {
        if (prefix.size >= 3 && prefix[0] == 'I'.code.toByte() &&
            prefix[1] == 'D'.code.toByte() && prefix[2] == '3'.code.toByte()
        ) return true
        return prefix.indices.any { index ->
            index + 1 < prefix.size &&
                prefix[index].toInt() and 0xff == 0xff &&
                prefix[index + 1].toInt() and 0xe0 == 0xe0
        }
    }

    private fun hasIsoBmffHeader(prefix: ByteArray, fileLength: Long): Boolean {
        var offset = 0
        while (offset + 8 <= prefix.size) {
            val atomSize = unsignedInt(prefix, offset)
            val type = String(prefix, offset + 4, 4, Charsets.US_ASCII)
            val size = when {
                atomSize == 0L -> fileLength - offset
                atomSize == 1L -> return false
                else -> atomSize
            }
            if (size < 8L || size > fileLength - offset) return false
            if (type == "ftyp") return size >= 16L
            if (type !in SUPPORTED_ATOM_TYPES) return false
            if (size > Int.MAX_VALUE) return true
            offset += size.toInt()
        }
        return false
    }

    private fun unsignedInt(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or
            ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or
            (bytes[offset + 3].toLong() and 0xff)

    private const val MIN_FORMAT_VALIDATION_BYTES = 4L * 1024L
    private const val PREFIX_BYTES = 64 * 1024
    private val MP4_EXTENSIONS = setOf("m4b", "m4a", "mp4")
    private val SUPPORTED_ATOM_TYPES = setOf("free", "wide", "mdat", "moov", "uuid", "skip", "pdin")
}
