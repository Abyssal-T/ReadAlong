package com.example.readalong.data.generator

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream

/** Reconciles locally checkpointed jobs with temporary GitHub Actions run state. */
data class GeneratorChapterAnalysisResult(
    val chapterId: String,
    val entityCount: Int,
    val dialogueCount: Int,
    val bytes: Int,
    val chunkIndex: Int = -1,
    val chunkJson: String? = null,
    val entitiesJson: String = "[]",
    val dialogueJson: String = "[]",
)

class GeneratorJobMonitor(
    private val repository: GeneratorRepository,
    private val runs: GeneratorWorkflowRunSource,
    private val artifacts: GeneratorArtifactSource? = null,
    private val log: (category: String, message: String, failure: Throwable?) -> Unit = { _, _, _ -> },
 ) {
    private val operationMutex = Mutex()

    suspend fun downloadChapterAnalysis(jobId: String): GeneratorChapterAnalysisResult = operationMutex.withLock {
        log("cloud-analysis", "Downloading completed analysis result; job=$jobId", null)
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
        log("cloud-analysis", "Analysis result verified and saved; job=$jobId; chapter=$chapterId; entities=${result.optJSONArray("entities")?.length() ?: 0}; dialogue=${result.optJSONArray("dialogue")?.length() ?: 0}", null)
        // The phone has the durable copy now; remove the short-lived GitHub transfer artifact.
        runCatching { artifactSource.deleteArtifact(artifact.id) }
        return GeneratorChapterAnalysisResult(
            chapterId = chapterId,
            entityCount = result.optJSONArray("entities")?.length() ?: 0,
            dialogueCount = result.optJSONArray("dialogue")?.length() ?: 0,
            bytes = resultBytes.size,
            chunkIndex = result.optJSONObject("chunk")?.optInt("chunk_index", -1) ?: -1,
            chunkJson = result.optJSONObject("chunk")?.toString(),
            entitiesJson = result.optJSONArray("entities")?.toString() ?: "[]",
            dialogueJson = result.optJSONArray("dialogue")?.toString() ?: "[]",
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


    suspend fun downloadM4BExport(
        jobId: String,
        destinationZip: File,
        exportStore: GeneratorM4BExportStore,
    ): GeneratorExportEntity = operationMutex.withLock {
        log("cloud-export", "Downloading completed M4B artifact; job=$jobId", null)
        val artifactSource = artifacts ?: error("GitHub artifact downloads are not configured.")
        val job = repository.getJob(jobId) ?: error("Unknown generator job.")
        require(job.operation == "assemble-m4b") { "This job is not an M4B export." }
        require(job.status == "succeeded") { "The M4B assembly job has not completed successfully." }
        val runId = job.remoteRunId ?: error("The completed export job has no linked GitHub run.")
        val artifactName = "generator-export-$jobId"
        val artifact = artifactSource.listArtifacts(runId).firstOrNull { it.name == artifactName }
            ?: error("M4B export artifact is not available yet.")
        require(!artifact.expired) { "M4B export artifact has expired; submit the export job again." }
        require(artifact.sizeBytes in 1..MAX_EXPORT_ARTIFACT_BYTES) { "M4B export artifact exceeds the supported size." }

        val workDir = File(destinationZip.parentFile ?: destinationZip.absoluteFile.parentFile, "export-$jobId")
        check(workDir.exists() || workDir.mkdirs()) { "Could not create temporary export folder." }
        val m4bFile = File(workDir, "audiobook.m4b")
        val resultFile = File(workDir, "generator-result.json")
        try {
            artifactSource.downloadArtifactZipToFile(artifact.id, destinationZip, MAX_EXPORT_ARTIFACT_BYTES)
            var foundM4b = false
            var foundResult = false
            ZipInputStream(FileInputStream(destinationZip)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val baseName = entry.name.substringAfterLast('/')
                    when (baseName) {
                        "audiobook.m4b" -> {
                            check(!foundM4b) { "Artifact contains multiple M4B files." }
                            copyZipEntry(zip, m4bFile, MAX_M4B_BYTES)
                            foundM4b = true
                        }
                        "generator-result.json" -> {
                            check(!foundResult) { "Artifact contains multiple export result files." }
                            copyZipEntry(zip, resultFile, MAX_RESULT_BYTES.toLong())
                            foundResult = true
                        }
                    }
                    zip.closeEntry()
                }
            }
            require(foundM4b && foundResult) { "M4B artifact is missing its audio file or verification manifest." }
            val result = JSONObject(resultFile.readText(Charsets.UTF_8))
            require(result.optString("operation") == "assemble-m4b" &&
                result.optString("job_id") == jobId &&
                result.optString("project_id") == job.projectId
            ) { "M4B result manifest does not match the local export job." }
            val export = result.optJSONObject("export") ?: error("M4B result manifest is missing export metadata.")
            val sha = export.optString("sha256")
            val bytes = export.optLong("bytes")
            val durationMs = export.optLong("duration_ms")
            val chapterCount = export.optInt("chapter_count")
            val exportScope = export.optString("export_scope", GeneratorM4BExportScope.FULL.wireValue)
            val expectedChapters = repository.getChapters(job.projectId).sortedBy { it.ordinal }
            val sourceChapterCount = export.optInt("source_chapter_count", expectedChapters.size)
            val chapterOrder = expectedChapters.associate { it.id to it.ordinal }
            val currentSegments = repository.getSegments(job.projectId).sortedWith(
                compareBy<GeneratorSegmentEntity> { chapterOrder[it.chapterId] ?: Int.MAX_VALUE }.thenBy { it.ordinal }
            )
            val segmentCount = export.optInt("segment_count", currentSegments.size)
            val sourceSegmentCount = export.optInt("source_segment_count", currentSegments.size)
            require(sha.matches(Regex("[a-fA-F0-9]{64}")) && bytes > 0 && durationMs > 0 &&
                chapterCount > 0 && segmentCount > 0 && sourceSegmentCount == currentSegments.size && segmentCount <= sourceSegmentCount &&
                exportScope in GeneratorM4BExportScope.entries.map { it.wireValue }
            ) {
                "M4B result manifest contains invalid verification metadata."
            }
            require(m4bFile.length() == bytes) { "Downloaded M4B size does not match its verification manifest." }
            require(sourceChapterCount == expectedChapters.size && chapterCount <= sourceChapterCount) {
                "Downloaded M4B chapter count does not match the phone's indexed EPUB."
            }
            if (exportScope == GeneratorM4BExportScope.FULL.wireValue) {
                require(chapterCount == sourceChapterCount && segmentCount == currentSegments.size) {
                    "Full M4B export does not contain the complete source project."
                }
            }

            val segmentManifest = export.optJSONArray("segment_manifest") ?: JSONArray()
            val currentById = currentSegments.associateBy { it.id }
            val selectedIds = mutableListOf<String>()
            val selectedChapters = linkedSetOf<String>()
            if (segmentManifest.length() == 0 && exportScope == GeneratorM4BExportScope.FULL.wireValue) {
                // Backward compatibility for a full export job dispatched by an older app build.
                currentSegments.forEach { segment ->
                    selectedIds += segment.id
                    selectedChapters += segment.chapterId
                }
            } else {
                for (index in 0 until segmentManifest.length()) {
                    val item = segmentManifest.optJSONObject(index) ?: error("M4B segment manifest entry is invalid.")
                    val segmentId = item.optString("id")
                    val segmentSha = item.optString("sha256")
                    val chapterId = item.optString("chapter_id")
                    require(segmentId.isNotBlank() && segmentSha.matches(Regex("[a-fA-F0-9]{64}")) && chapterId.isNotBlank()) {
                        "M4B segment manifest entry is missing identity or checksum evidence."
                    }
                    val local = currentById[segmentId] ?: error("M4B export references a segment that is no longer in this project.")
                    require(local.chapterId == chapterId && local.audioSha256.equals(segmentSha, ignoreCase = true) &&
                        !local.audioPath.isNullOrBlank()
                    ) {
                        "M4B export segment evidence no longer matches the phone's saved project."
                    }
                    selectedIds += segmentId
                    selectedChapters += chapterId
                }
            }
            require(selectedIds.size == segmentCount && selectedIds.distinct().size == selectedIds.size &&
                selectedChapters.size == chapterCount
            ) {
                "M4B segment manifest counts do not match the assembled audiobook."
            }
            val projectChapterIds = expectedChapters.map { it.id }.toSet()
            require(selectedChapters.all { it in projectChapterIds }) {
                "M4B export contains a chapter that is not part of the indexed EPUB."
            }
            val selectedChapterOrdinals = expectedChapters.filter { it.id in selectedChapters }.map { it.ordinal }
            require(selectedChapterOrdinals == selectedChapterOrdinals.indices.toList()) {
                "M4B export skips a chapter before its last included chapter."
            }
            selectedIds.mapNotNull(currentById::get).groupBy { it.chapterId }.values.forEach { chapterSegments ->
                val ordinals = chapterSegments.map { it.ordinal }.sorted()
                require(ordinals == ordinals.indices.toList()) {
                    "M4B export skips a speech segment within an included chapter."
                }
            }
            val selectedIdSet = selectedIds.toSet()
            val projectOrder = currentSegments.map { it.id }.filter { it in selectedIdSet }
            require(projectOrder == selectedIds) { "M4B export segments are not in the phone's original story order." }

            val saved = exportStore.commitExport(
                projectId = job.projectId,
                sourceFile = m4bFile,
                expectedSha256 = sha,
                durationMs = durationMs,
                chapterCount = chapterCount,
                exportScope = exportScope,
                segmentIds = selectedIds,
                wordTimingManifestJson = export.optJSONArray("word_timing_manifest")?.toString(),
            )
            log("cloud-export", "Verified M4B artifact saved locally; job=$jobId; bytes=$bytes; chapters=$chapterCount; segments=$segmentCount; scope=$exportScope", null)
            withContext(NonCancellable) {
                runCatching { repository.recordJobResult(jobId, "result_saved") }
                runCatching { artifactSource.deleteArtifact(artifact.id) }
            }
            return saved
        } finally {
            destinationZip.delete()
            workDir.deleteRecursively()
        }
    }

    private fun copyZipEntry(zip: ZipInputStream, destination: File, maxBytes: Long) {
        destination.outputStream().use { output ->
            val buffer = ByteArray(256 * 1024)
            var copied = 0L
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                copied += count
                require(copied <= maxBytes) { "M4B artifact entry exceeds its size limit." }
                output.write(buffer, 0, count)
            }
            output.flush()
        }
    }

    suspend fun sync(projectId: String): List<GeneratorJobEntity> = operationMutex.withLock {
        val jobs = repository.getJobs(projectId)
        if (jobs.isEmpty()) return emptyList()
        val remoteJobs = jobs.filter {
            it.operation in setOf("analyze-chapter", "assemble-m4b") &&
                it.status in setOf("queued", "awaiting_result", "running")
        }
        if (remoteJobs.isEmpty()) return jobs
        val remoteRuns = runs.recentRuns(100)
        log("cloud-jobs", "Checking remote job states; project=$projectId; remoteJobs=${remoteJobs.size}; remoteRuns=${remoteRuns.size}", null)
        remoteJobs.forEach { job ->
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
            if (nextStatus != job.status) log("cloud-jobs", "Remote job state changed; job=${job.id}; ${job.status} -> $nextStatus", null)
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
        private const val MAX_RESULT_BYTES = 64 * 1024 * 1024
        private const val MAX_ARTIFACT_BYTES = 5 * 1024 * 1024
        private const val MAX_EXPORT_ARTIFACT_BYTES = 4L * 1024L * 1024L * 1024L
        private const val MAX_M4B_BYTES = 3L * 1024L * 1024L * 1024L
        private val CHAPTER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}
