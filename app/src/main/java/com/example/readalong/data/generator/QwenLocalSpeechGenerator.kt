package com.example.readalong.data.generator

import android.content.Context
import android.app.ActivityManager
import android.os.SystemClock
import com.qwen.tts.studio.engine.QwenEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.json.JSONObject

/**
 * CPU-only, phone-local Qwen3-TTS adapter. The default path creates original synthetic voice
 * references with VoiceDesign; the optional recovery path can instead extract a reusable prompt
 * from a clean, user-selected source-audiobook clip with its verbatim transcript.
 */
data class QwenDesignedVoiceRequest(
    val castMemberId: String,
    val designPrompt: String,
    val sampleText: String = "Hello. I am the voice of this audiobook character. I will speak clearly and consistently.",
)

data class QwenDesignedVoiceBatchResult(
    val created: Int,
    val reused: Int,
    val failures: List<String>,
)

class QwenLocalSpeechGenerator(
    context: Context,
    private val repository: GeneratorRepository,
    private val voiceAssets: GeneratorVoiceAssetStore,
    private val audioStore: GeneratorAudioStore,
    private val preferences: com.example.readalong.data.preferences.AppPreferencesStore,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val modelStore = QwenModelStore(File(appContext.filesDir, "qwen3-tts-models"))
    private val operationMutex = Mutex()
    private var engine: QwenEngine? = null
    private var loadedTalker: String? = null
    private var loadedThreads: Int = -1
    private var loadedGpuMode: String = "AUTO"
    private val generationControlLock = Any()
    @Volatile private var pausedGeneration: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    @Volatile private var generationCancelRequested = false

    /** Pauses the batch after the current native synthesis has been committed locally. */
    fun pauseProjectGeneration() {
        synchronized(generationControlLock) {
            if (pausedGeneration == null) pausedGeneration = kotlinx.coroutines.CompletableDeferred()
        }
    }

    fun resumeProjectGeneration() {
        synchronized(generationControlLock) {
            pausedGeneration?.complete(Unit)
            pausedGeneration = null
        }
    }

    /** Stops after the current native synthesis; already committed segments remain reusable. */
    fun stopProjectGeneration() {
        synchronized(generationControlLock) {
            generationCancelRequested = true
            pausedGeneration?.complete(Unit)
            pausedGeneration = null
        }
    }

    private fun beginProjectGeneration() {
        synchronized(generationControlLock) {
            generationCancelRequested = false
            pausedGeneration?.complete(Unit)
            pausedGeneration = null
        }
    }

    private suspend fun awaitProjectGenerationPermission() {
        if (generationCancelRequested) throw GeneratorGenerationStoppedException()
        val gate = synchronized(generationControlLock) { pausedGeneration }
        gate?.await()
        if (generationCancelRequested) throw GeneratorGenerationStoppedException()
    }


    fun isSpeechModelReady(): Boolean = modelStore.isSpeechModelReady()
    fun isVoiceDesignModelReady(): Boolean = modelStore.isVoiceDesignReady()

    suspend fun downloadSpeechModel(onProgress: (QwenDownloadProgress) -> Unit = {}) {
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download", "Qwen CustomVoice model download requested")
        try {
            modelStore.downloadSpeechModel(onProgress)
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download", "Qwen CustomVoice model and tokenizer verified")
        } catch (failure: Exception) {
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download-error", "Qwen CustomVoice model download failed", failure)
            throw failure
        }
    }

    suspend fun downloadVoiceDesignModel(onProgress: (QwenDownloadProgress) -> Unit = {}) {
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download", "Qwen VoiceDesign model download requested")
        try {
            modelStore.downloadVoiceDesign(onProgress)
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download", "Qwen VoiceDesign model and tokenizer verified")
        } catch (failure: Exception) {
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "model-download-error", "Qwen VoiceDesign model download failed", failure)
            throw failure
        }
    }

    suspend fun createDesignedVoice(
        projectId: String,
        castMemberId: String?,
        designPrompt: String,
        sampleText: String = DEFAULT_VOICE_SAMPLE,
        onProgress: (QwenDownloadProgress) -> Unit = {},
    ): GeneratorVoiceProfileEntity = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            require(designPrompt.isNotBlank() && designPrompt.length <= 2_000) {
                "Voice description must contain 1–2,000 characters."
            }
            require(sampleText.isNotBlank() && sampleText.length <= 500) {
                "Voice sample text must contain 1–500 characters."
            }
            val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
            if (castMemberId != null) {
                val castMember = repository.getCastMember(castMemberId) ?: error("Unknown cast member.")
                require(castMember.projectId == project.id) { "Cast member belongs to another project." }
            }
            modelStore.downloadVoiceDesign(onProgress)
            modelStore.downloadSpeechModel(onProgress)
            val fingerprint = sha256("$projectId|$castMemberId|$designPrompt|$sampleText|$VOICE_DESIGN_MODEL")
            val profileId = "qwen-${fingerprint.take(32)}"
            val now = System.currentTimeMillis()
            val existing = repository.getVoiceProfile(profileId)
            if (existing?.status == "ready" && existing.referenceAudioPath != null &&
                existing.referenceAudioSha256 != null && existing.reusablePromptPath != null &&
                existing.reusablePromptSha256 != null &&
                voiceAssets.verify(existing.referenceAudioPath, existing.referenceAudioSha256) &&
                voiceAssets.verify(existing.reusablePromptPath, existing.reusablePromptSha256)
            ) {
                if (castMemberId != null) repository.assignVoiceProfile(castMemberId, profileId)
                return@withContext existing
            }
            val profile = GeneratorVoiceProfileEntity(
                id = profileId,
                projectId = projectId,
                castMemberId = castMemberId,
                designPrompt = designPrompt.trim(),
                fingerprint = fingerprint,
                provider = "qwen3-tts-android-cpu",
                modelVersion = VOICE_DESIGN_MODEL,
                status = "designing",
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            )
            repository.saveVoiceProfile(profile)
            try {
                ensureMemoryFor(modelStore.voiceDesignTalker.name, 4_500L * 1024L * 1024L, "VoiceDesign")
                val native = engineFor(modelStore.voiceDesignTalker.name)
                require(native.getModelCapabilities()?.supportsInstruction == true) {
                    "The downloaded Qwen model does not expose VoiceDesign capability."
                }
                val result = native.synthesize(
                    text = sampleText,
                    params = QwenEngine.NativeParams(
                        languageId = ENGLISH_LANGUAGE_ID,
                        instruction = designPrompt.trim(),
                        maxAudioTokens = 512,
                    ),
                )
                val samples = result.audio
                check(result.success && samples != null && samples.isNotEmpty()) {
                    result.errorMsg ?: "Qwen VoiceDesign did not return audio."
                }
                val wav = PcmWav.encode(samples, result.sampleRate)
                val referenceAsset = voiceAssets.saveReferenceAudio(profileId, wav, sha256(wav))
                val referenceFile = voiceAssets.resolve(referenceAsset.relativePath)
                ensureMemoryFor(modelStore.customVoiceTalker.name, 2_000L * 1024L * 1024L, "CustomVoice prompt extraction")
                val customVoice = engineFor(modelStore.customVoiceTalker.name)
                require(customVoice.getModelCapabilities()?.supportsCloning == true) {
                    "The downloaded Qwen CustomVoice model does not support reference-voice prompts."
                }
                val promptFile = File(appContext.cacheDir, "qwen-icl-$profileId.tmp")
                try {
                    check(customVoice.extractIclPrompt(referenceFile.absolutePath, sampleText, promptFile.absolutePath)) {
                        customVoice.getLastError() ?: "Could not create a reusable Qwen voice prompt."
                    }
                    require(promptFile.isFile && promptFile.length() in 1..(128L * 1024L * 1024L)) {
                        "Qwen returned an invalid reusable voice prompt."
                    }
                    val promptBytes = promptFile.readBytes()
                    val promptAsset = voiceAssets.saveReusablePrompt(profileId, promptBytes, sha256(promptBytes))
                    val ready = repository.commitVoiceProfileAssets(profileId, referenceAsset, promptAsset, voiceAssets)
                    if (castMemberId != null) repository.assignVoiceProfile(castMemberId, profileId)
                    ready
                } finally {
                    promptFile.delete()
                }
            } catch (failure: Throwable) {
                runCatching { repository.updateVoiceProfileStatus(profileId, "failed") }
                throw failure
            }
        }
    }

    suspend fun createDesignedVoices(
        projectId: String,
        requests: List<QwenDesignedVoiceRequest>,
        onProgress: (completed: Int, total: Int, castMemberId: String) -> Unit = { _, _, _ -> },
        onModelProgress: (QwenDownloadProgress) -> Unit = {},
    ): QwenDesignedVoiceBatchResult = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            require(requests.map { it.castMemberId }.distinct().size == requests.size) {
                "A batch can contain only one voice request per cast member."
            }
            val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
            data class Pending(val request: QwenDesignedVoiceRequest, val profileId: String)
            data class Prepared(val pending: Pending, val reference: StoredVoiceAsset)
            val pending = mutableListOf<Pending>()
            var reused = 0
            val failures = mutableListOf<String>()
            requests.forEach { request ->
                require(request.designPrompt.isNotBlank() && request.designPrompt.length <= 2_000)
                require(request.sampleText.isNotBlank() && request.sampleText.length <= 500)
                val castMember = repository.getCastMember(request.castMemberId)
                    ?: error("Unknown cast member ${request.castMemberId}.")
                require(castMember.projectId == project.id) { "Cast member belongs to another project." }
                val fingerprint = sha256("$projectId|${request.castMemberId}|${request.designPrompt}|${request.sampleText}|$VOICE_DESIGN_MODEL")
                val profileId = "qwen-${fingerprint.take(32)}"
                val existing = repository.getVoiceProfile(profileId)
                if (existing?.status == "ready" && existing.referenceAudioPath != null &&
                    existing.referenceAudioSha256 != null && existing.reusablePromptPath != null &&
                    existing.reusablePromptSha256 != null &&
                    voiceAssets.verify(existing.referenceAudioPath, existing.referenceAudioSha256) &&
                    voiceAssets.verify(existing.reusablePromptPath, existing.reusablePromptSha256)
                ) {
                    repository.assignVoiceProfile(request.castMemberId, profileId)
                    reused++
                } else {
                    repository.saveVoiceProfile(
                        GeneratorVoiceProfileEntity(
                            id = profileId,
                            projectId = projectId,
                            castMemberId = request.castMemberId,
                            designPrompt = request.designPrompt.trim(),
                            fingerprint = fingerprint,
                            provider = "qwen3-tts-android-cpu",
                            modelVersion = VOICE_DESIGN_MODEL,
                            status = "designing",
                            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                            updatedAt = System.currentTimeMillis(),
                        )
                    )
                    pending += Pending(request, profileId)
                }
            }
            if (pending.isEmpty()) return@withContext QwenDesignedVoiceBatchResult(0, reused, emptyList())

            modelStore.downloadVoiceDesign(onModelProgress)
            modelStore.downloadSpeechModel(onModelProgress)
            ensureMemoryFor(modelStore.voiceDesignTalker.name, 4_500L * 1024L * 1024L, "Batch VoiceDesign")
            val prepared = mutableListOf<Prepared>()
            var created = 0
            val designNative = engineFor(modelStore.voiceDesignTalker.name)
            require(designNative.getModelCapabilities()?.supportsInstruction == true) {
                "The downloaded Qwen model does not expose VoiceDesign capability."
            }
            pending.forEachIndexed { index, item ->
                onProgress(index, pending.size, item.request.castMemberId)
                try {
                    val result = designNative.synthesize(
                        text = item.request.sampleText,
                        params = QwenEngine.NativeParams(
                            languageId = ENGLISH_LANGUAGE_ID,
                            instruction = item.request.designPrompt.trim(),
                            maxAudioTokens = 512,
                        ),
                    )
                    val samples = result.audio
                    check(result.success && samples != null && samples.isNotEmpty()) {
                        result.errorMsg ?: "Qwen VoiceDesign did not return audio."
                    }
                    val wav = PcmWav.encode(samples, result.sampleRate)
                    val reference = voiceAssets.saveReferenceAudio(item.profileId, wav, sha256(wav))
                    prepared += Prepared(item, reference)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failures += "${item.request.castMemberId}: ${failure.message ?: "voice design failed"}"
                    runCatching { repository.updateVoiceProfileStatus(item.profileId, "failed") }
                }
            }
            if (prepared.isNotEmpty()) {
                ensureMemoryFor(modelStore.customVoiceTalker.name, 2_000L * 1024L * 1024L, "Batch CustomVoice prompt extraction")
                val customNative = engineFor(modelStore.customVoiceTalker.name)
                require(customNative.getModelCapabilities()?.supportsCloning == true) {
                    "The downloaded Qwen CustomVoice model does not support reference-voice prompts."
                }
                prepared.forEachIndexed { index, item ->
                    onProgress(index, prepared.size, item.pending.request.castMemberId)
                    val promptFile = File(appContext.cacheDir, "qwen-icl-${item.pending.profileId}.tmp")
                    try {
                        check(customNative.extractIclPrompt(
                            voiceAssets.resolve(item.reference.relativePath).absolutePath,
                            item.pending.request.sampleText.trim(),
                            promptFile.absolutePath,
                        )) {
                            customNative.getLastError() ?: "Could not create a reusable Qwen voice prompt."
                        }
                        require(promptFile.isFile && promptFile.length() in 1L..(128L * 1024L * 1024L)) {
                            "Qwen returned an invalid reusable voice prompt."
                        }
                        val promptBytes = promptFile.readBytes()
                        val prompt = voiceAssets.saveReusablePrompt(item.pending.profileId, promptBytes, sha256(promptBytes))
                        repository.commitVoiceProfileAssets(item.pending.profileId, item.reference, prompt, voiceAssets)
                        repository.assignVoiceProfile(item.pending.request.castMemberId, item.pending.profileId)
                        created++
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        failures += "${item.pending.request.castMemberId}: ${failure.message ?: "prompt extraction failed"}"
                        runCatching { repository.updateVoiceProfileStatus(item.pending.profileId, "failed") }
                    } finally {
                        promptFile.delete()
                    }
                }
            }
            QwenDesignedVoiceBatchResult(created, reused, failures)
        }
    }

    /**
     * Builds a reusable Qwen voice profile from a user-supplied reference recording.
     *
     * The reference must be a clean WAV clip and referenceTranscript must be its verbatim
     * spoken text. This is the cloning primitive used by the original-audiobook recovery flow;
     * callers are responsible for extracting a short, isolated speaker clip from an M4B.
     */
    suspend fun createClonedVoiceFromReference(
        projectId: String,
        castMemberId: String?,
        referenceWav: File,
        referenceTranscript: String,
        onProgress: (QwenDownloadProgress) -> Unit = {},
    ): GeneratorVoiceProfileEntity = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            require(referenceWav.isFile && referenceWav.length() in 44L..(20L * 1024L * 1024L)) {
                "Reference voice WAV is missing or exceeds the 20 MB limit."
            }
            require(referenceTranscript.isNotBlank() && referenceTranscript.length <= 500) {
                "Enter the exact spoken transcript for the reference clip (1–500 characters)."
            }
            val referenceBytes = referenceWav.readBytes()
            require(referenceBytes.size >= 44 &&
                String(referenceBytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(referenceBytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
                "Reference audio must be a valid RIFF/WAVE recording."
            }
            val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
            if (castMemberId != null) {
                val castMember = repository.getCastMember(castMemberId) ?: error("Unknown cast member.")
                require(castMember.projectId == project.id) { "Cast member belongs to another project." }
            }
            val referenceSha = sha256(referenceBytes)
            val fingerprint = sha256("$projectId|$castMemberId|$referenceSha|$referenceTranscript|$modelStore.customVoiceTalker.name")
            val profileId = "clone-${fingerprint.take(32)}"
            val existing = repository.getVoiceProfile(profileId)
            if (existing?.status == "ready" && existing.reusablePromptPath != null &&
                existing.reusablePromptSha256 != null &&
                voiceAssets.verify(existing.reusablePromptPath, existing.reusablePromptSha256)
            ) {
                if (castMemberId != null) repository.assignVoiceProfile(castMemberId, profileId)
                return@withContext existing
            }

            modelStore.downloadSpeechModel(onProgress)
            ensureMemoryFor(modelStore.customVoiceTalker.name, 2_000L * 1024L * 1024L, "Reference voice prompt extraction")
            val referenceAsset = voiceAssets.saveReferenceAudio(profileId, referenceBytes, referenceSha)
            val profile = GeneratorVoiceProfileEntity(
                id = profileId,
                projectId = projectId,
                castMemberId = castMemberId,
                designPrompt = "Voice cloned from a user-provided reference recording.",
                referenceAudioPath = referenceAsset.relativePath,
                referenceAudioSha256 = referenceAsset.sha256,
                referenceTranscript = referenceTranscript.trim(),
                fingerprint = fingerprint,
                provider = "qwen3-tts-android-cpu-reference-clone",
                modelVersion = modelStore.customVoiceTalker.name,
                status = "designing",
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
            )
            repository.saveVoiceProfile(profile)
            val promptFile = File(appContext.cacheDir, "qwen-clone-$profileId.tmp")
            try {
                val native = engineFor(modelStore.customVoiceTalker.name)
                require(native.getModelCapabilities()?.supportsCloning == true) {
                    "The downloaded Qwen CustomVoice model does not expose reference-voice cloning."
                }
                check(native.extractIclPrompt(
                    voiceAssets.resolve(referenceAsset.relativePath).absolutePath,
                    referenceTranscript.trim(),
                    promptFile.absolutePath,
                )) {
                    native.getLastError() ?: "Qwen could not extract a reusable prompt from the reference recording."
                }
                require(promptFile.isFile && promptFile.length() in 1L..(128L * 1024L * 1024L)) {
                    "Qwen returned an invalid reusable voice prompt."
                }
                val promptBytes = promptFile.readBytes()
                val promptAsset = voiceAssets.saveReusablePrompt(profileId, promptBytes, sha256(promptBytes))
                val ready = repository.commitVoiceProfileAssets(profileId, referenceAsset, promptAsset, voiceAssets)
                if (castMemberId != null) repository.assignVoiceProfile(castMemberId, profileId)
                ready
            } catch (failure: Throwable) {
                runCatching { repository.updateVoiceProfileStatus(profileId, "failed") }
                throw failure
            } finally {
                promptFile.delete()
            }
        }
    }

    suspend fun generateSegment(
        segmentId: String,
        onProgress: QwenEngine.ProgressCallback? = null,
    ): GeneratorSegmentEntity = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "speech-generation", "Starting local speech generation; segment=$segmentId")
            val segment = repository.getSegment(segmentId) ?: error("Unknown audiobook segment.")
            val narrator = repository.getCastMembers(segment.projectId).firstOrNull { it.castRole == "narrator" }
                ?: error("The recovered narrator profile is missing.")
            val profileId = narrator.voiceProfileId ?: error("The cloned narrator voice is not ready.")
            repository.enforceSingleNarratorVoice(segment.projectId, narrator.id, profileId)
            val refreshedSegment = repository.getSegment(segmentId) ?: error("Audiobook segment disappeared.")
            if (refreshedSegment.audioPath != null && refreshedSegment.audioSha256 != null && audioStore.verifySegment(segmentId)) {
                return@withContext refreshedSegment
            }
            if (refreshedSegment.audioPath != null || refreshedSegment.audioSha256 != null) {
                audioStore.clearInvalidSegmentAudio(segmentId)
            }
            require(refreshedSegment.sourceText.isNotBlank()) { "Cannot synthesize an empty segment." }
            require(refreshedSegment.sourceText.length <= MAX_SEGMENT_CHARACTERS) {
                "This segment is too long for one synthesis request. Split it into smaller resumable segments first."
            }
            val profile = repository.getVoiceProfile(profileId) ?: error("Cloned narrator voice profile is missing.")
            require(profile.projectId == refreshedSegment.projectId) { "Narrator voice profile belongs to another project." }
            require(profile.status == "ready") { "The cloned narrator voice is not ready yet." }
            val promptPath = profile.reusablePromptPath ?: error("Voice profile has no reusable Qwen prompt.")
            val promptSha = profile.reusablePromptSha256 ?: error("Voice profile prompt checksum is missing.")
            require(voiceAssets.verify(promptPath, promptSha)) { "Reusable Qwen voice prompt failed checksum verification." }
            modelStore.downloadSpeechModel()
            ensureMemoryFor(modelStore.customVoiceTalker.name, 2_000L * 1024L * 1024L, "CustomVoice speech")
            val native = engineFor(modelStore.customVoiceTalker.name)
            require(native.getModelCapabilities()?.supportsCloning == true) {
                "The downloaded Qwen CustomVoice model does not expose reference-voice cloning."
            }
            val reusablePrompt = voiceAssets.resolve(promptPath)
            native.setProgressCallback(onProgress)
            repository.beginSegmentGeneration(segmentId)
            try {
                val instructionStartedAt = SystemClock.elapsedRealtime()
                val performanceInstruction = buildPerformanceInstruction(refreshedSegment)
                val instructionMs = SystemClock.elapsedRealtime() - instructionStartedAt
                val synthesisStartedAt = SystemClock.elapsedRealtime()
                val maxAudioTokens = (refreshedSegment.sourceText.length * 2).coerceIn(256, 4_096)
                val result = native.synthesizeWithIclPrompt(
                    text = refreshedSegment.sourceText,
                    iclPromptPath = reusablePrompt.absolutePath,
                    params = QwenEngine.NativeParams(
                        languageId = ENGLISH_LANGUAGE_ID,
                        instruction = performanceInstruction,
                        maxAudioTokens = maxAudioTokens,
                    ),
                )
                val synthesisWallMs = SystemClock.elapsedRealtime() - synthesisStartedAt
                val samples = result.audio
                check(result.success && samples != null && samples.isNotEmpty()) {
                    result.errorMsg ?: "Qwen CustomVoice did not return speech audio."
                }
                val audioDurationMs = samples.size.toLong() * 1_000L / result.sampleRate.coerceAtLeast(1)
                val realtimeFactor = if (audioDurationMs > 0) result.timeMs.toDouble() / audioDurationMs else 0.0
                val wavStartedAt = SystemClock.elapsedRealtime()
                val wav = PcmWav.encode(samples, result.sampleRate)
                val wavEncodeMs = SystemClock.elapsedRealtime() - wavStartedAt
                val commitStartedAt = SystemClock.elapsedRealtime()
                val saved = audioStore.commitSegmentAudio(segmentId, wav, sha256(wav))
                val commitMs = SystemClock.elapsedRealtime() - commitStartedAt
                val words = refreshedSegment.sourceText.trim().split(Regex("\\s+")).size
                com.example.readalong.data.diagnostics.DebugLog.record(
                    appContext,
                    "speech-generation-performance",
                    "Segment timing; segment=$segmentId; chars=${refreshedSegment.sourceText.length}; words=$words; audioMs=$audioDurationMs; nativeMs=${result.timeMs}; synthesisWallMs=$synthesisWallMs; instructionMs=$instructionMs; wavEncodeMs=$wavEncodeMs; storageCommitMs=$commitMs; realtimeFactor=${"%.2f".format(java.util.Locale.US, realtimeFactor)}; maxAudioTokens=$maxAudioTokens; backend=${native.getActiveBackendName() ?: "unknown"}; compiledBackendMask=${native.getCompiledBackendMask()}; cpuThreads=${native.getCpuThreads()}; sampleRate=${result.sampleRate}"
                )
                com.example.readalong.data.diagnostics.DebugLog.record(appContext, "speech-generation", "Local speech generation saved and verified; segment=$segmentId; bytes=${wav.size}")
                saved
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                runCatching { repository.failSegmentGeneration(segmentId) }
                com.example.readalong.data.diagnostics.DebugLog.record(appContext, "speech-generation", "Local speech generation cancelled; segment=$segmentId")
                throw cancelled
            } catch (failure: Exception) {
                runCatching { repository.failSegmentGeneration(segmentId) }
                com.example.readalong.data.diagnostics.DebugLog.record(appContext, "speech-generation-error", "Local speech generation failed; segment=$segmentId", failure)
                throw failure
            } finally {
                native.setProgressCallback(null)
            }
        }
    }

    suspend fun generateChapterSegments(
        projectId: String,
        chapterId: String,
        onSegment: (completed: Int, total: Int, segmentId: String) -> Unit = { _, _, _ -> },
    ): Int {
        repository.recoverInterruptedSegmentGeneration(projectId)
        val total = repository.getChapterSegmentCount(projectId, chapterId)
        require(total > 0) { "Plan this chapter's segments before generating speech." }

        // Validate the complete chapter before generating any audio, but retain only one page.
        var offset = 0
        while (offset < total) {
            val page = repository.getChapterSegmentPage(projectId, chapterId, offset)
            require(page.isNotEmpty()) { "Chapter segment paging ended unexpectedly." }
            requireReadyVoices(page, "chapter")
            offset += page.size
        }

        beginProjectGeneration()
        var completed = 0
        offset = 0
        while (offset < total) {
            val page = repository.getChapterSegmentPage(projectId, chapterId, offset)
            require(page.isNotEmpty()) { "Chapter segment paging ended unexpectedly during generation." }
            page.forEach { segment ->
                awaitProjectGenerationPermission()
                generateSegment(segment.id)
                completed++
                onSegment(completed, total, segment.id)
            }
            offset += page.size
        }
        require(completed == total) { "Chapter segment count changed while speech was being generated." }
        return completed
    }

    suspend fun generateProjectSegments(
        projectId: String,
        onSegment: (completed: Int, total: Int, segmentId: String) -> Unit = { _, _, _ -> },
    ): Int {
        repository.recoverInterruptedSegmentGeneration(projectId)
        val total = repository.getProjectSegmentCount(projectId)
        val chapterCount = repository.getChapterCount(projectId)
        require(total > 0 && chapterCount > 0) { "Plan speech segments for the analyzed chapters first." }

        // Preflight every page first so an unassigned voice in a later chapter cannot leave an
        // unexpectedly half-generated book. Neither pass materializes the full chapter/segment set.
        var validatedSegments = 0
        var chapterOffset = 0
        while (chapterOffset < chapterCount) {
            val chapters = repository.getChapterPage(projectId, chapterOffset)
            require(chapters.isNotEmpty()) { "Chapter paging ended unexpectedly during generation preflight." }
            for (chapter in chapters) {
                val chapterSegments = repository.getChapterSegmentCount(projectId, chapter.id)
                var segmentOffset = 0
                while (segmentOffset < chapterSegments) {
                    val page = repository.getChapterSegmentPage(projectId, chapter.id, segmentOffset)
                    require(page.isNotEmpty()) { "Segment paging ended unexpectedly during generation preflight." }
                    requireReadyVoices(page, "project")
                    validatedSegments += page.size
                    segmentOffset += page.size
                }
            }
            chapterOffset += chapters.size
        }
        require(validatedSegments == total) { "Project segment count changed during generation preflight." }

        beginProjectGeneration()
        var completed = 0
        chapterOffset = 0
        while (chapterOffset < chapterCount) {
            val chapters = repository.getChapterPage(projectId, chapterOffset)
            require(chapters.isNotEmpty()) { "Chapter paging ended unexpectedly during generation." }
            for (chapter in chapters) {
                val chapterSegments = repository.getChapterSegmentCount(projectId, chapter.id)
                var segmentOffset = 0
                while (segmentOffset < chapterSegments) {
                    val page = repository.getChapterSegmentPage(projectId, chapter.id, segmentOffset)
                    require(page.isNotEmpty()) { "Segment paging ended unexpectedly during generation." }

                    page.forEach { segment ->
                        awaitProjectGenerationPermission()
                        generateSegment(segment.id)
                        completed++
                        onSegment(completed, total, segment.id)
                    }
                    segmentOffset += page.size
                }
            }
            chapterOffset += chapters.size
        }
        require(completed == total) { "Project segment count changed while speech was being generated." }
        return completed
    }

    private suspend fun requireReadyVoices(segments: List<GeneratorSegmentEntity>, scope: String) {
        val projectId = segments.firstOrNull()?.projectId ?: return
        val narrator = repository.getCastMembers(projectId).firstOrNull { it.castRole == "narrator" }
            ?: error("The original audiobook narrator has not been recovered.")
        val profileId = narrator.voiceProfileId
            ?: error("Recover the single narrator voice from the original audiobook before generating.")
        repository.enforceSingleNarratorVoice(projectId, narrator.id, profileId)
        val pending = segments.filterNot { segment ->
            segment.audioPath != null && audioStore.verifySegment(segment.id)
        }
        if (pending.isEmpty()) return
        val profile = repository.getVoiceProfile(profileId)
            ?: error("The cloned narrator voice profile is missing.")
        require(profile.status == "ready" && !profile.reusablePromptPath.isNullOrBlank() &&
            !profile.reusablePromptSha256.isNullOrBlank() &&
            voiceAssets.verify(profile.reusablePromptPath, profile.reusablePromptSha256)) {
            "The cloned narrator voice is not ready. Recover the voice from the original audiobook first."
        }
    }

    private fun parseSegmentSourceRange(stableKey: String, chapterId: String): Pair<Int, Int>? {
        val suffix = stableKey.removePrefix("$chapterId:")
        if (suffix == stableKey) return null
        val parts = suffix.split(':')
        val blockOrdinal = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val charStart = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return blockOrdinal to charStart
    }

    private suspend fun buildPerformanceInstruction(segment: GeneratorSegmentEntity): String {
        val chapter = repository.getChapter(segment.chapterId)
        val chapterAnalysis = chapter?.analysisJson?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
        val keyParts = segment.stableKey.split(':')
        val blockOrdinal = keyParts.getOrNull(keyParts.lastIndex - 2)?.toIntOrNull()
        val relativeBlockOrdinal = blockOrdinal?.minus(chapter?.sourceStart ?: 0)
        val charStart = keyParts.getOrNull(keyParts.lastIndex - 1)?.toIntOrNull()
        val performance = if (chapterAnalysis != null && relativeBlockOrdinal != null && charStart != null) {
            val chunks = chapterAnalysis.optJSONArray("chunks") ?: org.json.JSONArray()
            (0 until chunks.length()).asSequence()
                .mapNotNull { chunks.optJSONObject(it) }
                .firstOrNull { record ->
                    val cursor = record.optJSONObject("chunk") ?: return@firstOrNull false
                    val startBlock = cursor.optInt("block_offset", -1)
                    val startChar = cursor.optInt("char_offset", 0)
                    val nextBlock = cursor.optInt("next_block_offset", startBlock)
                    val nextChar = cursor.optInt("next_char_offset", 0)
                    val afterStart = relativeBlockOrdinal > startBlock || (relativeBlockOrdinal == startBlock && charStart >= startChar)
                    val beforeEnd = relativeBlockOrdinal < nextBlock || (relativeBlockOrdinal == nextBlock && charStart < nextChar)
                    afterStart && beforeEnd
                }?.optJSONObject("performance")
        } else null
        val mood = performance?.optString("scene_mood")?.takeIf { it.isNotBlank() } ?: "infer from the passage"
        val pacing = performance?.optString("narration_pacing")?.takeIf { it.isNotBlank() } ?: "follow the sentence rhythm"
        val intensity = performance?.optString("emotional_intensity")?.takeIf { it.isNotBlank() } ?: "expressive but controlled"
        val scene = performance?.optString("scene_summary")?.trim()?.take(180).orEmpty()
        val dialogueDirection = runCatching {
            val analysis = chapterAnalysis
            val chunks = analysis?.optJSONArray("chunks")
            val sourceRange = parseSegmentSourceRange(segment.stableKey, segment.chapterId)
            val relativeBlock = sourceRange?.first?.minus(chapter?.sourceStart ?: 0)
            val matchingChunk = if (chunks != null && sourceRange != null && relativeBlock != null) {
                (0 until chunks.length()).mapNotNull { chunks.optJSONObject(it) }.firstOrNull { chunk ->
                    val range = chunk.optJSONObject("chunk") ?: chunk
                    val startBlock = range.optInt("block_offset", -1)
                    val startChar = range.optInt("char_offset", 0)
                    val endBlock = range.optInt("next_block_offset", Int.MAX_VALUE)
                    val endChar = range.optInt("next_char_offset", Int.MAX_VALUE)
                    val afterStart = relativeBlock > startBlock ||
                        (relativeBlock == startBlock && sourceRange.second >= startChar)
                    val beforeEnd = relativeBlock < endBlock ||
                        (relativeBlock == endBlock && sourceRange.second < endChar)
                    afterStart && beforeEnd
                }
            } else null
            val dialogue = matchingChunk?.optJSONArray("dialogue") ?: analysis?.optJSONArray("dialogue")
            val normalizedText = segment.sourceText.lowercase().replace(Regex("\\s+"), " ")
            val names = linkedSetOf<String>()
            if (dialogue != null) {
                val cast = repository.getCastMembers(segment.projectId).associateBy { it.id }
                for (index in 0 until dialogue.length()) {
                    val item = dialogue.optJSONObject(index) ?: continue
                    val quote = item.optString("quote").lowercase().replace(Regex("\\s+"), " ").trim()
                    if (quote.isBlank() || !normalizedText.contains(quote)) continue
                    val speakerId = item.optString("resolved_speaker_id")
                        .ifBlank { item.optString("matched_speaker_id") }
                    val name = cast[speakerId]?.displayName
                        ?: item.optString("speaker_name").takeIf { it.isNotBlank() }
                    if (!name.isNullOrBlank()) names += name
                }
            }
            names.take(4).toList()
        }.getOrNull().orEmpty()
        val character = segment.speakerId?.let { repository.getCastMember(it) }
        val characterNotes = (character?.analysisEvidence?.takeIf { it.isNotBlank() } ?: character?.notes.orEmpty())
            .replace(Regex("\\s+"), " ")
            .take(180)
        return buildString {
            append("Perform this as one consistent audiobook narrator using the saved narrator voice profile. ")
            append("Preserve the narrator's natural accent, vocal identity, and core timbre. ")
            append("Infer emotion, tension, character intent, and scene changes from the text itself. ")
            append("Vary tone, pitch contour, pace, emphasis, warmth, and pauses naturally as a skilled human audiobook narrator would, while keeping one unmistakable narrator identity. ")
            append("Never turn dialogue characters into separate speakers or exaggerated caricatures. ")
            append("Scene mood: ").append(mood).append("; pacing: ").append(pacing)
                .append("; emotional intensity: ").append(intensity).append(". ")
            if (scene.isNotBlank()) append("Immediate story context: ").append(scene).append(". ")
            if (dialogueDirection.isNotEmpty()) {
                append("Dialogue in this passage is attributed to ")
                    .append(dialogueDirection.joinToString(", "))
                    .append(". Keep the same narrator identity; use subtle, context-appropriate character inflections for each line without creating separate voices. ")
            }
            if (character != null) {
                append("This passage is attributed to ").append(character.displayName).append(". ")
                if (characterNotes.isNotBlank()) {
                    append("Use only subtle, text-grounded changes in pitch, warmth, and rhythm informed by: ")
                    append(characterNotes).append(". ")
                }
                append("Keep the same narrator voice and accent; do not create a separate voice or caricature.")
            } else {
                append("Use clear phrasing and meaningful pauses; let the passage's emotion guide delivery.")
            }
        }.take(900)
    }

    private suspend fun ensureMemoryFor(talkerName: String, minimumBytes: Long, modelLabel: String) {
        val prefs = preferences.preferences.first()
        val configuredThreads = prefs.generatorCpuThreads
        val desiredThreads = if (configuredThreads == 0) Runtime.getRuntime().availableProcessors().coerceAtMost(6).coerceAtLeast(1) else configuredThreads.coerceIn(1, 8)
        if (loadedTalker == talkerName && loadedThreads == desiredThreads &&
            loadedGpuMode == prefs.generatorGpuMode && engine != null) return
        engine?.close()
        engine = null
        loadedTalker = null
        loadedThreads = -1
        loadedGpuMode = prefs.generatorGpuMode
        val reserve = prefs.generatorRamReserveMb.toLong() * 1024L * 1024L
        requireAvailableMemory(minimumBytes + reserve, modelLabel)
    }

    private fun requireAvailableMemory(minimumBytes: Long, modelLabel: String) {
        val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        require(memory.availMem >= minimumBytes) {
            "$modelLabel needs about ${minimumBytes / (1024L * 1024L)} MB of free RAM. Close other apps and try again."
        }
    }

    private suspend fun engineFor(talkerName: String): QwenEngine {
        val prefs = preferences.preferences.first()
        val configuredThreads = prefs.generatorCpuThreads
        val threads = if (configuredThreads == 0) Runtime.getRuntime().availableProcessors().coerceAtMost(6).coerceAtLeast(1) else configuredThreads.coerceIn(1, 8)
        val gpuMode = prefs.generatorGpuMode
        if (engine != null && loadedTalker == talkerName && loadedThreads == threads && loadedGpuMode == gpuMode) return engine!!
        engine?.close()
        engine = null
        loadedTalker = null
        loadedThreads = -1
        val modelLoadStartedAt = SystemClock.elapsedRealtime()
        val native = QwenEngine()
        val requestedBackend = when (gpuMode) {
            "CPU" -> QwenEngine.BACKEND_CPU
            "GPU" -> QwenEngine.BACKEND_GPU
            else -> QwenEngine.BACKEND_AUTO
        }
        val backendApplied = native.setBackendPreference(requestedBackend)
        if (!backendApplied && requestedBackend != QwenEngine.BACKEND_CPU) {
            native.setBackendPreference(QwenEngine.BACKEND_CPU)
        }
        native.setCpuThreads(threads)
        val modelPath = modelStore.modelDirectory().absolutePath
        var activeEngine = native
        val loaded = runCatching { native.loadModels(modelPath, talkerName) }.getOrDefault(false)
        if (!loaded && gpuMode != "CPU") {
            val gpuError = native.getLastError()
            native.close()
            val cpu = QwenEngine()
            check(cpu.setBackendPreference(QwenEngine.BACKEND_CPU)) { "Qwen CPU backend is unavailable." }
            cpu.setCpuThreads(threads)
            check(cpu.loadModels(modelPath, talkerName)) {
                cpu.getLastError() ?: gpuError ?: "Could not load Qwen model $talkerName."
            }
            activeEngine = cpu
            com.example.readalong.data.diagnostics.DebugLog.record(
                appContext, "speech-generation",
                "GPU backend could not load the narrator model; continued with CPU.",
            )
        } else {
            check(loaded) { native.getLastError() ?: "Could not load Qwen model $talkerName." }
        }
        engine = activeEngine
        loadedTalker = talkerName
        loadedThreads = threads
        loadedGpuMode = gpuMode
        val modelLoadMs = SystemClock.elapsedRealtime() - modelLoadStartedAt
        com.example.readalong.data.diagnostics.DebugLog.record(
            appContext, "speech-generation-performance",
            "Qwen model ready; talker=$talkerName; loadMs=$modelLoadMs; requestedBackend=$gpuMode; activeBackend=${activeEngine.getActiveBackendName() ?: "unknown"}; compiledBackendMask=${activeEngine.getCompiledBackendMask()}; requestedCpuThreads=$threads; activeCpuThreads=${activeEngine.getCpuThreads()}; availableProcessors=${Runtime.getRuntime().availableProcessors()}",
        )
        com.example.readalong.data.diagnostics.DebugLog.record(
            appContext, "speech-generation",
            "Qwen backend ready: requested=$gpuMode; active=${activeEngine.getActiveBackendName() ?: "unknown"}; compiledMask=${activeEngine.getCompiledBackendMask()}",
        )
        return activeEngine
    }

    override fun close() {
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "speech-generation", "Closing local Qwen inference engine")
        engine?.close()
        engine = null
        loadedTalker = null
        loadedThreads = -1
        loadedGpuMode = "AUTO"
    }

    private fun sha256(value: String): String = sha256(value.toByteArray(Charsets.UTF_8))

    private fun sha256(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val ENGLISH_LANGUAGE_ID = 2050
        private const val MAX_SEGMENT_CHARACTERS = 2_000
        private const val VOICE_DESIGN_MODEL = "Qwen3-TTS-1.7B-VoiceDesign-Q4_K_M"
        private const val DEFAULT_VOICE_SAMPLE =
            "Hello. I am the voice of this audiobook character. I will speak clearly and consistently."
    }
}

private object PcmWav {
    fun encode(samples: FloatArray, sampleRate: Int): ByteArray {
        require(samples.isNotEmpty()) { "No speech samples to encode." }
        require(sampleRate in 8_000..96_000) { "Unexpected Qwen sample rate: $sampleRate." }
        val dataBytes = Math.multiplyExact(samples.size, 2)
        val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataBytes)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * 2)
        buffer.putShort(2)
        buffer.putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataBytes)
        samples.forEach { sample ->
            val safe = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            val pcm = (safe * if (safe < 0f) 32768f else 32767f).toInt()
            buffer.putShort(pcm.toShort())
        }
        return buffer.array()
    }
}

class GeneratorGenerationStoppedException : Exception("Speech generation stopped after the current segment. Completed audio remains saved and can be resumed.")
