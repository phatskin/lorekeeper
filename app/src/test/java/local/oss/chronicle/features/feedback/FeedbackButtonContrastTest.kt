package local.oss.chronicle.features.feedback

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class FeedbackButtonContrastTest {
    @Test
    fun allLorekeeperPalettePrimaryButtonsMeetAccessibleContrast() {
        val palettePairs = listOf(
            "#E5B77A" to "#211B14",
            "#7299ED" to "#101218",
            "#8DBDA0" to "#101815",
            "#B4A0ED" to "#111019",
            "#65C6D4" to "#10171D",
            "#956324" to "#FFFFFF",
        )

        palettePairs.forEach { (background, foreground) ->
            assertThat(contrastRatio(background, foreground)).isAtLeast(4.5)
        }
    }

    private fun contrastRatio(first: String, second: String): Double {
        val firstLuminance = relativeLuminance(first)
        val secondLuminance = relativeLuminance(second)
        val lighter = maxOf(firstLuminance, secondLuminance)
        val darker = minOf(firstLuminance, secondLuminance)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(hex: String): Double {
        val channels = hex.removePrefix("#").chunked(2).map { it.toInt(16) / 255.0 }
        return channels.map { channel ->
            if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).let { it * it * it }
        }.let { (red, green, blue) -> 0.2126 * red + 0.7152 * green + 0.0722 * blue }
    }
}
