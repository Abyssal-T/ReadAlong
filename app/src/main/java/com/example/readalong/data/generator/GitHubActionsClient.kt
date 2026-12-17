package com.example.readalong.data.generator

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GeneratorWorkflowRun(
    val id: Long,
    val name: String,
    val status: String,
    val conclusion: String?,
    val htmlUrl: String,
    val createdAt: String,
    val headSha: String,
)

/**
 * Narrow GitHub Actions REST client. It accepts only metadata; job bytes must first be
 * encrypted and uploaded to a short-lived transfer URL by the separate transport adapter.
 */
interface GeneratorWorkflowRunSource {
    suspend fun recentRuns(limit: Int): List<GeneratorWorkflowRun>
}

interface GeneratorActionsClient : GeneratorWorkflowRunSource {
    suspend fun dispatch(
        projectId: String,
        jobId: String,
        operation: String,
        payloadUrl: String,
        payloadSha256: String,
    )
}

class GitHubActionsClient(
    private val tokenVault: GitHubTokenVault,
    private val owner: String = "Abyssal-T",
    private val repository: String = "ReadAlong",
    private val workflowFile: String = "audiobook-generator.yml",
    private val ref: String = "feature/full-cast-audiobook-generator",
) : GeneratorActionsClient {
    private val apiRoot = "https://api.github.com/repos/$owner/$repository"

    override suspend fun dispatch(
        projectId: String,
        jobId: String,
        operation: String,
        payloadUrl: String,
        payloadSha256: String,
    ) = withContext(Dispatchers.IO) {
        require(projectId.matches(ID_PATTERN) && jobId.matches(ID_PATTERN)) { "Invalid project/job identifier" }
        require(operation in OPERATIONS) { "Unsupported generator operation" }
        require(payloadUrl.startsWith("https://") && payloadUrl.length <= 2_048) { "Payload URL must be HTTPS" }
        require(payloadSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid payload checksum" }
        val body = JSONObject()
            .put("ref", ref)
            .put("inputs", JSONObject()
                .put("project_id", projectId)
                .put("job_id", jobId)
                .put("operation", operation)
                .put("payload_url", payloadUrl)
                .put("payload_sha256", payloadSha256))
        request("POST", "/actions/workflows/$workflowFile/dispatches", body.toString(), expected = setOf(204))
        Unit
    }

    override suspend fun recentRuns(limit: Int): List<GeneratorWorkflowRun> = withContext(Dispatchers.IO) {
        require(limit in 1..100)
        val branch = URLEncoder.encode(ref, "UTF-8")
        val json = request(
            "GET",
            "/actions/workflows/$workflowFile/runs?branch=$branch&event=workflow_dispatch&per_page=$limit",
            null,
            expected = setOf(200),
        )
        val array = JSONObject(json).optJSONArray("workflow_runs") ?: JSONArray()
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                add(
                    GeneratorWorkflowRun(
                        id = item.optLong("id"),
                        name = item.optString("display_title", item.optString("name")),
                        status = item.optString("status", "unknown"),
                        conclusion = item.optString("conclusion").takeUnless { it == "null" || it.isBlank() },
                        htmlUrl = item.optString("html_url"),
                        createdAt = item.optString("created_at"),
                        headSha = item.optString("head_sha"),
                    )
                )
            }
        }
    }

    private suspend fun request(method: String, path: String, body: String?, expected: Set<Int>): String {
        val token = tokenVault.read() ?: error("Add a GitHub token with Actions: write permission first.")
        val connection = URL(apiRoot + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("User-Agent", "ReadAlong-Audiobook-Generator")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in expected) {
                val detail = (if (status >= 400) connection.errorStream else connection.inputStream)
                    ?.bufferedReader()?.use { it.readText() }?.take(1_000).orEmpty()
                // Never include authorization headers or signed payload URLs in error messages.
                error("GitHub Actions request failed (HTTP $status). ${detail.substringBefore("payload_url").take(500)}")
            }
            return if (status == 204) "" else connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        private val OPERATIONS = setOf("validate-project", "analyze-chapter", "design-voice", "generate-segment", "align-segment", "assemble-m4b")
    }
}
