package local.oss.chronicle.util

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SecurityUtilsTest {
    @Test
    fun `redacts Plex token query values`() {
        val input = "https://plex.example/library/file.mp3?X-Plex-Token=secret-token&width=10"

        val redacted = SecurityUtils.redactSensitiveUrl(input)

        assertThat(redacted).isEqualTo("https://plex.example/library/file.mp3?X-Plex-Token=<redacted>&width=10")
        assertThat(redacted).doesNotContain("secret-token")
    }

    @Test
    fun `redacts authorization query values case insensitively`() {
        val redacted = SecurityUtils.redactSensitiveUrl("https://plex.example?Authorization=Bearer-secret")

        assertThat(redacted).doesNotContain("Bearer-secret")
        assertThat(redacted).contains("Authorization=<redacted>")
    }

    @Test
    fun `redacts sentinel token from adjacent URL diagnostics`() {
        val sentinel = "TEST_PLEX_TOKEN_MUST_NOT_APPEAR"

        val redacted =
            SecurityUtils.redactSensitiveUrl(
                "https://plex.example/library/file.m4b?X-Plex-Token=$sentinel&part=1",
            )

        assertThat(redacted).doesNotContain(sentinel)
        assertThat(redacted).contains("X-Plex-Token=<redacted>")
    }
}
