package com.example.readalong.data.generator

import android.content.Context
import android.app.ActivityManager
import android.net.Uri
import com.example.readalong.data.transcription.SpeechModelStore
import com.example.readalong.data.transcription.WhistleTranscriptionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.security.MessageDigest
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

data class GeneratorSourceAudioPipelineResult(
    val detectedSpeakers: Int,
    val diarizedTurns: Int,
    val transcriptPassages: Int,
    val matchedCharacters: Int,
    val recoveredVoices: Int,
    val unresolvedSpeakers: Int,
    val failures: List<String>,
)

/** One resumable, local-only operation for diarization → ASR → single narrator voice cloning. */
class GeneratorSourceAudioPipeline(
    private val context: Context,
    private val repository: GeneratorRepository,
    private val diarizationModels: SpeakerDiarizationModelStore,
    private val speechModel: SpeechModelStore,
    private val transcriptionEngine: WhistleTranscriptionEngine,
    private val speechGenerator: QwenLocalSpeechGenerator,
    private val chapterReader: GeneratorChapterReader,
    private val localAnalysisEngine: GeneratorLocalAnalysisEngine,
    private val buildFingerprint: String,
    private val cpuThreads: Int = 2,
    private val ramReserveMb: Int = 0,
) {
    private val app = context.applicationContext

    private fun requireMemoryFloor(minimumBytes: Long, stage: String) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        val reserveBytes = ramReserveMb.coerceIn(0, 1536).toLong() * 1024L * 1024L
        val requiredBytes = minimumBytes + reserveBytes
        require(!memory.lowMemory && memory.availMem >= requiredBytes) {
            "Not enough free RAM for $stage. ReadAlong needs approximately ${(requiredBytes / (1024L * 1024L))} MB free, including your selected reserve. Close other apps or lower the RAM reserve."
        }
    }

    suspend fun prepare(
        projectId: String,
        onProgress: suspend (String) -> Unit = {},
        onDiarizationDownload: (DiarizationDownloadProgress) -> Unit = {},
        onQwenDownload: (QwenDownloadProgress) -> Unit = {},
    ): GeneratorSourceAudioPipelineResult {
        var state = repository.getDiarizationState(projectId)
            ?: error("Choose the source audiobook before preparing its original voices.")
        require(state.audioUri.isNotBlank() && state.durationMs > 0L) {
            "The imported project needs its source audiobook relinked first."
        }
        check(speechModel.available()) {
            "The offline speech-recognition model could not be prepared automatically. Check your connection and retry."
        }
        if (repository.getCastMembers(projectId).none { it.castRole == "narrator" }) {
            val narrator = repository.ensureProvisionalCastMember(
                projectId, "Narrator", "Narration voice for this audiobook.",
            )
            repository.updateCastIdentity(
                narrator.id, narrator.displayName, emptyList(), narrator.notes,
                narrator.identityLocked, "narrator",
            )
        }
        var checkpoint = state.checkpointJson
        requireMemoryFloor(256L * 1024L * 1024L, "narrator recovery")
        if (!diarizationModels.status().installed) {
            onProgress("Installing verified local speaker-recognition models…")
            diarizationModels.download(onDiarizationDownload)
        }

        onProgress("Detecting speakers across the source audiobook…")
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "running")
        val diarizer = LocalSpeakerDiarizationEngine(
            context = app,
            models = diarizationModels,
            onWindowCompleted = { turns ->
                repository.saveDiarizationTurns(projectId, turns)
            },
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
            onProgress = { progress ->
                onProgress("Speaker detection: ${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s")
            },
            cpuThreads = cpuThreads,
        )
        try {
            diarizer.diarize(Uri.parse(state.audioUri), state.durationMs, checkpoint).collect { }
        } catch (cancelled: CancellationException) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "paused")
            throw cancelled
        } catch (failure: Exception) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "failed")
            throw failure
        }

        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")
        val diarizedTurnCount = repository.getSourceSpeakerTurnCount(projectId)
        val detectedSpeakers = repository.getSourceSpeakerIds(projectId).size

        try {
        requireMemoryFloor(96L * 1024L * 1024L, "offline speech recognition")
        onProgress("Transcribing source speech locally in resumable 30-second windows…")
        val transcriber = GeneratorSourceTranscriber(
            engine = transcriptionEngine,
            repository = repository,
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
            onProgress = { progress ->
                onProgress("Local transcription: ${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s")
            },
        )
        transcriber.transcribe(projectId, state.audioUri, state.durationMs, checkpoint)
        state = repository.getDiarizationState(projectId) ?: state
        checkpoint = state.checkpointJson
        val transcriptCount = repository.getSourceTranscriptCount(projectId)

        // Voice identity is independent of character analysis: the dominant source voice
        // becomes the one narrator profile, and every generated passage will use it.
        checkpoint = JSONObject(checkpoint ?: "{}")
            .put("schema_version", 1)
            .put("speaker_cast_map", JSONObject())
            .toString()
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")

        onProgress("Cloning the single narrator voice from the source audiobook locally…")
        val recovery = GeneratorSourceVoiceRecovery(app, repository, speechGenerator)
        val recovered = recovery.recover(
            projectId = projectId,
            audioUri = state.audioUri,
            durationMs = state.durationMs,
            checkpoint = checkpoint,
            onProgress = onProgress,
            onModelProgress = onQwenDownload,
            onCheckpoint = { value ->
                checkpoint = value
                repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, value, "running")
            },
        )
        repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "completed")
        return GeneratorSourceAudioPipelineResult(
            detectedSpeakers = detectedSpeakers,
            diarizedTurns = diarizedTurnCount,
            transcriptPassages = transcriptCount,
            matchedCharacters = 0,
            recoveredVoices = recovered.cloned,
            unresolvedSpeakers = recovered.skipped.size,
            failures = recovered.failures,
        )
        } catch (cancelled: CancellationException) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "paused")
            throw cancelled
        } catch (failure: Exception) {
            repository.saveDiarizationState(projectId, state.audioUri, state.durationMs, checkpoint, "failed")
            com.example.readalong.data.diagnostics.DebugLog.record(
                app, "source-audio-pipeline-error",
                "Source-audio transcription, character matching, or voice recovery failed; completed checkpoints were preserved.",
                failure,
            )
            throw failure
        }
    }
}
