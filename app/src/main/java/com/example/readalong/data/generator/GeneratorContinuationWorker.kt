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
            val memory = app.generatorAnalysisModelStore.memoryStatus()
            check(memory.ready) { memory.message }
            // Analysis is delayed until the continuation start is known; only this batch is analyzed.
            val sourceState = app.generatorRepository.getDiarizationState(projectId)
                ?.takeIf { it.audioUri.isNotBlank() && it.durationMs > 0L }
            if (sourceState != null) {
                if (!app.speechModel.available()) {
                    report("Installing the offline speech-recognition model automatically", 26, null, startedAt)
                    com.example.readalong.data.transcription.AutomaticModelDownload.ensureAvailable(
                        applicationContext, app.speechModel, requestedForBook = true,
                    )
                }
                check(app.speechModel.available()) { "The offline speech-recognition model could not be installed. Check the connection and try again." }
                report("Offline speech-recognition model ready", 27, null, startedAt)
                val sourceState = app.generatorRepository.getDiarizationState(projectId)
                    ?: error("I couldn't find the audiobook already matched to this book. Reopen the book and check its audio attachment.")
                check(sourceState.audioUri.isNotBlank() && sourceState.durationMs > 0L) { "The matched audiobook is unavailable." }
    
                val diarizationModels = SpeakerDiarizationModelStore(applicationContext)
                val resourcePreferences = app.appPreferences.preferences.first()
                val configuredThreads = resourcePreferences.generatorCpuThreads
                val pipeline = GeneratorSourceAudioPipeline(
                    context = applicationContext,
                    repository = app.generatorRepository,
                    diarizationModels = diarizationModels,
                    speechModel = app.speechModel,
                    transcriptionEngine = app.whistleEngine,
                    speechGenerator = app.generatorQwenSpeechGenerator,
                    chapterReader = app.generatorChapterReader,
                    localAnalysisEngine = app.generatorLocalAnalysisEngine,
                    buildFingerprint = GeneratorLocalAnalysisBuildFingerprint.current(),
                    cpuThreads = if (configuredThreads == 0) Runtime.getRuntime().availableProcessors().coerceIn(2, 6) else configuredThreads.coerceIn(1, 8),
                    ramReserveMb = resourcePreferences.generatorRamReserveMb,
                )
                var sourcePercent = 27
                var speakerStartedAt: Long? = null
                var transcriptionStartedAt: Long? = null
                pipeline.prepare(
                    projectId = projectId,
                    onProgress = { value ->
                        val now = System.currentTimeMillis()
                        when {
                            value.startsWith("Detecting speakers") -> speakerStartedAt = now
                            value.startsWith("Transcribing source speech") -> transcriptionStartedAt = now
                        }
                        val speaker = Regex("Speaker detection: (\\d+)s / (\\d+)s").find(value)
                        val transcription = Regex("Local transcription: (\\d+)s / (\\d+)s").find(value)
                        val match = speaker ?: transcription
                        if (match != null) {
                            val processed = match.groupValues[1].toLongOrNull() ?: 0L
                            val total = match.groupValues[2].toLongOrNull()?.coerceAtLeast(1L) ?: 1L
                            val phaseStart = if (speaker != null) speakerStartedAt else transcriptionStartedAt
                            val elapsed = (now - (phaseStart ?: now)).coerceAtLeast(1L)
                            val eta = if (processed > 0L) elapsed * (total - processed).coerceAtLeast(0L) / processed else null
                            sourcePercent = if (speaker != null) {
                                28 + (processed * 4 / total).toInt().coerceIn(0, 4)
                            } else {
                                32 + (processed * 6 / total).toInt().coerceIn(0, 6)
                            }
                            report(
                                if (speaker != null) "Analyzing source audio · $processed of $total seconds"
                                else "Transcribing source audiobook · $processed of $total seconds",
                                sourcePercent, eta, startedAt,
                            )
                        } else {
                            report(value, sourcePercent, null, startedAt)
                        }
                    },
                    onDiarizationDownload = { progress ->
                        val pct = progress.total?.takeIf { it > 0L }?.let { (progress.downloaded * 100 / it).toInt().coerceIn(0, 100) } ?: 0
                        sourcePercent = 27 + pct / 100
                        runBlocking { report("Preparing original audiobook · ${progress.model}", sourcePercent, null, startedAt) }
                    },
                    onQwenDownload = { progress ->
                        val pct = progress.totalBytes?.takeIf { it > 0L }?.let { (progress.downloadedBytes * 100 / it).toInt().coerceIn(0, 100) } ?: 0
                        sourcePercent = 38 + pct * 2 / 100
                        runBlocking { report("Preparing local narrator model · ${progress.fileName}", sourcePercent, null, startedAt) }
                    },
                )
    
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
            report("Source transcript and narrator voice are ready", 40, 0L, startedAt)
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
            app.generatorRepository.enforceSingleNarratorVoice(projectId, narrator.id, profileId)

            report("Finding where the original audiobook stops", 41, null, startedAt)
            val cursor = if (sourceState != null) {
                GeneratorSourceEndpointMatcher(app.generatorRepository, app.generatorChapterReader).find(projectId)
            } else {
                GeneratorSourceContinuationCursor(0, 0, 0, 0, false)
            }
            val chapterCount = app.generatorRepository.getChapterCount(projectId)
            val analysisResult = GeneratorLocalProjectAnalyzer(
                repository = app.generatorRepository,
                chapterReader = app.generatorChapterReader,
                engine = app.generatorLocalAnalysisEngine,
                buildFingerprint = GeneratorLocalAnalysisBuildFingerprint.current(),
                onProgress = { stage -> report(stage, 25, null, startedAt) },
                onDetailedProgress = { progress ->
                    val pct = 25 + (progress.completedChapters * 15 / progress.totalChapters.coerceAtLeast(1))
                    report(
                        "Preparing chapter ${cursor.chapterOrdinal + progress.completedChapters} · ${progress.stage}",
                        pct, null, startedAt,
                    )
                },
            ).analyzeAll(
                projectId = projectId,
                startChapterOrdinal = cursor.chapterOrdinal,
                maxChapters = CHAPTER_BATCH_SIZE,
            )
            check(analysisResult.completedChapters > 0) {
                "No readable chapters were available in the next batch."
            }

            check(cursor.chapterOrdinal in 0 until chapterCount) { "Your original audiobook already reaches the end of this EPUB." }
            val planner = GeneratorChapterSegmentPlanner(app.generatorRepository, app.generatorChapterReader, audioStore = app.generatorAudioStore)
            // Generate and publish one durable 100-chapter batch per tap. On later runs,
            // resume at the first chapter whose audio or word alignment is incomplete.
            suspend fun chapterIsReady(chapterId: String): Boolean {
                val count = app.generatorRepository.getChapterSegmentCount(projectId, chapterId)
                if (count == 0) return false
                var segmentOffset = 0
                while (segmentOffset < count) {
                    val segments = app.generatorRepository.getChapterSegmentPage(
                        projectId, chapterId, segmentOffset, GeneratorRepository.DEFAULT_PAGE_SIZE,
                    )
                    if (segments.isEmpty()) return false
                    for (segment in segments) {
                        if (segment.audioPath.isNullOrBlank() || segment.audioSha256.isNullOrBlank()) return false
                        if (!app.generatorAudioStore.verifySegment(segment.id) || segment.alignmentJson.isNullOrBlank()) return false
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
            val batchEndExclusive = minOf(chapterCount, batchStart + CHAPTER_BATCH_SIZE)
            val batchSize = batchEndExclusive - batchStart
            var totalSegments = 0
            for (ordinal in batchStart until batchEndExclusive) {
                coroutineContext.ensureActive()
                val chapter = app.generatorRepository.getChapterPage(projectId, ordinal, 1).singleOrNull()
                    ?: error("Chapter paging ended unexpectedly while preparing the batch.")
                if (ordinal == cursor.chapterOrdinal) {
                    planner.planChapterFromCursor(
                        projectId, chapter.id, cursor.startBlockOffset, cursor.startCharOffset,
                    )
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
