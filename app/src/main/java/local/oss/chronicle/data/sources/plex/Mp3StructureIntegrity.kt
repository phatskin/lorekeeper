package local.oss.chronicle.data.sources.plex

import java.io.File
import java.io.RandomAccessFile

/**
 * Conservative MP3 structure check for direct-download representation mismatches. This validates
 * every MPEG audio frame boundary; it is not a cryptographic checksum or source authentication.
 */
internal object Mp3StructureIntegrity {
    fun isComplete(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { input ->
            val fileLength = input.length()
            if (fileLength < MIN_FRAME_BYTES) return false
            var offset = skipId3v2(input, fileLength)
            val audioEnd = audioEnd(input, fileLength)
            var frames = 0
            while (offset < audioEnd) {
                if (audioEnd - offset < FRAME_HEADER_BYTES) return false
                input.seek(offset)
                val frame = parseFrame(input.readInt()) ?: return false
                if (frame.length > audioEnd - offset) return false
                offset += frame.length
                frames++
            }
            frames >= MIN_FRAMES && offset == audioEnd
        }
    }.getOrDefault(false)

    private fun skipId3v2(input: RandomAccessFile, fileLength: Long): Long {
        if (fileLength < ID3_HEADER_BYTES) return 0L
        input.seek(0L)
        val header = ByteArray(ID3_HEADER_BYTES.toInt())
        input.readFully(header)
        if (header[0] != 'I'.code.toByte() ||
            header[1] != 'D'.code.toByte() ||
            header[2] != '3'.code.toByte()
        ) return 0L
        val tagSize = synchsafe(header, 6)
        val footerBytes = if (header[5].toInt() and 0x10 != 0) ID3_FOOTER_BYTES else 0
        return (ID3_HEADER_BYTES + tagSize + footerBytes).coerceAtMost(fileLength)
    }

    private fun audioEnd(input: RandomAccessFile, fileLength: Long): Long {
        if (fileLength < ID3V1_BYTES) return fileLength
        input.seek(fileLength - ID3V1_BYTES)
        val tag = ByteArray(3)
        input.readFully(tag)
        return if (tag.contentEquals(byteArrayOf('T'.code.toByte(), 'A'.code.toByte(), 'G'.code.toByte()))) {
            fileLength - ID3V1_BYTES
        } else {
            fileLength
        }
    }

    private fun parseFrame(header: Int): Frame? {
        if ((header ushr 21) and 0x7ff != 0x7ff) return null
        val version = (header ushr 19) and 0x3
        val layer = (header ushr 17) and 0x3
        val bitrateIndex = (header ushr 12) and 0xf
        val sampleRateIndex = (header ushr 10) and 0x3
        val padding = (header ushr 9) and 0x1
        if (version == MPEG_RESERVED || layer == LAYER_RESERVED ||
            bitrateIndex == BITRATE_FREE || bitrateIndex == BITRATE_BAD ||
            sampleRateIndex == SAMPLE_RATE_BAD
        ) return null
        val bitrate = bitrateKbps(version, layer, bitrateIndex) ?: return null
        val sampleRate = sampleRate(version, sampleRateIndex) ?: return null
        val length = when (layer) {
            LAYER_I -> ((12L * bitrate * 1000L / sampleRate) + padding) * 4L
            LAYER_II -> 144L * bitrate * 1000L / sampleRate + padding
            LAYER_III -> if (version == MPEG1) {
                144L * bitrate * 1000L / sampleRate + padding
            } else {
                72L * bitrate * 1000L / sampleRate + padding
            }
            else -> return null
        }
        return length.takeIf { it >= FRAME_HEADER_BYTES }?.let(::Frame)
    }

    private fun bitrateKbps(version: Int, layer: Int, index: Int): Int? {
        val table = when {
            version == MPEG1 && layer == LAYER_I -> MPEG1_LAYER_I_BITRATES
            version == MPEG1 -> MPEG1_LAYER_II_III_BITRATES
            layer == LAYER_I -> MPEG2_LAYER_I_BITRATES
            else -> MPEG2_LAYER_II_III_BITRATES
        }
        return table.getOrNull(index)?.takeIf { it > 0 }
    }

    private fun sampleRate(version: Int, index: Int): Int? {
        val base = MPEG1_SAMPLE_RATES.getOrNull(index) ?: return null
        return when (version) {
            MPEG1 -> base
            MPEG2 -> base / 2
            MPEG25 -> base / 4
            else -> null
        }
    }

    private fun synchsafe(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0x7f) shl 21) or
            ((bytes[offset + 1].toLong() and 0x7f) shl 14) or
            ((bytes[offset + 2].toLong() and 0x7f) shl 7) or
            (bytes[offset + 3].toLong() and 0x7f)

    private data class Frame(val length: Long)

    private const val ID3_HEADER_BYTES = 10L
    private const val ID3_FOOTER_BYTES = 10L
    private const val ID3V1_BYTES = 128L
    private const val FRAME_HEADER_BYTES = 4L
    private const val MIN_FRAME_BYTES = 2L * 1024L
    private const val MIN_FRAMES = 2

    private const val MPEG25 = 0
    private const val MPEG2 = 2
    private const val MPEG1 = 3
    private const val MPEG_RESERVED = 1
    private const val LAYER_I = 3
    private const val LAYER_II = 2
    private const val LAYER_III = 1
    private const val LAYER_RESERVED = 0
    private const val BITRATE_FREE = 0
    private const val BITRATE_BAD = 15
    private const val SAMPLE_RATE_BAD = 3

    private val MPEG1_SAMPLE_RATES = intArrayOf(44100, 48000, 32000)
    private val MPEG1_LAYER_I_BITRATES = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val MPEG1_LAYER_II_III_BITRATES = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val MPEG2_LAYER_I_BITRATES = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val MPEG2_LAYER_II_III_BITRATES = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
}
