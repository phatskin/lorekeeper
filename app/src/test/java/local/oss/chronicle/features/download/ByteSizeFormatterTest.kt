package local.oss.chronicle.features.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ByteSizeFormatterTest {
    @Test
    fun `formats known byte range for download state`() {
        assertEquals("426 MB of 684 MB", ByteSizeFormatter.formatProgress(426L * 1024 * 1024, 684L * 1024 * 1024))
    }

    @Test
    fun `formats gigabytes with useful precision`() {
        assertEquals("1.0 GB", ByteSizeFormatter.format(1024L * 1024 * 1024))
    }

    @Test
    fun `unknown total does not invent a range`() {
        assertNull(ByteSizeFormatter.formatProgress(426L * 1024 * 1024, null))
        assertEquals("Unknown size", ByteSizeFormatter.format(null))
    }
}
