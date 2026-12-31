package local.oss.chronicle.features.player

import android.net.Uri
import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.PositionHolder
import java.lang.reflect.Field
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ChronicleExtractorsFactoryTest {
    @Test
    fun `shared extractor policy disables MP3 metadata emission without enabling approximate seeking`() {
        val extractors =
            chronicleExtractorsFactory().createExtractors(
                Uri.parse("https://server.example/audio.mp3"),
                mapOf("Content-Type" to listOf("audio/mpeg")),
            )
        val mp3Extractor = extractors.first { it is Mp3Extractor }
        val flagsField: Field = Mp3Extractor::class.java.getDeclaredField("flags")
        flagsField.isAccessible = true
        val flags = flagsField.getInt(mp3Extractor)

        assertEquals(0, flags and Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
        assertEquals(0, flags and Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        assertTrue(flags and Mp3Extractor.FLAG_DISABLE_ID3_METADATA != 0)
    }

    @Test
    fun `media structure probe reports bounded ISO BMFF headers and ignores range responses`() {
        val events = mutableListOf<String>()
        val probe = ChronicleMediaStructureProbe(diagnostics = { event, detail ->
            events += "$event ${detail.orEmpty()}"
        })
        val bytes =
            atom("ftyp", "M4B ".toByteArray() + ByteArray(4)) +
                atom("moov", atom("mvhd", ByteArray(0))) +
                atom("mdat", ByteArray(12))

        probe.accept(bytes, 0, bytes.size, bufferPosition = 0L)
        probe.accept(bytes, 0, bytes.size, bufferPosition = 7_543_119L)

        assertTrue(events.any { it.contains("MEDIA_CONTAINER_IDENTIFIED") && it.contains("majorBrand=M4B ") })
        assertTrue(events.any { it.contains("atom=ftyp offset=0 size=16") })
        assertTrue(events.any { it.contains("atom=moov offset=16 size=16 end=32") })
        assertTrue(events.any { it.contains("atom=mvhd offset=24 size=8 end=32") })
        assertTrue(events.any { it.contains("atom=mdat offset=32 size=20 end=52") })
        assertEquals(5, events.size)
    }

    @Test
    fun `AAC container candidates retain the normal MP4 extractor alongside MP3 support`() {
        val extractors =
            chronicleExtractorsFactory().createExtractors(
                Uri.parse("https://server.example/audio.m4b"),
                mapOf("Content-Type" to listOf("application/octet-stream")),
            )

        assertTrue(extractors.any { it is Mp4Extractor })
        assertTrue(extractors.any { it is Mp3Extractor })
    }

    @Test
    fun `extractor result seek is diagnosed as a position request without changing the result`() {
        val events = mutableListOf<String>()
        val requestedPosition = 1_234L
        val delegate =
            object : Extractor {
                override fun sniff(input: ExtractorInput): Boolean = true

                override fun init(output: ExtractorOutput) = Unit

                override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                    seekPosition.position = requestedPosition
                    return Extractor.RESULT_SEEK
                }

                override fun seek(position: Long, timeUs: Long) = Unit

                override fun release() = Unit
            }
        val traced = TracingExtractor(delegate, { event, detail -> events += "$event ${detail.orEmpty()}" }, null)
        val input =
            DefaultExtractorInput(
                DataReader { _, _, _ -> -1 },
                0L,
                requestedPosition + 8L,
            )
        val holder = PositionHolder()

        assertEquals(Extractor.RESULT_SEEK, traced.read(input, holder))
        assertEquals(requestedPosition, holder.position)
        assertTrue(events.any { it.contains("MEDIA3_EXTRACTOR_POSITION_REQUEST") })
        assertTrue(events.any { it.contains("fromByte=0") && it.contains("toByte=$requestedPosition") })
    }

    @Test
    fun `structure probe supports extended sizes, size zero, unknown types, and bounded rejection`() {
        val extendedEvents = mutableListOf<String>()
        ChronicleMediaStructureProbe(diagnostics = { event, detail -> extendedEvents += "$event ${detail.orEmpty()}" })
            .also { probe ->
                val bytes =
                    ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                        putInt(1)
                        put("wide".toByteArray(Charsets.ISO_8859_1))
                        putLong(16L)
                    }.array()
                val ftyp = atom("ftyp", "M4B ".toByteArray() + ByteArray(4))
                probe.accept(ftyp + bytes, 0, ftyp.size + bytes.size, bufferPosition = 0L)
            }
        assertTrue(extendedEvents.any { it.contains("atom=wide offset=16 size=16 end=32") })

        val zeroSizeEvents = mutableListOf<String>()
        ChronicleMediaStructureProbe(diagnostics = { event, detail -> zeroSizeEvents += "$event ${detail.orEmpty()}" })
            .accept(
                atom("ftyp", "M4B ".toByteArray() + ByteArray(4)) +
                    byteArrayOf(0, 0, 0, 0, 'f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte()),
                0,
                24,
                bufferPosition = 0L,
            )
        assertTrue(zeroSizeEvents.any { it.contains("atom=free offset=16 size=0 end=unknown") })

        val malformedEvents = mutableListOf<String>()
        val malformedProbe = ChronicleMediaStructureProbe(diagnostics = { event, detail ->
            malformedEvents += "$event ${detail.orEmpty()}"
        })
        malformedProbe.accept(byteArrayOf(0, 0, 0), 0, 3, bufferPosition = 0L)
        malformedProbe.finish()
        assertTrue(malformedEvents.any { it.contains("MEDIA_STRUCTURE_TRUNCATED") })

        val absurdEvents = mutableListOf<String>()
        val absurdProbe = ChronicleMediaStructureProbe(diagnostics = { event, detail ->
            absurdEvents += "$event ${detail.orEmpty()}"
        })
        val absurd =
            ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(1)
                put("uuid".toByteArray(Charsets.ISO_8859_1))
                putLong(1L shl 41)
            }.array()
        val ftyp = atom("ftyp", "M4B ".toByteArray() + ByteArray(4))
        absurdProbe.accept(ftyp + absurd, 0, ftyp.size + absurd.size, bufferPosition = 0L)
        assertTrue(absurdEvents.any { it.contains("MEDIA_STRUCTURE_REJECTED") && it.contains("atom_size_exceeds_bound") })

        val unknownEvents = mutableListOf<String>()
        ChronicleMediaStructureProbe(diagnostics = { event, detail -> unknownEvents += "$event ${detail.orEmpty()}" })
            .accept(
                atom("ftyp", "M4B ".toByteArray() + ByteArray(4)) +
                    byteArrayOf(0, 0, 0, 8, 1, 2, 3, 4),
                0,
                24,
                bufferPosition = 0L,
            )
        assertTrue(unknownEvents.any { it.contains("reason=unsupported_atom_type") })
        assertTrue(unknownEvents.none { it.contains("payload") || it.contains("secret") })
    }

    @Test
    fun `probe rejects arbitrary audio and never uses absolute position as array index`() {
        val mp3Events = mutableListOf<String>()
        val mp3Probe = ChronicleMediaStructureProbe(diagnostics = { event, detail -> mp3Events += "$event ${detail.orEmpty()}" })
        val mp3 = ByteArray(65_536) { index -> if (index % 2 == 0) 0xFF.toByte() else 0xFB.toByte() }
        mp3Probe.accept(mp3, 0, mp3.size, bufferPosition = 0L)
        assertTrue(mp3Events.any { it.contains("MEDIA_STRUCTURE_REJECTED") })

        val randomEvents = mutableListOf<String>()
        val randomProbe = ChronicleMediaStructureProbe(diagnostics = { event, detail -> randomEvents += "$event ${detail.orEmpty()}" })
        randomProbe.accept(ByteArray(65_536) { it.toByte() }, 7, 65_000, bufferPosition = 0L)
        assertTrue(randomEvents.any { it.contains("MEDIA_STRUCTURE_REJECTED") })

        // This is the physical failure shape: a 64 KiB read buffer and an absolute stream
        // position far beyond it. The parser must bypass it, never calculate a negative index.
        val safeEvents = mutableListOf<String>()
        val safeProbe = ChronicleMediaStructureProbe(diagnostics = { event, detail -> safeEvents += "$event ${detail.orEmpty()}" })
        safeProbe.accept(ByteArray(65_536), 0, 8, bufferPosition = 315_204L)
        assertTrue(safeEvents.isEmpty())
    }

    @Test
    fun `split reads with a nonzero array offset retain absolute stream accounting`() {
        val events = mutableListOf<String>()
        val probe = ChronicleMediaStructureProbe(diagnostics = { event, detail -> events += "$event ${detail.orEmpty()}" })
        val bytes = atom("ftyp", "M4B ".toByteArray() + ByteArray(4)) + atom("free", ByteArray(0))
        val first = ByteArray(32)
        bytes.copyInto(first, destinationOffset = 5, startIndex = 0, endIndex = 10)
        probe.accept(first, 5, 5, bufferPosition = 0L)
        bytes.copyInto(first, destinationOffset = 11, startIndex = 5, endIndex = 10)
        probe.accept(first, 11, 5, bufferPosition = 5L)
        val remainder = bytes.copyOfRange(10, bytes.size)
        probe.accept(remainder, 0, remainder.size, bufferPosition = 10L)
        assertTrue(events.any { it.contains("atom=ftyp offset=0 size=16") })
    }

    private fun atom(type: String, payload: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(8 + payload.size)
        buffer.put(type.toByteArray(Charsets.ISO_8859_1))
        buffer.put(payload)
        return buffer.array()
    }
}
