package com.example.readalong.data.generator

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import com.example.readalong.ReadAlongApplication
import com.example.readalong.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first

/**
 * Durable, foreground continuation work. WorkManager persists the request and progress across
 * navigation and process death; generated segment/audio checkpoints remain in the generator DB.
 */
class GeneratorContinuationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val channelId = "audiobook_generation"

    override suspend fun doWork(): Result {
        val app = applicationContext as? ReadAlongApplication ?: return Result.failure()
        val projectId = inputData.getString(KEY_PROJECT_ID) ?: return Result.failure()
        val project = app.generatorRepository.getProject(projectId) ?: return Result.failure()
        val startedAt = System.currentTimeMillis()
        val voiceMode = app.appPreferences.preferences.first().generatorVoiceMode
        val characterVoices = voiceMode == "CHARACTERS"
        com.example.readalong.data.diagnostics.DebugLog.record(
            app, "generator-worker-start",
            "Continuation worker started; project=${projectId.take(24)}; workId=$id; attempt=$runAttemptCount; sdk=${android.os.Build.VERSION.SDK_INT}",
        )
        try {
            setForeground(foregroundInfo(project.title, "Preparing your audiobook…"))
            com.example.readalong.data.diagnostics.DebugLog.record(
                app, "generator-worker-foreground",
                "Foreground execution established; workId=$id; serviceType=${foregroundServiceTypeName()}",
            )
            report("Preparing your audiobook", 0, null, startedAt)
            // A single narrator does not need full-book speaker analysis before speech generation.
            val sourceState = app.generatorRepository.getDiarizationState(projectId)
                ?.takeIf { it.audioUri.isNotBlank() && it.durationMs > 0L && !it.audioUri.contains("system-tts-source-") }
            if (sourceState != null) {
                if (!app.speechModel.available()) {
                    report("Preparing offline speech recognition", 26, null, startedAt)
                    com.example.readalong.data.transcription.AutomaticModelDownload.ensureAvailable(
                        applicationContext, app.speechModel, requestedForBook = true,
                    )
                }
                check(app.speechModel.available()) { "Offline speech recognition could not be prepared. Check the connection and retry." }
                val latestSource = app.generatorRepository.getDiarizationState(projectId) ?: sourceState
                val savedCheckpoint = latestSource.checkpointJson
                    ?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    ?: org.json.JSONObject()
                val narratorAlreadyReady = app.generatorRepository.getCastMembers(projectId)
                    .firstOrNull { it.castRole == "narrator" }?.voiceProfileId
                    ?.let { app.generatorRepository.getVoiceProfile(it) }
                    ?.let { it.status == "ready" && !it.reusablePromptPath.isNullOrBlank() &&
                        !it.reusablePromptSha256.isNullOrBlank() &&
                        app.generatorVoiceAssetStore.verify(it.reusablePromptPath, it.reusablePromptSha256) } == true
                val savedSourceTranscriptCount = app.generatorRepository.getSourceTranscriptCount(projectId)
                val sourceTailReady = savedCheckpoint.optBoolean("quick_source_tail_v1") &&
                    savedSourceTranscriptCount > 0 && narratorAlreadyReady
                if (!sourceTailReady) {
                    val tailStartMs = (sourceState.durationMs - SOURCE_TAIL_ANALYSIS_MS).coerceAtLeast(0L)
                    // A completed checkpoint without its transcript rows is not resumable:
                    // reset the cursor instead of treating missing data as already transcribed.
                    val canResumeTail = savedSourceTranscriptCount > 0 &&
                        savedCheckpoint.optLong("quick_source_tail_start_ms", -1L) == tailStartMs
                    if (!canResumeTail) {
                        app.generatorRepository.clearSourceTranscripts(projectId)
                        app.generatorRepository.clearDiarizationTurns(projectId)
                    }
                    var checkpoint = if (canResumeTail) savedCheckpoint else org.json.JSONObject()
                        .put("schema_version", 1)
                        .put("transcription_cursor_ms", tailStartMs)
                        .put("quick_source_tail_start_ms", tailStartMs)
                    app.generatorRepository.saveDiarizationState(
                        projectId, sourceState.audioUri, sourceState.durationMs, checkpoint.toString(), "running",
                    )
                    val transcriber = GeneratorSourceTranscriber(
                        engine = app.whistleEngine,
                        repository = app.generatorRepository,
                        onProgress = { progress ->
                            val percent = if (progress.totalMs > 0L) {
                                (progress.processedMs * 100 / progress.totalMs).toInt().coerceIn(0, 100)
                            } else 0
                            report(
                                "Matching source ending · ${progress.processedMs / 1000}s of ${progress.totalMs / 1000}s",
                                28 + percent / 10, null, startedAt,
                            )
                        },
                        onCheckpoint = { value ->
                            checkpoint = org.json.JSONObject(value).put("quick_source_tail_start_ms", tailStartMs)
                            app.generatorRepository.saveDiarizationState(
                                projectId, sourceState.audioUri, sourceState.durationMs, checkpoint.toString(), "running",
                            )
                        },
                    )
                    transcriber.transcribe(
                        projectId = projectId,
                        audioUri = sourceState.audioUri,
                        durationMs = sourceState.durationMs,
                        checkpoint = checkpoint.toString(),
                        startMs = tailStartMs,
                        endMs = sourceState.durationMs,
                    )
                    GeneratorSourceNarratorQuickRecovery(
                        context = applicationContext,
                        repository = app.generatorRepository,
                        speechGenerator = app.generatorQwenSpeechGenerator,
                    ).recover(
                        projectId = projectId,
                        audioUri = sourceState.audioUri,
                        durationMs = sourceState.durationMs,
                        onProgress = { stage -> report(stage, 39, null, startedAt) },
                        onModelProgress = { progress ->
                            runBlocking { report("Cloning original narrator · ${progress.fileName}", 39, null, startedAt) }
                        },
                    )
                    checkpoint.put("quick_source_tail_v1", true)
                        .put("transcription_cursor_ms", sourceState.durationMs)
                    app.generatorRepository.saveDiarizationState(
                        projectId, sourceState.audioUri, sourceState.durationMs, checkpoint.toString(), "completed",
                    )
                }
            } else {
                report("Preparing a local narrator voice", 38, null, startedAt)
                val narrator = app.generatorRepository.getCastMembers(projectId).firstOrNull { it.castRole == "narrator" }
                    ?: app.generatorRepository.ensureProvisionalCastMember(
                        projectId, "Narrator", "Single narrator for this audiobook.",
                    ).also {
                        app.generatorRepository.updateCastIdentity(
                            it.id, it.displayName, emptyList(), it.notes, it.identityLocked, "narrator",
                        )
                    }
                app.generatorQwenSpeechGenerator.createDesignedVoice(
                    projectId = projectId,
                    castMemberId = narrator.id,
                    designPrompt = "A natural, warm, clear audiobook narrator. Consistent vocal identity, measured pacing, precise diction, expressive but restrained storytelling delivery.",
                    onProgress = { progress ->
                        runBlocking { report("Preparing local narrator voice · ${progress.fileName}", 39, null, startedAt) }
                    },
                )
            }
            if (!app.speechModel.available()) {
                report("Preparing offline word alignment", 40, null, startedAt)
                com.example.readalong.data.transcription.AutomaticModelDownload.ensureAvailable(
                    applicationContext, app.speechModel, requestedForBook = true,
                )
            }
            check(app.speechModel.available()) { "The offline word-alignment model could not be installed. Check the connection and retry." }
            report(if (sourceState != null) "Original narrator voice is ready" else "Local narrator voice is ready", 40, 0L, startedAt)
            val narrator = app.generatorRepository.getCastMembers(projectId).firstOrNull { it.castRole == "narrator" }
                ?: error("The original narrator voice wasn't recovered. Your preparation is saved; retry to continue.")
            val profileId = narrator.voiceProfileId ?: error("The original narrator voice wasn't recovered. Retry to continue.")
            val profile = app.generatorRepository.getVoiceProfile(profileId)
            check(profile?.status == "ready" &&
                !profile.reusablePromptPath.isNullOrBlank() &&
                !profile.reusablePromptSha256.isNullOrBlank() &&
                app.generatorVoiceAssetStore.verify(profile.reusablePromptPath, profile.reusablePromptSha256)) {
                "The cloned narrator voice is not ready yet. Your preparation is saved; retry to continue."
            }
            if (!characterVoices) app.generatorRepository.enforceSingleNarratorVoice(projectId, narrator.id, profileId)

            report(if (sourceState != null) "Finding where the original audiobook stops" else "Starting from the beginning of the EPUB", 41, null, startedAt)
            val cursor = if (sourceState != null) {
                val latestCheckpoint = app.generatorRepository.getDiarizationState(projectId)
                    ?.checkpointJson?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    ?: org.json.JSONObject()
                val cachedOrdinal = latestCheckpoint.optInt("continuation_cursor_chapter_ordinal", -1)
                if (cachedOrdinal in 0 until app.generatorRepository.getChapterCount(projectId)) {
                    GeneratorSourceContinuationCursor(
                        chapterOrdinal = cachedOrdinal,
                        startBlockOffset = latestCheckpoint.optInt("continuation_cursor_block_offset", 0),
                        startCharOffset = latestCheckpoint.optInt("continuation_cursor_char_offset", 0),
                        matchedWords = latestCheckpoint.optInt("continuation_cursor_matched_words", 0),
                        continuesInsideChapter = latestCheckpoint.optBoolean("continuation_cursor_mid_chapter"),
                    )
                } else {
                    val matched = GeneratorSourceEndpointMatcher(app.generatorRepository, app.generatorChapterReader).find(projectId)
                    latestCheckpoint
                        .put("continuation_cursor_chapter_ordinal", matched.chapterOrdinal)
                        .put("continuation_cursor_block_offset", matched.startBlockOffset)
                        .put("continuation_cursor_char_offset", matched.startCharOffset)
                        .put("continuation_cursor_matched_words", matched.matchedWords)
                        .put("continuation_cursor_mid_chapter", matched.continuesInsideChapter)
                    app.generatorRepository.saveDiarizationState(
                        projectId, sourceState.audioUri, sourceState.durationMs, latestCheckpoint.toString(), "completed",
                    )
                    matched
                }
            } else {
                GeneratorSourceContinuationCursor(0, 0, 0, 0, false)
            }
            val chapterCount = app.generatorRepository.getChapterCount(projectId)
            check(cursor.chapterOrdinal in 0 until chapterCount) { "Your original audiobook already reaches the end of this EPUB." }
            suspend fun chapterIsReady(chapterId: String): Boolean {
                val count = app.generatorRepository.getChapterSegmentCount(projectId, chapterId)
                if (count == 0) {
                    val chapter = app.generatorRepository.getChapter(chapterId) ?: return false
                    val blockCount = (chapter.sourceEnd - chapter.sourceStart).coerceAtLeast(0)
                    var blockOffset = 0
                    while (blockOffset < blockCount) {
                        val blocks = app.generatorChapterReader.readPage(
                            projectId, chapterId, blockOffset, minOf(100, blockCount - blockOffset),
                        )
                        if (blocks.isEmpty()) return false
                        if (blocks.any { it.text.isNotBlank() }) return false
                        blockOffset += blocks.size
                    }
                    return true
                }
                var segmentOffset = 0
                while (segmentOffset < count) {
                    val segments = app.generatorRepository.getChapterSegmentPage(
                        projectId, chapterId, segmentOffset, GeneratorRepository.DEFAULT_PAGE_SIZE,
                    )
                    if (segments.isEmpty()) return false
                    for (segment in segments) {
                        val audioSha = segment.audioSha256
                        if (segment.audioPath.isNullOrBlank() || audioSha.isNullOrBlank()) return false
                        if (!app.generatorAudioStore.verifySegment(segment.id)) return false
                        val alignment = segment.alignmentJson?.let {
                            runCatching { org.json.JSONObject(it) }.getOrNull()
                        } ?: return false
                        if (!alignment.optString("audio_sha256").equals(audioSha, ignoreCase = true) ||
                            alignment.optLong("duration_ms", 0L) <= 0L ||
                            alignment.optJSONArray("words")?.length()?.let { it > 0 } != true
                        ) return false
                    }
                    segmentOffset += segments.size
                }
                return true
            }

            var batchStart = cursor.chapterOrdinal
            while (batchStart < chapterCount) {
                val chapter = app.generatorRepository.getChapterPage(projectId, batchStart, 1).singleOrNull()
                    ?: error("Chapter paging ended unexpectedly while resuming the next batch.")
                if (!chapterIsReady(chapter.id)) break
                batchStart++
            }
            check(batchStart < chapterCount) { "Every continuation chapter has already been generated and synchronized." }
            report("Preparing the next batch of up to 100 chapters", 42, null, startedAt)
            val planner = GeneratorChapterSegmentPlanner(app.generatorRepository, app.generatorChapterReader, audioStore = app.generatorAudioStore)
            // Generate and publish one durable 100-chapter batch per tap. On later runs,
            // resume at the first chapter whose audio or word alignment is incomplete.
            val batchEndExclusive = minOf(chapterCount, batchStart + CHAPTER_BATCH_SIZE)
            val batchSize = batchEndExclusive - batchStart
            if (characterVoices) {
                report("Identifying characters and dialogue in the next $batchSize chapters", 43, null, startedAt)
                val analyzer = GeneratorLocalProjectAnalyzer(
                    repository = app.generatorRepository,
                    chapterReader = app.generatorChapterReader,
                    engine = app.generatorLocalAnalysisEngine,
                    buildFingerprint = "character-voice-analysis-v1",
                )
                analyzer.analyzeAll(projectId = projectId, startChapterOrdinal = batchStart, maxChapters = batchSize)
                val batchSpeakerIds = linkedSetOf<String>()
                val batchChapters = app.generatorRepository.getChapterPage(projectId, batchStart, batchSize)
                batchChapters.forEach { chapter ->
                    val analysis = chapter.analysisJson?.let { runCatching { org.json.JSONObject(it) }.getOrNull() } ?: return@forEach
                    val chunks = analysis.optJSONArray("chunks")
                    if (chunks != null) {
                        for (chunkIndex in 0 until chunks.length()) {
                            val dialogue = chunks.optJSONObject(chunkIndex)?.optJSONArray("dialogue") ?: continue
                            for (dialogueIndex in 0 until dialogue.length()) {
                                val item = dialogue.optJSONObject(dialogueIndex) ?: continue
                                item.optString("resolved_speaker_id").ifBlank { item.optString("matched_speaker_id") }
                                    .takeIf { it.isNotBlank() }?.let(batchSpeakerIds::add)
                            }
                        }
                    } else {
                        val dialogue = analysis.optJSONArray("dialogue")
                        for (dialogueIndex in 0 until (dialogue?.length() ?: 0)) {
                            val item = dialogue?.optJSONObject(dialogueIndex) ?: continue
                            item.optString("resolved_speaker_id").ifBlank { item.optString("matched_speaker_id") }
                                .takeIf { it.isNotBlank() }?.let(batchSpeakerIds::add)
                        }
                    }
                }
                val characters = app.generatorRepository.getCastMembers(projectId)
                    .filter { it.castRole != "narrator" && it.id in batchSpeakerIds }
                val requests = characters.map { character ->
                    val details = listOf(character.notes, character.analysisEvidence).filter { it.isNotBlank() }.joinToString(". ").take(900)
                    QwenDesignedVoiceRequest(
                        castMemberId = character.id,
                        designPrompt = buildString {
                            append("Create a distinctive, natural, consistent fictional audiobook character voice for ${character.displayName}.")
                            if (character.genderPresentation.isNotBlank()) append(" Vocal presentation: ${character.genderPresentation}.")
                            if (details.isNotBlank()) append(" Character description: $details.")
                            append(" Keep this voice recognizable across the book; avoid caricature.")
                        }.take(2_000),
                        sampleText = "I am ${character.displayName}. Let me tell you what happened.",
                    )
                }
                if (requests.isNotEmpty()) {
                    val voiceResult = app.generatorQwenSpeechGenerator.createDesignedVoices(
                        projectId = projectId,
                        requests = requests,
                        onProgress = { done, total, castId ->
                            runBlocking {
                                val name = characters.firstOrNull { it.id == castId }?.displayName ?: "character"
                                report("Saving character voice · $name · ${done + 1} of $total", 44, null, startedAt)
                            }
                        },
                        onModelProgress = { progress ->
                            runBlocking { report("Preparing character voice model · ${progress.fileName}", 44, null, startedAt) }
                        },
                    )
                    check(voiceResult.failures.isEmpty() && voiceResult.created + voiceResult.reused == requests.size) {
                        "Not every identified character received a reusable voice profile. " +
                            voiceResult.failures.take(3).joinToString("; ")
                    }
                }
            }
            var totalSegments = 0
            for (ordinal in batchStart until batchEndExclusive) {
                coroutineContext.ensureActive()
                val chapter = app.generatorRepository.getChapterPage(projectId, ordinal, 1).singleOrNull()
                    ?: error("Chapter paging ended unexpectedly while preparing the batch.")
                if (ordinal == cursor.chapterOrdinal) {
                    planner.planChapterFromCursor(
                        projectId, chapter.id, cursor.startBlockOffset, cursor.startCharOffset,
                        characterVoices = characterVoices,
                    )
                } else if (characterVoices) {
                    planner.planChapter(projectId, chapter.id, characterVoices = true)
                } else if (app.generatorRepository.getChapterSegmentCount(projectId, chapter.id) == 0) {
                    planner.planChapterFromCursor(projectId, chapter.id)
                }
                totalSegments = Math.addExact(
                    totalSegments, app.generatorRepository.getChapterSegmentCount(projectId, chapter.id),
                )
                report("Preparing chapter ${ordinal + 1} of $chapterCount · batch $batchSize chapters", 42, null, startedAt)
            }
            check(totalSegments > 0) { "The next 100 chapters contain no readable text to generate." }
            var generated = 0
            var aligned = 0
            val generationStarted = System.currentTimeMillis()
            for (ordinal in batchStart until batchEndExclusive) {
                coroutineContext.ensureActive()
                val chapter = app.generatorRepository.getChapterPage(projectId, ordinal, 1).singleOrNull()
                    ?: error("Chapter paging ended unexpectedly during generation.")
                val count = app.generatorRepository.getChapterSegmentCount(projectId, chapter.id)
                if (count == 0) continue
                report("Creating chapter ${ordinal + 1} of $chapterCount · batch $batchSize", 45 + (generated * 30 / totalSegments), eta(generated, totalSegments, generationStarted), startedAt)
                app.generatorQwenSpeechGenerator.generateChapterSegments(projectId, chapter.id) { done, total, _ ->
                    val current = generated + done.coerceAtMost(total)
                    val pct = 45 + (current * 30 / totalSegments)
                    runBlocking { report("Creating chapter ${ordinal + 1} · part $done of $total", pct, eta(current, totalSegments, generationStarted), startedAt) }
                }
                generated += count
            }
            val alignStarted = System.currentTimeMillis()
            var alignedUnits = 0
            for (ordinal in batchStart until batchEndExclusive) {
                coroutineContext.ensureActive()
                val chapter = app.generatorRepository.getChapterPage(projectId, ordinal, 1).singleOrNull()
                    ?: error("Chapter paging ended unexpectedly during alignment.")
                val count = app.generatorRepository.getChapterSegmentCount(projectId, chapter.id)
                if (count == 0) continue
                val result = app.generatorSegmentAligner.alignChapter(projectId, chapter.id, ::wavDurationMs) { done, total, _ ->
                    val current = alignedUnits + done.coerceAtMost(total)
                    runBlocking { report("Syncing chapter ${ordinal + 1} · part $done of $total", 75 + (current * 20 / totalSegments), eta(current, totalSegments, alignStarted), startedAt) }
                }
                aligned += result.aligned + result.alreadyAligned
                check(result.failed == 0) { "A few word timings need another try in ${chapter.title}. Your audio is saved." }
                alignedUnits += count
            }
            report("Packaging the first ${batchSize} synchronized chapters", 97, null, startedAt)
            app.generatorM4BExportCoordinator.submitExport(
                projectId,
                onProgress = { value -> runBlocking { report(value, 98, null, startedAt) } },
                exportScope = GeneratorM4BExportScope.COMPLETED_CHAPTERS,
                continuationCursor = cursor,
            )
            report("Batch ready · chapters ${batchStart + 1}–$batchEndExclusive synchronized and sent for M4B packaging. Tap Continue for the next batch.", 100, 0L, startedAt)
            return Result.success(workDataOf("project_id" to projectId, "aligned" to aligned))
        } catch (cancelled: CancellationException) {
            // WorkManager cancellation must also release the local Qwen batch gate. The current
            // native synthesis is allowed to finish/commit; no subsequent segment will start.
            runCatching { app.generatorQwenSpeechGenerator.stopProjectGeneration() }
            com.example.readalong.data.diagnostics.DebugLog.record(
                app, "generator-worker-cancelled",
                "Continuation cancellation received; workId=$id; completed segment checkpoints are retained."
            )
            throw cancelled
        } catch (failure: Exception) {
            com.example.readalong.data.diagnostics.DebugLog.record(app, "full-audiobook-pipeline-error", "Background audiobook continuation stopped; workId=$id; attempt=$runAttemptCount; saved segment checkpoints are retained.", failure)
            return Result.failure(workDataOf("error" to (failure.message ?: "Audiobook continuation failed.")))
        }
    }

    private suspend fun report(stage: String, percent: Int, etaMs: Long?, startedAt: Long) {
        val safePercent = percent.coerceIn(0, 100)
        val elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        // Prefer measured work-unit throughput when available. During preparation stages,
        // fall back to whole-pipeline progress so the queue does not remain "calculating"
        // for the entire analysis/model-preparation phase.
        val progressEta = if (etaMs == null && safePercent >= 1 && elapsedMs >= 8_000L) {
            (elapsedMs.toDouble() * (100 - safePercent).coerceAtLeast(0) / safePercent)
                .toLong().coerceIn(0L, 48L * 60L * 60L * 1000L)
        } else null
        val resolvedEta = etaMs ?: progressEta
        setProgress(workDataOf(
            KEY_STAGE to stage,
            KEY_PERCENT to safePercent,
            KEY_ETA_MS to (resolvedEta ?: -1L),
            KEY_ELAPSED_MS to elapsedMs,
        ))
        applicationContext.getSystemService(NotificationManager::class.java)?.notify(
            NOTIFICATION_ID,
            notification("Audiobook continuation", "$stage · $safePercent%"),
        )
    }

    private fun eta(done: Int, total: Int, stageStartedAt: Long): Long? {
        if (done < 1 || total <= done) return null
        val elapsed = (System.currentTimeMillis() - stageStartedAt).coerceAtLeast(1L)
        // One completed unit is enough for a fast provisional estimate. It is replaced
        // continuously by the measured throughput as more segments finish.
        return (elapsed.toDouble() / done * (total - done)).toLong()
            .coerceIn(0L, 48L * 60L * 60L * 1000L)
    }

    private fun foregroundInfo(title: String, message: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            manager?.createNotificationChannel(NotificationChannel(channelId, "Audiobook generation", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = notification(title, message)
        // WorkManager's default ForegroundInfo type is 0. Android 14+ rejects that when
        // targetSdk is current, even though SystemForegroundService declares the types.
        // Media processing is the correct Android 15+ category for local audio synthesis;
        // older Android releases use dataSync, which is also declared in the manifest.
        return when {
            android.os.Build.VERSION.SDK_INT >= 35 ->
                ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            android.os.Build.VERSION.SDK_INT >= 29 ->
                ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun foregroundServiceTypeName(): String = when {
        android.os.Build.VERSION.SDK_INT >= 35 -> "mediaProcessing"
        android.os.Build.VERSION.SDK_INT >= 29 -> "dataSync"
        else -> "legacy"
    }

    private fun notification(title: String, message: String) =
        NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(message)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()

    private fun wavDurationMs(file: File): Long {
        require(file.isFile && file.length() >= 44L) { "Generated WAV file is missing or truncated." }
        val header = ByteArray(44)
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count < 0) error("Generated WAV header is incomplete.")
                offset += count
            }
        }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        require(buffer.get(0) == 'R'.code.toByte() && buffer.get(1) == 'I'.code.toByte() &&
            buffer.get(2) == 'F'.code.toByte() && buffer.get(3) == 'F'.code.toByte() &&
            buffer.get(8) == 'W'.code.toByte() && buffer.get(9) == 'A'.code.toByte() &&
            buffer.get(10) == 'V'.code.toByte() && buffer.get(11) == 'E'.code.toByte()) {
            "Generated audio is not a valid WAV file."
        }
        val byteRate = buffer.getInt(28)
        val dataSize = buffer.getInt(40).toLong() and 0xffffffffL
        require(byteRate > 0 && dataSize > 0L) { "Generated WAV duration is invalid." }
        return dataSize * 1000L / byteRate
    }

    companion object {
        const val KEY_PROJECT_ID = "project_id"
        const val KEY_STAGE = "stage"
        const val KEY_PERCENT = "percent"
        const val KEY_ETA_MS = "eta_ms"
        const val KEY_ELAPSED_MS = "elapsed_ms"
        private const val NOTIFICATION_ID = 4812
        private const val CHAPTER_BATCH_SIZE = 100
        private const val SOURCE_TAIL_ANALYSIS_MS = 180_000L
    }
}

object GeneratorContinuationWork {
    fun uniqueName(projectId: String) = "readalong-generator-continuation-$projectId"

    fun enqueue(context: Context, projectId: String) {
        val request = OneTimeWorkRequestBuilder<GeneratorContinuationWorker>()
            .setInputData(workDataOf(GeneratorContinuationWorker.KEY_PROJECT_ID to projectId))
            .addTag("readalong-generator-continuation")
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            uniqueName(projectId), ExistingWorkPolicy.KEEP, request,
        )
    }
}
