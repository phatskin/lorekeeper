package local.oss.chronicle.application

import local.oss.chronicle.BuildConfig
import local.oss.chronicle.data.sources.plex.PREFERENCES_FILE_NAME
import org.junit.Assert.assertEquals
import org.junit.Test

class ChroniclePackageIdentityTest {
    @Test
    fun `debug package keeps production install separate`() {
        assertEquals("local.oss.chronicle.dev", BuildConfig.APPLICATION_ID)
    }

    @Test
    fun `preference file name remains compatible with existing installs`() {
        assertEquals("Chronicle", PREFERENCES_FILE_NAME)
    }
}
