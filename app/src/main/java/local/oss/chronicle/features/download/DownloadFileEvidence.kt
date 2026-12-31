package local.oss.chronicle.features.download

import android.system.Os
import local.oss.chronicle.BuildConfig
import java.io.File
import java.io.RandomAccessFile

/**
 * Bounded, read-only evidence about a download destination.
 *
 * This is deliberately not an integrity decision. It only describes a small number of fixed
 * samples and filesystem metadata for diagnostics.
 */
internal data class DownloadFileEvidence(
    val state: State,
    val destinationIdentity: String?,
    val logicalBytes: Long?,
    val allocatedBytes: Long?,
    val expectedBytes: Long?,
    val sampledRegions: Int,
    val sampledBytes: Int,
    val sampledZeroBytes: Int,
    val sampledNonZeroBytes: Int,
    val signature: String,
    val probeError: String? = null,
) {
    enum class State { MISSING, UNREADABLE, OBSERVED, PROBE_FAILED, DISABLED }

    val sizeMatches: Boolean?
        get() = if (expectedBytes != null && logicalBytes != null) logicalBytes == expectedBytes else null

    fun summary(): String =
        "state=${state.name} logicalBytes=${logicalBytes ?: "unknown"} " +
            "allocatedBytes=${allocatedBytes ?: "unknown"} expectedBytes=${expectedBytes ?: "unknown"} " +
            "sizeMatches=${sizeMatches ?: "unknown"} sampledRegions=$sampledRegions " +
            "sampledBytes=$sampledBytes sampledZeroBytes=$sampledZeroBytes " +
            "sampledNonZeroBytes=$sampledNonZeroBytes signature=$signature " +
            "probeError=${probeError ?: "none"}"
}

internal object DownloadFileEvidenceProbe {
    private const val SAMPLE_BYTES = 32
    private const val BLOCK_BYTES = 512L
    private val fixedSampleOffsets = longArrayOf(
        0L,
        4L * 1024L,
        1L * 1024L * 1024L,
        4L * 1024L * 1024L,
        16L * 1024L * 1024L,
    )

    fun inspect(
        file: File?,
        expectedBytes: Long?,
        sample: Boolean,
    ): DownloadFileEvidence {
        if (!BuildConfig.DEBUG) {
            return DownloadFileEvidence(
                state = DownloadFileEvidence.State.DISABLED,
                destinationIdentity = identity(file),
                logicalBytes = null,
                allocatedBytes = null,
                expectedBytes = expectedBytes,
                sampledRegions = 0,
                sampledBytes = 0,
                sampledZeroBytes = 0,
                sampledNonZeroBytes = 0,
                signature = "DISABLED",
            )
        }
        if (file == null || !file.exists()) {
            return emptyEvidence(DownloadFileEvidence.State.MISSING, file, expectedBytes)
        }
        if (!file.isFile || !file.canRead()) {
            return emptyEvidence(DownloadFileEvidence.State.UNREADABLE, file, expectedBytes)
        }

        return runCatching {
            val logicalBytes = file.length()
            val allocatedBytes = allocatedBytes(file)
            if (!sample) {
                DownloadFileEvidence(
                    state = DownloadFileEvidence.State.OBSERVED,
                    destinationIdentity = identity(file),
                    logicalBytes = logicalBytes,
                    allocatedBytes = allocatedBytes,
                    expectedBytes = expectedBytes,
                    sampledRegions = 0,
                    sampledBytes = 0,
                    sampledZeroBytes = 0,
                    sampledNonZeroBytes = 0,
                    signature = "NOT_SAMPLED",
                )
            } else {
                sampledEvidence(file, logicalBytes, allocatedBytes, expectedBytes)
            }
        }.getOrElse { error ->
            DownloadFileEvidence(
                state = DownloadFileEvidence.State.PROBE_FAILED,
                destinationIdentity = identity(file),
                logicalBytes = null,
                allocatedBytes = null,
                expectedBytes = expectedBytes,
                sampledRegions = 0,
                sampledBytes = 0,
                sampledZeroBytes = 0,
                sampledNonZeroBytes = 0,
                signature = "UNKNOWN",
                probeError = error::class.simpleName ?: "UNKNOWN",
            )
        }
    }

    private fun sampledEvidence(
        file: File,
        logicalBytes: Long,
        allocatedBytes: Long?,
        expectedBytes: Long?,
    ): DownloadFileEvidence {
        val offsets = (fixedSampleOffsets.asSequence() + sequenceOf((logicalBytes - SAMPLE_BYTES).coerceAtLeast(0L)))
            .filter { it < logicalBytes }
            .distinct()
            .take(6)
            .toList()
        var sampledRegions = 0
        var sampledBytes = 0
        var sampledZeroBytes = 0
        var sampledNonZeroBytes = 0

        RandomAccessFile(file, "r").use { input ->
            offsets.forEach { offset ->
                input.seek(offset)
                val length = minOf(SAMPLE_BYTES.toLong(), logicalBytes - offset).toInt()
                val buffer = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(buffer, read, length - read)
                    if (count <= 0) break
                    read += count
                }
                if (read > 0) {
                    sampledRegions++
                    sampledBytes += read
                    for (index in 0 until read) {
                        if (buffer[index].toInt() == 0) sampledZeroBytes++ else sampledNonZeroBytes++
                    }
                }
            }
        }

        return DownloadFileEvidence(
            state = DownloadFileEvidence.State.OBSERVED,
            destinationIdentity = identity(file),
            logicalBytes = logicalBytes,
            allocatedBytes = allocatedBytes,
            expectedBytes = expectedBytes,
            sampledRegions = sampledRegions,
            sampledBytes = sampledBytes,
            sampledZeroBytes = sampledZeroBytes,
            sampledNonZeroBytes = sampledNonZeroBytes,
            signature = signature(file),
        )
    }

    private fun signature(file: File): String = runCatching {
        val bytes = ByteArray(12)
        RandomAccessFile(file, "r").use { input ->
            val read = input.read(bytes)
            if (read < 4) return@runCatching "TOO_SHORT"
        }
        if (bytes.copyOfRange(4, 8).contentEquals("ftyp".toByteArray())) return@runCatching "ISO_BMFF_FTYP"
        if (bytes.copyOfRange(0, 3).contentEquals("ID3".toByteArray())) return@runCatching "ID3"
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        if (first == 0xff && second and 0xe0 == 0xe0) return@runCatching "MP3_SYNC"
        if (bytes.all { it.toInt() == 0 }) "ZERO_PREFIX" else "UNKNOWN"
    }.getOrDefault("UNKNOWN")

    private fun allocatedBytes(file: File): Long? = runCatching {
        Os.stat(file.absolutePath).st_blocks * BLOCK_BYTES
    }.getOrNull()

    private fun emptyEvidence(
        state: DownloadFileEvidence.State,
        file: File?,
        expectedBytes: Long?,
    ) = DownloadFileEvidence(
        state = state,
        destinationIdentity = file?.let(::identity),
        logicalBytes = file?.takeIf(File::exists)?.length(),
        allocatedBytes = null,
        expectedBytes = expectedBytes,
        sampledRegions = 0,
        sampledBytes = 0,
        sampledZeroBytes = 0,
        sampledNonZeroBytes = 0,
        signature = "NOT_SAMPLED",
    )

    /** A filename-only identity; parent directories are intentionally excluded. */
    fun identity(file: File?): String? = file?.name?.takeIf { it.isNotBlank() }
}
