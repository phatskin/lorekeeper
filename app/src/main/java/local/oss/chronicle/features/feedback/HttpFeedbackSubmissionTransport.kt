package local.oss.chronicle.features.feedback

import android.content.Context
import android.util.Base64
import java.io.File
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/** HTTPS-only transport. It carries no shared secret; abuse controls live on the backend. */
class HttpFeedbackSubmissionTransport(
    private val context: Context,
    baseUrl: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) : FeedbackSubmissionTransport {
    private val baseEndpoint = baseUrl.trimEnd('/')
    private val appsScriptEndpoint = baseEndpoint.contains("script.google.com/macros/s/", ignoreCase = true)
    private val endpoint = if (appsScriptEndpoint) baseEndpoint else "$baseEndpoint/api/v1/reports"
    private val httpsConfigured = baseUrl.startsWith("https://", ignoreCase = true)

    override suspend fun submit(report: FeedbackReport): SubmissionResult {
        if (!httpsConfigured) return SubmissionResult.Rejected("https_required")
        val normalized = report.normalizedForSubmission()
        if (appsScriptEndpoint) return submitToAppsScript(normalized)
        return submitToNodeBackend(normalized)
    }

    private suspend fun submitToNodeBackend(report: FeedbackReport): SubmissionResult {
        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "report",
                "report.json",
                FeedbackReportCodec.toJson(report).toRequestBody("application/json".toMediaType()),
            )
        report.attachments.forEachIndexed { index, attachment ->
            val file = resolveAttachment(attachment.relativePath)
                ?: return SubmissionResult.Retryable("attachment_missing")
            if (file.length() > ATTACHMENT_MAX_BYTES) return SubmissionResult.Rejected("attachment_too_large")
            builder.addFormDataPart(
                "attachment_$index",
                attachment.displayName,
                file.asRequestBody(attachment.mimeType.toMediaType()),
            )
        }
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("Idempotency-Key", report.reportId)
            .post(builder.build())
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty().take(RESPONSE_LIMIT)
                when {
                    response.code == 200 || response.code == 201 -> accepted(report, responseBody)
                    response.code == 408 || response.code == 425 || response.code == 429 || response.code >= 500 ->
                        SubmissionResult.Retryable("http_${response.code}", parseRetryAfter(response.header("Retry-After")))
                    else -> SubmissionResult.Rejected(errorReason(response.code, responseBody))
                }
            }
        } catch (_: IOException) {
            SubmissionResult.Retryable("network_unavailable")
        } catch (_: IllegalArgumentException) {
            SubmissionResult.Rejected("invalid_backend_response")
        }
    }

    override suspend fun delete(reportId: String, capability: String): SubmissionResult {
        if (!httpsConfigured) return SubmissionResult.Rejected("https_required")
        if (appsScriptEndpoint) return deleteFromAppsScript(reportId, capability)
        val request = Request.Builder().url(endpoint + "/" + reportId).header("Accept", "application/json").header("Authorization", "Bearer $capability").delete().build()
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 204 -> SubmissionResult.Accepted(reportId, "DELETED")
                    response.code == 408 || response.code == 425 || response.code == 429 || response.code >= 500 -> SubmissionResult.Retryable("http_${response.code}", parseRetryAfter(response.header("Retry-After")))
                    else -> SubmissionResult.Rejected("http_${response.code}")
                }
            }
        } catch (_: IOException) { SubmissionResult.Retryable("network_unavailable") }
    }

    override suspend fun submitSupplementaryDiagnostics(reportId: String, capability: String, attachment: FeedbackAttachment): SubmissionResult {
        if (!httpsConfigured) return SubmissionResult.Rejected("https_required")
        if (!appsScriptEndpoint) return SubmissionResult.NotConfigured
        val file = resolveAttachment(attachment.relativePath) ?: return SubmissionResult.Retryable("attachment_missing")
        if (file.length() > ATTACHMENT_MAX_BYTES) return SubmissionResult.Rejected("attachment_too_large")
        val payload = JSONObject().apply {
            put("action", "supplementary_diagnostics")
            put("reportId", reportId)
            put("capability", capability)
            put("attachment", JSONObject().apply {
                put("displayName", "diagnostics-10h.zip")
                put("mimeType", "application/zip")
                put("sizeBytes", file.length())
                put("base64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
            })
        }.toString()
        return postAppsScript(payload, reportId, expectedCode = "ACCEPTED")
    }

    private suspend fun submitToAppsScript(report: FeedbackReport): SubmissionResult {
        val payload = runCatching { JSONObject().apply {
            put("action", "submit")
            put("report", JSONObject(FeedbackReportCodec.toSubmissionJson(report)))
            put("attachments", JSONArray().also { array ->
                report.attachments.forEach { attachment ->
                    val file = resolveAttachment(attachment.relativePath)
                        ?: throw MissingAttachmentException()
                    if (file.length() > ATTACHMENT_MAX_BYTES) throw OversizedAttachmentException()
                    array.put(JSONObject().apply {
                        put("displayName", attachment.displayName)
                        put("mimeType", attachment.mimeType)
                        put("sizeBytes", file.length())
                        put("base64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                    })
                }
            })
        }.toString() }.getOrElse {
            return when (it) {
                is MissingAttachmentException -> SubmissionResult.Retryable("attachment_missing")
                is OversizedAttachmentException -> SubmissionResult.Rejected("attachment_too_large")
                else -> SubmissionResult.Rejected("invalid_feedback_payload")
            }
        }
        return postAppsScript(payload, report.reportId, expectedCode = "ACCEPTED")
    }

    private suspend fun deleteFromAppsScript(reportId: String, capability: String): SubmissionResult {
        val payload = JSONObject().apply {
            put("action", "delete")
            put("reportId", reportId)
            put("capability", capability)
        }.toString()
        return postAppsScript(payload, reportId, expectedCode = "DELETED")
    }

    private suspend fun postAppsScript(payload: String, reportId: String, expectedCode: String): SubmissionResult {
        // Apps Script receives the complete JSON body, including Base64 attachment data.
        // Check the encoded UTF-8 request before opening a network call so the client gives
        // the user a deterministic failure instead of relying on a server-side 413/HTML page.
        if (payload.toByteArray(Charsets.UTF_8).size.toLong() > APPS_SCRIPT_MAX_REQUEST_BYTES) {
            return SubmissionResult.Rejected("request_too_large")
        }
        val request = Request.Builder().url(endpoint).header("Accept", "application/json").post(payload.toRequestBody("application/json".toMediaType())).build()
        return try {
            // Apps Script ContentService returns a one-time 302 URL for POST responses.
            // OkHttp's normal redirect handling can replay the POST or turn it into a
            // request that returns Google's HTML error page. Walk this one redirect as
            // a GET and keep application-level acknowledgement authoritative.
            val redirectSafeClient = client.newBuilder().followRedirects(false).build()
            redirectSafeClient.newCall(request).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location") ?: return@use SubmissionResult.Retryable("missing_redirect_location")
                    val redirectRequest = Request.Builder().url(location).header("Accept", "application/json").get().build()
                    redirectSafeClient.newCall(redirectRequest).execute().use { redirected ->
                        parseAppsScriptResponse(redirected, reportId, expectedCode)
                    }
                } else {
                    parseAppsScriptResponse(response, reportId, expectedCode)
                }
            }
        } catch (_: IOException) { SubmissionResult.Retryable("network_unavailable") }
        catch (_: IllegalArgumentException) { SubmissionResult.Retryable("invalid_backend_response") }
    }

    private fun parseAppsScriptResponse(response: okhttp3.Response, reportId: String, expectedCode: String): SubmissionResult {
        val body = response.body?.string().orEmpty().take(RESPONSE_LIMIT)
        if (response.code == 408 || response.code == 425 || response.code == 429 || response.code >= 500) {
            return SubmissionResult.Retryable("http_${response.code}", parseRetryAfter(response.header("Retry-After")))
        }
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return SubmissionResult.Retryable("invalid_backend_response")
        val code = json.optString("code").ifBlank { "UNKNOWN" }
        if (json.optBoolean("ok", false) && code == expectedCode && json.optString("reportId") == reportId) {
            return SubmissionResult.Accepted(reportId, if (expectedCode == "DELETED") "DELETED" else "ACCEPTED", json.optString("capability").ifBlank { null })
        }
        if (json.optBoolean("retryable", false) || code == "RETRYABLE") {
            return SubmissionResult.Retryable(code, json.optLong("retryAfterMs", 0L).takeIf { it > 0L })
        }
        return SubmissionResult.Rejected(code.take(80))
    }

    private fun accepted(report: FeedbackReport, body: String): SubmissionResult {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return SubmissionResult.Rejected("invalid_backend_response")
        val remoteId = json.optString("reportId")
        val status = json.optString("status")
        if (remoteId != report.reportId || status != "ACCEPTED") return SubmissionResult.Rejected("backend_not_confirmed")
        return SubmissionResult.Accepted(remoteId, status, json.optString("capability").ifBlank { null })
    }

    private fun errorReason(code: Int, body: String): String {
        val backendError = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
        return backendError.takeIf { it.isNotBlank() }?.take(80) ?: "http_$code"
    }

    private fun parseRetryAfter(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val seconds = value.toLongOrNull()
        if (seconds != null) return seconds.coerceIn(0L, 24L * 60L * 60L) * 1000L
        val date = runCatching { java.time.Instant.parse(value) }.getOrNull() ?: return null
        return (date.toEpochMilli() - System.currentTimeMillis()).coerceIn(0L, 24L * 60L * 60L * 1000L)
    }

    private fun resolveAttachment(relativePath: String): File? {
        val root = File(context.filesDir, "feedback/attachments").canonicalFile
        val candidate = File(root, relativePath).canonicalFile
        if (candidate.path != root.path && !candidate.path.startsWith(root.path + File.separator)) return null
        return candidate.takeIf { it.isFile && it.canRead() }
    }

    companion object {
        private const val RESPONSE_LIMIT = 16 * 1024
        private const val ATTACHMENT_MAX_BYTES = 5L * 1024L * 1024L
        private const val APPS_SCRIPT_MAX_REQUEST_BYTES = 25L * 1024L * 1024L
    }

    private class MissingAttachmentException : Exception()
    private class OversizedAttachmentException : Exception()
}
