package local.oss.chronicle.features.update

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UpdateMetadataParserTest {
    @Test
    fun `parses beta metadata and matches APK asset`() {
        val metadata = """
            {"version":"0.2.0","versionCode":68,"releaseChannel":"BETA",
             "packageId":"com.phatskin.lorekeeper","apkFilename":"Lorekeeper-0.2.0-beta.apk",
             "apkSizeBytes":1234}
        """.trimIndent()
        val release = """
            {"published_at":"2027-01-02T00:00:00Z","html_url":"https://github.com/phatskin/lorekeeper/releases/tag/v0.2.0-beta",
             "body":"Synthetic release notes","assets":[
               {"name":"Lorekeeper-0.2.0-beta.apk","browser_download_url":"https://github.com/phatskin/lorekeeper/releases/download/v0.2.0-beta/Lorekeeper-0.2.0-beta.apk"},
               {"name":"Lorekeeper-0.2.0-beta.json","browser_download_url":"https://github.com/phatskin/lorekeeper/releases/download/v0.2.0-beta/Lorekeeper-0.2.0-beta.json"}
             ]}
        """.trimIndent()

        val parsed = UpdateMetadataParser.parse(metadata, release)

        assertThat(parsed).isNotNull()
        assertThat(parsed!!.versionCode).isEqualTo(68)
        assertThat(parsed.releaseChannel).isEqualTo("BETA")
        assertThat(parsed.releaseNotes).isEqualTo("Synthetic release notes")
        assertThat(parsed.downloadUrl).endsWith("Lorekeeper-0.2.0-beta.apk")
    }

    @Test
    fun `rejects malformed metadata and missing APK asset`() {
        assertThat(UpdateMetadataParser.parse("not-json", "{}" )).isNull()
        assertThat(
            UpdateMetadataParser.parse(
                "{\"version\":\"0.2.0\",\"versionCode\":68,\"packageId\":\"com.phatskin.lorekeeper\",\"apkFilename\":\"missing.apk\"}",
                "{\"html_url\":\"https://github.com/phatskin/lorekeeper/releases/tag/v0.2.0\",\"assets\":[]}",
            ),
        ).isNull()
    }

    @Test
    fun `uses numeric version code ordering`() {
        assertThat(UpdateEligibility.isNewer(67, 68)).isTrue()
        assertThat(UpdateEligibility.isNewer(68, 68)).isFalse()
        assertThat(UpdateEligibility.isNewer(69, 68)).isFalse()
    }

    @Test
    fun `allows public release metadata for debug development variant only`() {
        assertThat(
            UpdateEligibility.isCompatiblePackage("local.oss.chronicle.dev", "com.phatskin.lorekeeper", true),
        ).isTrue()
        assertThat(
            UpdateEligibility.isCompatiblePackage("com.phatskin.lorekeeper", "local.oss.chronicle.dev", false),
        ).isFalse()
    }
}
