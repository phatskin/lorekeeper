package local.oss.chronicle.features.feedback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class DiagnosticExportCorrelationTest {
    @Test
    fun standaloneReferenceKeepsTheSameCanonicalIdAndSnapshotAcrossInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "diagnostic-export-test-${UUID.randomUUID()}"
        val first = DiagnosticExportReferenceStore(context, preferences).getOrCreate(2, 1000L)
        val second = DiagnosticExportReferenceStore(context, preferences).getOrCreate(2, 2000L)

        assertThat(first.reportId).isNotEmpty()
        assertThat(second.reportId).isEqualTo(first.reportId)
        assertThat(second.snapshotTimestampMs).isEqualTo(1000L)
        assertThat(second.diagnosticWindowHours).isEqualTo(2)
    }

    @Test
    fun archiveManifestAndEmailMetadataUseTheFullCanonicalReportId() {
        val reportId = "123e4567-e89b-12d3-a456-426614174000"
        val file = Files.createTempFile("diagnostic-correlation", ".zip").toFile()
        DiagnosticJournal(file.resolveSibling("journal.json"), nowMs = { 5_000L }).createArchive(
            output = file,
            selectedTheme = "graphite",
            windowHours = 10,
            timestampMs = 5_000L,
            reportId = reportId,
        )

        ZipFile(file).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
            assertThat(manifest.getString("reportId")).isEqualTo(reportId)
            assertThat(manifest.getString("appVersion")).isNotEmpty()
            assertThat(manifest.getInt("buildNumber")).isAtLeast(1)
            assertThat(manifest.getInt("requestedHistoryHours")).isEqualTo(10)
            assertThat(manifest.getLong("snapshotTimestampMs")).isEqualTo(5_000L)
            assertThat(manifest.getString("diagnosticPeriod")).isEqualTo("10 hours")
        }

        val subject = DiagnosticEmailComposer.subject(reportId, "0.1.0")
        val body = DiagnosticEmailComposer.body(reportId, "0.1.0", 67, 10, 5_000L, "user@example.com")
        assertThat(DiagnosticEmailComposer.fileName(reportId, 10, 5_000L)).contains(reportId)
        assertThat(subject).contains(reportId)
        assertThat(body).contains(reportId)
        assertThat(body).contains("user@example.com")
        assertThat(body).contains("cannot verify email delivery")
        file.delete()
        file.resolveSibling("journal.json").delete()
    }

    @Test
    fun exportStoreAtomicallyReusesValidArchivesAndCleansOnlyExpiredExports() {
        val root = Files.createTempDirectory("diagnostic-exports").toFile()
        val pendingAttachments = Files.createTempDirectory("pending-attachments").toFile()
        val pendingEvidence = File(pendingAttachments, "pending-report/diagnostics.zip").apply {
            parentFile?.mkdirs()
            writeText("pending evidence")
        }
        val store = DiagnosticExportFileStore(root)
        val destination = File(root, "lorekeeper-diagnostics-report-2h-100.zip")
        var writes = 0
        fun writeArchive(file: File): Boolean {
            writes++
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write("{}".toByteArray())
                zip.closeEntry()
            }
            return true
        }

        assertThat(store.ensureArchive(destination, ::writeArchive)).isTrue()
        assertThat(store.ensureArchive(destination) { error("duplicate archive was regenerated") }).isTrue()
        assertThat(writes).isEqualTo(1)

        val expired = File(root, "expired.zip").apply { writeText("expired") }
        expired.setLastModified(1L)
        val active = File(root, "active.zip").apply { writeArchive(this); setLastModified(1L) }
        val abandoned = File(root, ".abandoned.tmp").apply { writeText("partial"); setLastModified(1L) }
        val now = DIAGNOSTIC_EXPORT_RETENTION_MS + 24L * 60L * 60L * 1000L + 10L
        store.cleanupExpired(now, setOf(active.absolutePath))

        assertThat(expired.exists()).isFalse()
        assertThat(abandoned.exists()).isFalse()
        assertThat(active.exists()).isTrue()
        assertThat(pendingEvidence.exists()).isTrue()

        active.delete()
        pendingEvidence.delete()
        pendingAttachments.deleteRecursively()
        root.deleteRecursively()
    }

    @Test
    fun corruptOrMissingExportIsRegenerated() {
        val root = Files.createTempDirectory("diagnostic-corrupt").toFile()
        val store = DiagnosticExportFileStore(root)
        val destination = File(root, "corrupt.zip").apply { writeText("not a zip") }
        assertThat(store.isCompleteArchive(destination)).isFalse()
        assertThat(store.ensureArchive(destination) { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write("{}".toByteArray())
                zip.closeEntry()
            }
            true
        }).isTrue()
        assertThat(store.isCompleteArchive(destination)).isTrue()
        root.deleteRecursively()
    }
}
