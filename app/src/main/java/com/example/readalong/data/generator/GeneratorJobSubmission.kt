package com.example.readalong.data.generator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class GeneratorUploadTarget(
    val uploadUrl: String,
    val downloadUrl: String,
    val expiresAtEpochSeconds: Long,
)

data class GeneratorSubmissionResult(
    val job: GeneratorJobEntity,
    val stagedPayload: StagedGeneratorPayload?,
    val alreadySubmitted: Boolean,
)

/**
 * Persists the local checkpoint, encrypts the bounded payload, obtains short-lived transfer URLs,
 * uploads ciphertext, and dispatches only metadata to GitHub Actions.
 */
class GeneratorJobSubmission(
    private val repository: GeneratorRepository,
    private val payloadKeyVault: GeneratorPayloadKeyVault,
    private val uploader: GeneratorPayloadUploader,
    private val actions: GeneratorActionsClient,
    private val transferBroker: GeneratorTransferBrokerClient? = null,
    private val githubStager: GeneratorPayloadStager? = null,
) {
    suspend fun submit(
        job: GeneratorJobEntity,
        plaintextPayloadJson: String,
    ): GeneratorSubmissionResult = submitInternal(job, plaintextPayloadJson) { encrypted ->
        githubStager?.stage(job, encrypted) ?: run {
            val broker = requireNotNull(transferBroker) {
                "Configure GitHub encrypted payload staging or the optional transfer broker."
            }
            val target = broker.createTarget(job, encrypted)
            uploader.upload(
                encryptedPayload = encrypted,
                uploadUrl = target.uploadUrl,
                downloadUrl = target.downloadUrl,
                expiresAtEpochSeconds = target.expiresAtEpochSeconds,
            )
        }
    }

    suspend fun submit(
        job: GeneratorJobEntity,
        plaintextPayloadJson: String,
        target: GeneratorUploadTarget,
    ): GeneratorSubmissionResult = submitInternal(job, plaintextPayloadJson) { encrypted ->
        uploader.upload(
            encryptedPayload = encrypted,
            uploadUrl = target.uploadUrl,
            downloadUrl = target.downloadUrl,
            expiresAtEpochSeconds = target.expiresAtEpochSeconds,
        )
    }

    private suspend fun submitInternal(
        job: GeneratorJobEntity,
        plaintextPayloadJson: String,
        targetProvider: suspend (ByteArray) -> StagedGeneratorPayload,
    ): GeneratorSubmissionResult {
        require(job.projectId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "Invalid project ID." }
        require(job.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "Invalid job ID." }
        require(job.operation in setOf("validate-project", "analyze-chapter", "design-voice", "generate-segment", "align-segment", "assemble-m4b")) {
            "Unsupported generator job operation."
        }
        val payload = try {
            JSONObject(plaintextPayloadJson)
        } catch (_: Exception) {
            throw IllegalArgumentException("Generator job payload must be valid JSON.")
        }
        require(payload.optInt("schema_version") == 1) { "Unsupported job payload schema." }
        require(payload.optString("project_id") == job.projectId) { "Payload project ID does not match the local job." }
        require(payload.optString("job_id") == job.id) { "Payload job ID does not match the local job." }
        require(payload.optString("operation") == job.operation) { "Payload operation does not match the local job." }

        val key = payloadKeyVault.read() ?: error("Configure the encrypted payload key before submitting jobs.")
        val existing = repository.enqueueJob(job)
        if (existing.id != job.id || existing.status in setOf("running", "awaiting_result", "succeeded", "result_saved")) {
            return GeneratorSubmissionResult(existing, null, alreadySubmitted = true)
        }
        require(existing.status == "queued") {
            "This job attempt is already ${existing.status}. Create a new job ID to retry without resetting its checkpoint."
        }

        var dispatched = false
        return try {
            val encrypted = GeneratorPayloadCipher.encrypt(plaintextPayloadJson.toByteArray(Charsets.UTF_8), key)
            val staged = targetProvider(encrypted)
            actions.dispatch(
                projectId = job.projectId,
                jobId = job.id,
                operation = job.operation,
                payloadUrl = staged.downloadUrl,
                payloadSha256 = staged.sha256,
            )
            dispatched = true
            repository.recordJobResult(job.id, "awaiting_result")
            val current = repository.getJob(job.id) ?: existing
            GeneratorSubmissionResult(current, staged, alreadySubmitted = false)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (!dispatched) {
                    runCatching { githubStager?.cleanup(job) }
                } else {
                    runCatching { repository.recordJobResult(job.id, "awaiting_result") }
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            if (!dispatched) {
                runCatching { githubStager?.cleanup(job) }
                runCatching {
                    repository.recordJobResult(
                        jobId = job.id,
                        status = "failed",
                        error = failure.message ?: "Job submission failed.",
                    )
                }
            } else {
                runCatching { repository.recordJobResult(job.id, "awaiting_result") }
            }
            throw failure
        }
    }
}
