package com.example.readalong.data.generator

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/** Reconciles locally checkpointed jobs with temporary GitHub Actions run state. */
data class GeneratorChapterAnalysisResult(
    val chapterId: String,
    val entityCount: Int,
    val dialogueCount: Int,
    val bytes: Int,
)

class GeneratorJobMonitor(
    private val repository: GeneratorRepository,
    private val runs: GeneratorWorkflowRunSource,
    private val artifacts: GeneratorArtifactSource? = null,
) {
    suspend fun downloadChapterAnalysis(jobId: String): GeneratorChapterAnalysisResult {
        val artifactSource = artifacts ?: error("GitHub artifact downloads are not configured.")
        val job = repository.getJob(jobId) ?: error("Unknown generator job.")
        require(job.status == "succeeded") { "The Gemini analysis job has not completed successfully." }
        val runId = job.remoteRunId ?: error("The completed job has no linked GitHub run.")
        val artifactName = "generator-result-$jobId"
        val artifact = artifactSource.listArtifacts(runId).firstOrNull { it.name == artifactName }
            ?: error("Gemini result artifact is not available yet.")
        require(!artifact.expired) { "Gemini result artifact has expired; submit the analysis job again." }
        require(artifact.sizeBytes in 1..MAX_ARTIFACT_BYTES.toLong()) { "Gemini result artifact exceeds the size limit." }
        val archive = artifactSource.downloadArtifactZip(artifact.id)
        require(archive.size <= MAX_ARTIFACT_BYTES) { "Gemini result archive exceeds the size limit." }
        val resultBytes = extractResultJson(archive)
        val resultJson = String(resultBytes, Charsets.UTF_8)
        val result = JSONObject(resultJson)
        val chapterId = result.optString("chapter_id")
        require(chapterId.matches(CHAPTER_ID_PATTERN)) { "Gemini result has an invalid chapter ID." }
        repository.saveChapterAnalysis(job.projectId, chapterId, resultJson)
        repository.recordJobResult(jobId, "result_saved")
        // The phone has the durable copy now; remove the short-lived GitHub transfer artifact.
        runCatching { artifactSource.deleteArtifact(artifact.id) }
        return GeneratorChapterAnalysisResult(
            chapterId = chapterId,
            entityCount = result.optJSONArray("entities")?.length() ?: 0,
            dialogueCount = result.optJSONArray("dialogue")?.length() ?: 0,
            bytes = resultBytes.size,
        )
    }

    private fun extractResultJson(archive: ByteArray): ByteArray {
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            var found: ByteArray? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && entry.name.substringAfterLast('/') == RESULT_FILE_NAME) {
                    check(found == null) { "Artifact contains multiple result files." }
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= MAX_RESULT_BYTES) { "Gemini result JSON exceeds the size limit." }
                        output.write(buffer, 0, count)
                    }
                    found = output.toByteArray()
                }
                zip.closeEntry()
            }
            return found ?: error("Gemini result JSON is missing from the artifact.")
        }
    }

    suspend fun sync(projectId: String): List<GeneratorJobEntity> {
        val jobs = repository.getJobs(projectId)
        if (jobs.isEmpty()) return emptyList()
        val remoteRuns = runs.recentRuns(100)
        jobs.filter { it.status in setOf("queued", "awaiting_result", "running") }.forEach { job ->
            val remote = remoteRuns.firstOrNull { it.name.contains(job.id) } ?: return@forEach
            val nextStatus = when (remote.status) {
                "queued" -> "queued"
                "in_progress" -> "running"
                "completed" -> when (remote.conclusion) {
                    "success" -> "succeeded"
                    "failure", "cancelled", "timed_out", "startup_failure" -> "failed"
                    else -> null
                }
                else -> null
            } ?: return@forEach
            val error = if (nextStatus == "failed") {
                "GitHub Actions job ended with ${remote.conclusion ?: "unknown"}."
            } else null
            repository.recordJobResult(
                jobId = job.id,
                status = nextStatus,
                remoteRunId = remote.id,
                error = error,
            )
        }
        return repository.getJobs(projectId)
    }

    companion object {
        private const val RESULT_FILE_NAME = "generator-result.json"
        private const val MAX_RESULT_BYTES = 2 * 1024 * 1024
        private const val MAX_ARTIFACT_BYTES = 5 * 1024 * 1024
        private val CHAPTER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}
