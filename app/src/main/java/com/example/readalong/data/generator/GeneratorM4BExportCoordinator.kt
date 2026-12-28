package com.example.readalong.data.generator

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class GeneratorM4BExportCoordinator(
    context: Context,
    private val repository: GeneratorRepository,
    private val chapterReader: GeneratorChapterReader,
    private val audioStore: GeneratorAudioStore,
    private val payloadKeyVault: GeneratorPayloadKeyVault,
    private val releaseAssetStager: GitHubReleaseAssetStager,
    private val jobSubmission: GeneratorJobSubmission,
) {
    private val appContext = context.applicationContext
    private val archiveBuilder = GeneratorM4BArchiveBuilder(appContext, repository, chapterReader, audioStore, payloadKeyVault)

    suspend fun submitExport(
        projectId: String,
        onProgress: (String) -> Unit = {},
        exportScope: GeneratorM4BExportScope = GeneratorM4BExportScope.FULL,
        continuationCursor: GeneratorSourceContinuationCursor? = null,
    ): GeneratorJobEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val jobId = "m4b-${exportScope.wireValue.lowercase()}-" + UUID.randomUUID().toString()
        val job = GeneratorJobEntity(
            id = jobId,
            projectId = projectId,
            segmentId = null,
            operation = "assemble-m4b",
            idempotencyKey = "m4b-export:$projectId:${exportScope.wireValue}:$jobId",
            createdAt = now,
            updatedAt = now,
        )
        val encryptedArchive = File(appContext.cacheDir, "$jobId.archive.enc")
        var releaseStaged = false
        try {
            onProgress("Verifying local audio and building encrypted archive…")
            val archive = archiveBuilder.build(projectId, encryptedArchive, exportScope, continuationCursor)
            repository.enqueueJob(job)
            onProgress("Uploading encrypted archive to temporary GitHub Release…")
            val release = releaseAssetStager.stage(jobId, archive.encryptedFile) { uploaded, total, bytes ->
                onProgress("Uploading encrypted archive chunk $uploaded of $total · ${bytes / (1024L * 1024L)} MB")
            }
            releaseStaged = true
            val chunks = JSONArray()
            release.chunks.forEach { chunk ->
                chunks.put(
                    JSONObject()
                        .put("name", chunk.name)
                        .put("url", chunk.url)
                        .put("sha256", chunk.sha256)
                        .put("bytes", chunk.bytes)
                )
            }
            val payload = JSONObject()
                .put("schema_version", 1)
                .put("project_id", projectId)
                .put("job_id", jobId)
                .put("operation", "assemble-m4b")
                .put(
                    "archive",
                    JSONObject()
                        .put("format", "zip")
                        .put("encryption", "AES-256-GCM")
                        .put("magic", "RLA1")
                        .put("aad", "readalong-audiobook-generator:asset:v1")
                        .put("sha256", archive.sha256)
                        .put("bytes", archive.bytes)
                        .put("release_id", release.releaseId)
                        .put("release_tag", release.tag)
                        .put("chunks", chunks)
                        .put("chapter_count", archive.chapterCount)
                        .put("segment_count", archive.segmentCount)
                        .put("source_chapter_count", archive.sourceChapterCount)
                        .put("source_segment_count", archive.sourceSegmentCount)
                        .put("source_audio_sha256", archive.sourceAudioSha256)
                        .put("source_audio_bytes", archive.sourceAudioBytes)
                        .put("export_scope", archive.exportScope.wireValue)
                )
                .toString()
            onProgress("Dispatching M4B assembly to GitHub Actions…")
            jobSubmission.submit(job, payload)
            GeneratorJobSyncScheduler.enqueueNow(appContext)
            job
        } catch (failure: Throwable) {
            val latest = withContext(NonCancellable) { runCatching { repository.getJob(jobId) }.getOrNull() }
            if (latest != null && latest.status in setOf("queued", "failed")) {
                withContext(NonCancellable) {
                    if (releaseStaged) runCatching { releaseAssetStager.cleanup(jobId) }
                    if (latest.status == "queued") {
                        val terminalStatus = if (failure is kotlinx.coroutines.CancellationException) "cancelled" else "failed"
                        runCatching {
                            repository.recordJobResult(
                                jobId,
                                terminalStatus,
                                error = failure.message ?: "M4B export submission did not complete.",
                            )
                        }
                    }
                }
            }
            runCatching { encryptedArchive.delete() }
            throw failure
        } finally {
            encryptedArchive.delete()
        }
    }
}
