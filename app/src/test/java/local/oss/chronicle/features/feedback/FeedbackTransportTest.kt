package local.oss.chronicle.features.feedback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FeedbackTransportTest {
    @Test
    fun `only confirmed accepted response is successful`() = runBlocking {
        val result = transport(200, "{\"reportId\":\"${REPORT_ID}\",\"status\":\"ACCEPTED\",\"capability\":\"cap\"}").submit(report())

        assertThat(result).isEqualTo(SubmissionResult.Accepted(REPORT_ID, "ACCEPTED", "cap"))
    }

    @Test
    fun `successful connection without backend confirmation is rejected`() = runBlocking {
        val result = transport(200, "{}").submit(report())

        assertThat(result).isEqualTo(SubmissionResult.Rejected("backend_not_confirmed"))
    }

    @Test
    fun `server and network failures are retryable while insecure URL is rejected`() = runBlocking {
        assertThat(transport(503, "").submit(report())).isEqualTo(SubmissionResult.Retryable("http_503"))
        assertThat(HttpFeedbackSubmissionTransport(context(), "http://feedback").submit(report())).isEqualTo(SubmissionResult.Rejected("https_required"))
    }

    @Test
    fun `Apps Script uses the deployed URL directly and requires application acknowledgement`() = runBlocking {
        val seenUrls = mutableListOf<String>()
        val script = transportAt("https://script.google.com/macros/s/test/exec", 200, "{\"ok\":true,\"code\":\"ACCEPTED\",\"reportId\":\"$REPORT_ID\",\"status\":\"ACCEPTED\",\"capability\":\"cap\"}", seenUrls)

        assertThat(script.submit(report())).isEqualTo(SubmissionResult.Accepted(REPORT_ID, "ACCEPTED", "cap"))
        assertThat(seenUrls.single()).isEqualTo("https://script.google.com/macros/s/test/exec")
    }

    @Test
    fun `Apps Script request wraps the report under the report field`() = runBlocking {
        var requestBody = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            requestBody = buffer.readUtf8()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{\"ok\":true,\"code\":\"ACCEPTED\",\"reportId\":\"$REPORT_ID\",\"status\":\"ACCEPTED\"}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        HttpFeedbackSubmissionTransport(context(), "https://script.google.com/macros/s/test/exec", client).submit(report())

        val envelope = JSONObject(requestBody)
        assertThat(envelope.getString("action")).isEqualTo("submit")
        assertThat(envelope.getJSONObject("report").getString("reportId")).isEqualTo(REPORT_ID)
        assertThat(envelope.has("reportId")).isFalse()
    }

    @Test
    fun `Apps Script wire payload excludes local delivery bookkeeping for idempotent retries`() = runBlocking {
        var requestBody = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            requestBody = buffer.readUtf8()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{\"ok\":true,\"code\":\"ACCEPTED\",\"reportId\":\"$REPORT_ID\",\"status\":\"ACCEPTED\"}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        HttpFeedbackSubmissionTransport(context(), "https://script.google.com/macros/s/test/exec", client).submit(
            report().copy(
                submissionStatus = FeedbackSubmissionStatus.UPLOADING,
                lastSubmissionError = "old_error",
                submissionAttemptCount = 4,
                lastSubmissionAttemptAtMs = 123L,
                nextSubmissionAttemptAtMs = 456L,
            ),
        )

        val submitted = JSONObject(requestBody).getJSONObject("report")
        assertThat(submitted.has("submissionStatus")).isFalse()
        assertThat(submitted.has("lastSubmissionError")).isFalse()
        assertThat(submitted.has("submissionAttemptCount")).isFalse()
        assertThat(submitted.has("lastSubmissionAttemptAtMs")).isFalse()
        assertThat(submitted.has("nextSubmissionAttemptAtMs")).isFalse()
    }

    @Test
    fun `Apps Script request removes legacy bug fields from non bug reports`() = runBlocking {
        var requestBody = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body?.writeTo(buffer)
            requestBody = buffer.readUtf8()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{\"ok\":true,\"code\":\"ACCEPTED\",\"reportId\":\"$REPORT_ID\",\"status\":\"ACCEPTED\"}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        HttpFeedbackSubmissionTransport(context(), "https://script.google.com/macros/s/test/exec", client).submit(
            report().copy(type = FeedbackReportType.FEEDBACK, category = "other", stepsToReproduce = "null", contactEmail = "null"),
        )

        val submitted = JSONObject(requestBody).getJSONObject("report")
        assertThat(submitted.getString("category")).isEmpty()
        assertThat(submitted.isNull("severity")).isTrue()
        assertThat(submitted.isNull("frequency")).isTrue()
        assertThat(submitted.isNull("stepsToReproduce")).isTrue()
        assertThat(submitted.isNull("contactEmail")).isTrue()
    }

    @Test
    fun appsScriptContentRedirectIsFollowedAsGetAndParsed() = runBlocking {
        val methods = mutableListOf<String>()
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            methods += chain.request().method
            calls += 1
            if (calls == 1) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://script.googleusercontent.com/macros/echo?synthetic=1")
                    .body("".toResponseBody(null))
                    .build()
            } else {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"ok":true,"code":"ACCEPTED","reportId":"$REPORT_ID","status":"ACCEPTED"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }.build()

        val result = HttpFeedbackSubmissionTransport(context(), "https://script.google.com/macros/s/test/exec", client).submit(report())

        assertThat(result).isEqualTo(SubmissionResult.Accepted(REPORT_ID, "ACCEPTED", null))
        assertThat(methods).containsExactly("POST", "GET").inOrder()
    }

    @Test
    fun `Apps Script retryable application response is not treated as success`() = runBlocking {
        val script = transportAt("https://script.google.com/macros/s/test/exec", 200, "{\"ok\":false,\"code\":\"RETRYABLE\",\"retryable\":true,\"retryAfterMs\":5000}")

        assertThat(script.submit(report())).isEqualTo(SubmissionResult.Retryable("RETRYABLE", 5000))
    }

    @Test
    fun `Apps Script malformed acknowledgement is retryable`() = runBlocking {
        val script = transportAt("https://script.google.com/macros/s/test/exec", 200, "not-json")

        assertThat(script.submit(report())).isEqualTo(SubmissionResult.Retryable("invalid_backend_response"))
    }

    @Test
    fun `Apps Script rejects an oversized Base64 encoded request before transmission`() = runBlocking {
        val attachmentRoot = File(context().filesDir, "feedback/attachments/oversized").apply { mkdirs() }
        val files = (0 until 4).map { index ->
            File(attachmentRoot, "attachment-$index.bin").apply {
                outputStream().use { output -> output.write(ByteArray(5 * 1024 * 1024)) }
            }
        }
        var networkCalls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            networkCalls += 1
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val oversized = report().copy(
            attachments = files.mapIndexed { index, file ->
                FeedbackAttachment("attachment-$index.bin", "oversized/${file.name}", "image/png", file.length())
            },
        )

        try {
            assertThat(HttpFeedbackSubmissionTransport(context(), "https://script.google.com/macros/s/test/exec", client).submit(oversized))
                .isEqualTo(SubmissionResult.Rejected("request_too_large"))
            assertThat(networkCalls).isEqualTo(0)
        } finally {
            attachmentRoot.deleteRecursively()
        }
    }

    @Test
    fun `Apps Script deletion uses JSON action and explicit deleted acknowledgement`() = runBlocking {
        val script = transportAt("https://script.google.com/macros/s/test/exec", 200, "{\"ok\":true,\"code\":\"DELETED\",\"reportId\":\"$REPORT_ID\",\"status\":\"DELETED\"}")

        assertThat(script.delete(REPORT_ID, "cap")).isEqualTo(SubmissionResult.Accepted(REPORT_ID, "DELETED"))
    }

    @Test
    fun `old persisted statuses migrate to the durable status model`() {
        assertThat(persistedSubmissionStatus("PENDING")).isEqualTo(FeedbackSubmissionStatus.QUEUED)
        assertThat(persistedSubmissionStatus("SUBMITTING")).isEqualTo(FeedbackSubmissionStatus.UPLOADING)
        assertThat(persistedSubmissionStatus("SUBMITTED")).isEqualTo(FeedbackSubmissionStatus.ACCEPTED)
        assertThat(persistedSubmissionStatus("FAILED")).isEqualTo(FeedbackSubmissionStatus.FAILED_PERMANENTLY)
    }

    private fun transport(code: Int, body: String): HttpFeedbackSubmissionTransport {
        return transportAt("https://feedback.example", code, body)
    }

    private fun transportAt(url: String, code: Int, body: String, seenUrls: MutableList<String> = mutableListOf()): HttpFeedbackSubmissionTransport {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            seenUrls += chain.request().url.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        return HttpFeedbackSubmissionTransport(context(), url, client)
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun report() = FeedbackReport(
        reportId = REPORT_ID,
        type = FeedbackReportType.BUG,
        category = "playback_audio",
        summary = "Audio stopped",
        severity = FeedbackSeverity.MAJOR,
        frequency = FeedbackFrequency.SOMETIMES,
        description = "Audio stopped",
        stepsToReproduce = "Press play",
        expectedBehavior = "Audio plays",
        actualBehavior = "Audio stopped",
        deviceContext = DeviceContext("0.62.4", 67, "14", 34, "Example", "Phone", "arm64", "1080x2400", "COMPACT", "graphite", "WIFI", "HIGH", "NORMAL"),
        usageSummary = UsageSummary(10, true, 1, 1, 0, 0, 0, 1, 0, 0, emptyMap(), emptyMap()),
        diagnosticsIncluded = false,
        diagnosticWindowHours = 10,
        consentGiven = true,
    )

    companion object {
        private const val REPORT_ID = "11111111-1111-4111-8111-111111111111"
    }
}
