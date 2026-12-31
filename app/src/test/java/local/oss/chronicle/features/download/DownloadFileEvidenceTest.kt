package local.oss.chronicle.features.download

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.DownloadedMediaIntegrity

class DownloadFileEvidenceTest {
    @Test
    fun `zero filled file evidence is bounded and reports zero samples`() {
        val file = Files.createTempFile("chronicle-zero", ".m4b").toFile()
        file.writeBytes(ByteArray(1024))

        val evidence = DownloadFileEvidenceProbe.inspect(file, expectedBytes = 1024L, sample = true)

        assertEquals(DownloadFileEvidence.State.OBSERVED, evidence.state)
        assertEquals(1024L, evidence.logicalBytes)
        assertEquals(64, evidence.sampledBytes)
        assertEquals(64, evidence.sampledZeroBytes)
        assertEquals(0, evidence.sampledNonZeroBytes)
        assertEquals("ZERO_PREFIX", evidence.signature)
        assertEquals(true, evidence.sizeMatches)
    }

    @Test
    fun `nonzero media signature is sampled without scanning the file`() {
        val file = Files.createTempFile("chronicle-mp4", ".m4b").toFile()
        val bytes = ByteArray(8 * 1024)
        bytes[4] = 'f'.code.toByte()
        bytes[5] = 't'.code.toByte()
        bytes[6] = 'y'.code.toByte()
        bytes[7] = 'p'.code.toByte()
        bytes[8191] = 1
        file.writeBytes(bytes)

        val evidence = DownloadFileEvidenceProbe.inspect(file, expectedBytes = 8 * 1024L, sample = true)

        assertEquals("ISO_BMFF_FTYP", evidence.signature)
        assertTrue(evidence.sampledBytes <= 6 * 32)
        assertTrue(evidence.sampledNonZeroBytes > 0)
        assertTrue(evidence.sampledZeroBytes > 0)
    }

    @Test
    fun `missing and unreadable candidates are reported without throwing`() {
        val missing = DownloadFileEvidenceProbe.inspect(
            file = File("/path/that/does/not/exist.m4b"),
            expectedBytes = 42L,
            sample = true,
        )
        val directory = Files.createTempDirectory("chronicle-directory").toFile()
        val unreadable = DownloadFileEvidenceProbe.inspect(directory, expectedBytes = 42L, sample = true)

        assertEquals(DownloadFileEvidence.State.MISSING, missing.state)
        assertEquals(DownloadFileEvidence.State.UNREADABLE, unreadable.state)
    }

    @Test
    fun `request and lifecycle diagnostics contain sanitized identities only`() {
        val destination = File("/secret/plex-token-path/plex:166552.m4b")
        val evidence = DownloadFileEvidenceProbe.inspect(destination, 1234L, sample = false)
        val track = MediaItemTrack(id = "plex:166552", size = 1234L, media = "/library/parts/166552/secret.m4b")
        val request = Request("https://server.example/library?X-Plex-Token=secret", destination.absolutePath)
        val requestMessage = DownloadWriterDiagnostics.formatRequestCreated(
            bookId = "plex:163418",
            track = track,
            request = request,
            destination = destination,
            existingEvidence = evidence,
            classification = "NEW_OR_RETRY",
        )
        val download = mockk<Download>(relaxed = true)
        every { download.id } returns 7001
        every { download.file } returns "/secret/plex-token-path/plex:166552.m4b"
        val fileUri = mockk<Uri>()
        every { fileUri.path } returns "/secret/plex-token-path/plex:166552.m4b"
        every { fileUri.lastPathSegment } returns "plex:166552.m4b"
        every { download.fileUri } returns fileUri
        every { download.status } returns Status.QUEUED
        every { download.error } returns Error.NONE
        every { download.downloaded } returns 0L
        every { download.total } returns 1234L
        val lifecycleMessage = DownloadWriterDiagnostics.formatLifecycle(
            download = download,
            stage = "QUEUED",
            bookId = "plex:163418",
            evidence = evidence,
            elapsedMs = 10L,
        )

        listOf(requestMessage, lifecycleMessage).forEach { message ->
            assertTrue(message.contains("destinationIdentity=plex:166552.m4b"))
            assertFalse(message.contains("/secret/plex-token-path"))
            assertFalse(message.contains("X-Plex-Token"))
            assertFalse(message.contains("server.example"))
        }
    }

    @Test
    fun `progress diagnostics are bounded at five percent and terminal`() {
        val download = mockk<Download>(relaxed = true)
        every { download.id } returns 7002
        every { download.progress } returnsMany listOf(0, 4, 5, 6, 100)

        assertTrue(DownloadWriterDiagnostics.shouldLogProgress(download))
        assertFalse(DownloadWriterDiagnostics.shouldLogProgress(download))
        assertTrue(DownloadWriterDiagnostics.shouldLogProgress(download))
        assertFalse(DownloadWriterDiagnostics.shouldLogProgress(download))
        assertTrue(DownloadWriterDiagnostics.shouldLogProgress(download))
    }

    @Test
    fun `completion diagnostic correlates fetch, evidence, integrity, and promotion`() {
        val file = Files.createTempFile("chronicle-complete", ".m4b").toFile()
        file.writeBytes(ByteArray(64))
        val track = MediaItemTrack(id = "plex:166553", size = 64L)
        val download = mockk<Download>(relaxed = true)
        every { download.id } returns 7003
        every { download.status } returns Status.COMPLETED
        every { download.downloaded } returns 64L
        every { download.total } returns 64L
        val evidence = DownloadFileEvidenceProbe.inspect(file, 64L, sample = true)
        val integrity = DownloadedMediaIntegrity.inspect(file, 64L)

        val message = DownloadWriterDiagnostics.formatCompletion(
            bookId = "plex:163418",
            track = track,
            download = download,
            evidence = evidence,
            integrity = integrity,
            persistedReference = true,
        )

        assertTrue(message.contains("fetchRequestId=7003"))
        assertTrue(message.contains("fetchDownloaded=64"))
        assertTrue(message.contains("persistedReference=true"))
        assertTrue(message.contains("cachedAuthoritative=true"))
        assertTrue(message.contains("integrity=VALID"))
    }

    @Test
    fun `bounded format validation rejects zero prefix M4B and accepts valid M4B`() {
        val expected = 128L * 1024L
        val zeroPrefix = Files.createTempFile("chronicle-zero-prefix", ".m4b").toFile().apply {
            writeBytes(ByteArray(expected.toInt()).also { it[it.lastIndex] = 1 })
        }
        val valid = Files.createTempFile("chronicle-valid", ".m4b").toFile().apply {
            writeBytes(validMp4(expected))
        }
        val before = valid.readBytes()

        assertEquals(
            DownloadedMediaIntegrity.Status.FORMAT_INVALID,
            DownloadedMediaIntegrity.inspect(zeroPrefix, expected).status,
        )
        assertEquals(
            DownloadedMediaIntegrity.Status.VALID,
            DownloadedMediaIntegrity.inspect(valid, expected).status,
        )
        assertTrue(before.contentEquals(valid.readBytes()))
    }

    @Test
    fun `bounded format validation supports MP3 and rejects malformed atom headers`() {
        val expected = 128L * 1024L
        val mp3 = Files.createTempFile("chronicle-valid", ".mp3").toFile().apply {
            writeBytes(ByteArray(expected.toInt()).also {
                it[0] = 'I'.code.toByte()
                it[1] = 'D'.code.toByte()
                it[2] = '3'.code.toByte()
            })
        }
        val malformed = Files.createTempFile("chronicle-malformed", ".m4b").toFile().apply {
            writeBytes(ByteArray(expected.toInt()).also {
                it[0] = 0x7f
                it[1] = 0xff.toByte()
                it[2] = 0xff.toByte()
                it[3] = 0xff.toByte()
            })
        }

        assertEquals(DownloadedMediaIntegrity.Status.VALID, DownloadedMediaIntegrity.inspect(mp3, expected).status)
        assertEquals(
            DownloadedMediaIntegrity.Status.FORMAT_INVALID,
            DownloadedMediaIntegrity.inspect(malformed, expected).status,
        )
    }

    @Test
    fun `completion diagnostics separate Fetch transfer size from Plex metadata size`() {
        val file = Files.createTempFile("chronicle-size-mismatch", ".mp3").toFile()
        file.writeBytes(ByteArray(70_000).also {
            it[0] = 'I'.code.toByte()
            it[1] = 'D'.code.toByte()
            it[2] = '3'.code.toByte()
        })
        val track = MediaItemTrack(id = "plex:170184", media = "file.mp3", size = 70_666L)
        val download = mockk<Download>(relaxed = true)
        every { download.id } returns 7004
        every { download.status } returns Status.COMPLETED
        every { download.downloaded } returns 70_000L
        every { download.total } returns 70_000L
        val evidence = DownloadFileEvidenceProbe.inspect(file, track.size, sample = true)
        val integrity = DownloadedMediaIntegrity.inspect(file, track.size, formatHint = track.getCachedFileName())

        val message = DownloadWriterDiagnostics.formatCompletion(
            bookId = "plex:170181",
            track = track,
            download = download,
            integrity = integrity,
            evidence = evidence,
            persistedReference = false,
        )

        assertTrue(message.contains("fetchTransferComplete=true"))
        assertTrue(message.contains("fileMatchesFetchTransfer=true"))
        assertTrue(message.contains("metadataSizeMismatch=true"))
        assertTrue(message.contains("formatChecked=true"))
        assertTrue(message.contains("formatPlausible=true"))
    }

    @Test
    fun `complete MP3 transfer may recover a representation size mismatch after frame validation`() {
        val file = Files.createTempFile("chronicle-mp3-transfer", ".mp3").toFile()
        val bytes = syntheticMp3(frameCount = 12)
        file.writeBytes(bytes)
        assertTrue("synthetic MP3 should have complete frames", local.oss.chronicle.data.sources.plex.Mp3StructureIntegrity.isComplete(file))

        val inspection = DownloadedMediaIntegrity.inspect(
            file = file,
            expectedBytes = bytes.size.toLong() + 70_666L,
            formatHint = "track.mp3",
            transferEvidence = DownloadedMediaIntegrity.TransferEvidence(
                completed = true,
                downloadedBytes = bytes.size.toLong(),
                totalBytes = bytes.size.toLong(),
            ),
        )

        assertEquals(DownloadedMediaIntegrity.Status.VALID_ALTERNATE_REPRESENTATION, inspection.status)
        assertTrue(inspection.authoritative)
        assertEquals(false, inspection.sizeMatches)
    }

    @Test
    fun `partial final MP3 frame never recovers a representation size mismatch`() {
        val file = Files.createTempFile("chronicle-mp3-truncated", ".mp3").toFile()
        val complete = syntheticMp3(frameCount = 12)
        val truncated = complete.copyOf(complete.size - 17)
        file.writeBytes(truncated)

        val inspection = DownloadedMediaIntegrity.inspect(
            file = file,
            expectedBytes = complete.size.toLong() + 70_666L,
            formatHint = "track.mp3",
            transferEvidence = DownloadedMediaIntegrity.TransferEvidence(
                completed = true,
                downloadedBytes = truncated.size.toLong(),
                totalBytes = truncated.size.toLong(),
            ),
        )

        assertEquals(DownloadedMediaIntegrity.Status.PARTIAL, inspection.status)
        assertFalse(inspection.authoritative)
    }

    private fun validMp4(size: Long): ByteArray = ByteArray(size.toInt()).also {
        it[3] = 24
        it[4] = 'f'.code.toByte()
        it[5] = 't'.code.toByte()
        it[6] = 'y'.code.toByte()
        it[7] = 'p'.code.toByte()
        it[8] = 'M'.code.toByte()
        it[9] = '4'.code.toByte()
        it[10] = 'B'.code.toByte()
        it[11] = ' '.code.toByte()
    }

    private fun syntheticMp3(frameCount: Int): ByteArray {
        val frameLength = 417
        val bytes = ByteArray(frameCount * frameLength)
        repeat(frameCount) { index ->
            val offset = index * frameLength
            val header = 0xfffb9000.toInt()
            bytes[offset] = (header ushr 24).toByte()
            bytes[offset + 1] = (header ushr 16).toByte()
            bytes[offset + 2] = (header ushr 8).toByte()
            bytes[offset + 3] = header.toByte()
        }
        return bytes
    }
}
