package local.oss.chronicle.data.sources.plex.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PlexTranscodeDecisionTest {
    @Test
    fun `selected decision mapping is bounded and does not expose stream URLs`() {
        assertEquals("DIRECT_PLAY", decision("directplay"))
        assertEquals("DIRECT_STREAM", decision("copy"))
        assertEquals("TRANSCODE", decision("transcode"))
        assertEquals("UNKNOWN", decision(""))
    }

    private fun decision(value: String): String =
        PlexTranscodeDecision(
            metadata =
                listOf(
                    PlexTranscodeMetadata(
                        media =
                            listOf(
                                PlexTranscodeMedia(
                                    selected = true,
                                    parts =
                                        listOf(
                                            PlexTranscodePart(
                                                selected = true,
                                                decision = value,
                                                streamUrl = "https://server.example/secret?X-Plex-Token=hidden",
                                            ),
                                        ),
                                ),
                            ),
                    ),
                ),
        ).selectedPlaybackDecision()
}
