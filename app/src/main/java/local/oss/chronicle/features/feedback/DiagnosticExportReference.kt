package local.oss.chronicle.features.feedback

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipFile

const val DIAGNOSTIC_EXPORT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
private const val DIAGNOSTIC_EXPORT_TEMP_RETENTION_MS = 24L * 60L * 60L * 1000L

data class DiagnosticExportReference(
    val reportId: String,
    val snapshotTimestampMs: Long,
    val diagnosticWindowHours: Int,
)

/** Persists the identity of a standalone diagnostic snapshot across process restarts. */
class DiagnosticExportReferenceStore(
    context: Context,
    preferencesName: String = "feedback_diagnostic_exports",
) {
    private val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    @Synchronized
    fun getOrCreate(windowHours: Int, nowMs: Long = System.currentTimeMillis()): DiagnosticExportReference {
        val hours = windowHours.coerceIn(1, DIAGNOSTIC_RETENTION_HOURS)
        val idKey = "standalone_report_id_$hours"
        val timestampKey = "standalone_snapshot_timestamp_$hours"
        val existingId = preferences.getString(idKey, null)
        val existingTimestamp = preferences.getLong(timestampKey, 0L)
        if (!existingId.isNullOrBlank() && existingTimestamp > 0L) {
            return DiagnosticExportReference(existingId, existingTimestamp, hours)
        }
        val reference = DiagnosticExportReference(UUID.randomUUID().toString(), nowMs, hours)
        preferences.edit().putString(idKey, reference.reportId).putLong(timestampKey, reference.snapshotTimestampMs).apply()
        return reference
    }
}

/** Owns only manually exported diagnostic email archives, separate from report attachments. */
class DiagnosticExportFileStore(private val root: File) {
    @Synchronized
    fun ensureArchive(destination: File, writer: (File) -> Boolean): Boolean {
        if (isCompleteArchive(destination)) return true
        destination.delete()
        root.mkdirs()
        val temporary = File(root, ".${destination.name}.${UUID.randomUUID()}.tmp")
        return try {
            if (!writer(temporary) || !isCompleteArchive(temporary)) return false
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(destination)) return false
            }
            isCompleteArchive(destination)
        } finally {
            temporary.delete()
        }
    }

    @Synchronized
    fun cleanupExpired(nowMs: Long = System.currentTimeMillis(), activePaths: Set<String> = emptySet()): Int {
        if (!root.isDirectory) return 0
        var removed = 0
        root.listFiles().orEmpty().forEach { file ->
            if (file.absolutePath in activePaths) return@forEach
            val age = (nowMs - file.lastModified()).coerceAtLeast(0L)
            val temporary = file.name.startsWith(".") && file.name.endsWith(".tmp")
            val expired = file.extension.equals("zip", ignoreCase = true) && age >= DIAGNOSTIC_EXPORT_RETENTION_MS
            val abandonedTemporary = temporary && age >= DIAGNOSTIC_EXPORT_TEMP_RETENTION_MS
            if ((expired || abandonedTemporary) && file.delete()) removed++
        }
        return removed
    }

    fun isCompleteArchive(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("manifest.json") != null
            }
        }.getOrDefault(false)
    }
}

data class DiagnosticEmailExport(
    val reportId: String,
    val uri: android.net.Uri,
    val diagnosticWindowHours: Int,
    val snapshotTimestampMs: Long,
)

object DiagnosticEmailComposer {
    fun fileName(reportId: String, windowHours: Int, snapshotTimestampMs: Long): String =
        "lorekeeper-diagnostics-$reportId-${windowHours}h-$snapshotTimestampMs.zip"

    fun subject(reportId: String, appVersion: String): String =
        "Lorekeeper Diagnostic Report — $reportId — $appVersion"

    fun body(
        reportId: String,
        appVersion: String,
        buildNumber: Int,
        windowHours: Int,
        snapshotTimestampMs: Long,
        contactEmail: String? = null,
    ): String = buildString {
        appendLine("Lorekeeper diagnostic report")
        appendLine("Report ID: $reportId")
        appendLine("App version: $appVersion")
        appendLine("Build number: $buildNumber")
        appendLine("Diagnostic period: $windowHours hours")
        appendLine("Snapshot timestamp: $snapshotTimestampMs")
        if (!contactEmail.isNullOrBlank()) appendLine("Contact email: ${contactEmail.trim().take(254)}")
        appendLine()
        appendLine("This archive was prepared for review. Lorekeeper cannot verify email delivery from this action.")
    }
}
