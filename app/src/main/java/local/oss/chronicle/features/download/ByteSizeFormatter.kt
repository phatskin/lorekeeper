package local.oss.chronicle.features.download

import java.util.Locale
import kotlin.math.abs

/** Formats canonical byte counts for user-facing download progress. */
object ByteSizeFormatter {
    private const val UNIT = 1024.0
    private val units = arrayOf("B", "KB", "MB", "GB", "TB")

    fun format(bytes: Long?): String {
        if (bytes == null || bytes < 0L) return "Unknown size"
        var value = bytes.toDouble()
        var unitIndex = 0
        while (abs(value) >= UNIT && unitIndex < units.lastIndex) {
            value /= UNIT
            unitIndex++
        }
        val pattern = if (unitIndex == 0 || value >= 10.0) "%.0f" else "%.1f"
        return String.format(Locale.US, pattern, value) + " " + units[unitIndex]
    }

    fun formatProgress(bytesDownloaded: Long, totalBytes: Long?): String? {
        if (totalBytes == null || totalBytes <= 0L) return null
        return "${format(bytesDownloaded)} of ${format(totalBytes)}"
    }
}
