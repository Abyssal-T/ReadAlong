package com.example.readalong.ui.generator

import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.local.ImportedEpubEntity
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

private const val GENERATOR_CHAPTER_PAGE_SIZE = 100

@Composable
fun GeneratorScreen(app: ReadAlongApplication, onBack: () -> Unit, onCredentials: () -> Unit = {}, onAnalysis: () -> Unit = {}, initialBookId: String? = null) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val books by app.bookRepository.observeBooks().collectAsStateWithLifecycle(emptyList())
    val projects by app.generatorRepository.observeProjects().collectAsStateWithLifecycle(emptyList())
    val generatorPreferences by app.appPreferences.preferences.collectAsStateWithLifecycle(com.example.readalong.data.preferences.AppPreferences())
    val localAnalysisSelfTestPassed = generatorPreferences.generatorLocalAnalysisValidatedVersion == com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current()
    var aiModePicker by remember { mutableStateOf(false) }
    var ttsEngineMenu by remember { mutableStateOf(false) }
    var cpuThreadsMenu by remember { mutableStateOf(false) }
    var ramReserveMenu by remember { mutableStateOf(false) }
    var showStudioTools by remember { mutableStateOf(false) }
    var showAdvancedWorkspace by remember { mutableStateOf(false) }
    var activeProjectId by remember { mutableStateOf<String?>(null) }
    var editions by remember { mutableStateOf<List<ImportedEpubEntity>>(emptyList()) }
    var initialBookHandled by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var tokenSaved by remember { mutableStateOf(false) }
    var payloadKey by remember { mutableStateOf("") }
    var payloadKeySaved by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var runs by remember { mutableStateOf<List<com.example.readalong.data.generator.GeneratorWorkflowRun>>(emptyList()) }
    var localJobs by remember { mutableStateOf<List<com.example.readalong.data.generator.GeneratorJobEntity>>(emptyList()) }
    var castByProject by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorCastEntity>>>(emptyMap()) }
    var qwenSpeechReady by remember { mutableStateOf(false) }
    var chatterboxReady by remember { mutableStateOf(false) }
    var chatterboxProgress by remember { mutableStateOf<String?>(null) }
    val chatterboxModelStore = remember(context) { com.example.readalong.data.generator.HuggingFaceModelStore(File(context.filesDir, "generator/models")) }
    var qwenVoiceDesignReady by remember { mutableStateOf(false) }
    var localAnalysisModelReady by remember { mutableStateOf(false) }
    var localAnalysisEngineReady by remember { mutableStateOf(false) }
    var localAnalysisMemoryReady by remember { mutableStateOf(false) }
    var localAnalysisMemoryMessage by remember { mutableStateOf("Checking available memory…") }
    var localAnalysisTestBusy by remember { mutableStateOf(false) }
    var localAnalysisTestMessage by remember { mutableStateOf<String?>(null) }
    var localVerificationBusy by remember { mutableStateOf(false) }
    var localAnalysisModelProgress by remember { mutableStateOf<com.example.readalong.data.generator.GeneratorAnalysisModelProgress?>(null) }
    var qwenProgress by remember { mutableStateOf<String?>(null) }
    var diarizationModelsReady by remember { mutableStateOf(false) }
    var diarizationRunningProjectId by remember { mutableStateOf<String?>(null) }
    var diarizationAudioUriByProject by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var diarizationTurnCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var sourceTranscriptCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var diarizationSpeakerCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var diarizationProgressByProject by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingDiarizationProjectId by remember { mutableStateOf<String?>(null) }
    val diarizationModelStore = remember(context) { com.example.readalong.data.generator.SpeakerDiarizationModelStore(context) }
    var speechGenerationRunning by remember { mutableStateOf(false) }
    var speechGenerationPaused by remember { mutableStateOf(false) }
    var voicePromptByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var cloneTranscriptByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pendingCloneCastMemberId by remember { mutableStateOf<String?>(null) }
    var pendingCloneProjectId by remember { mutableStateOf<String?>(null) }
    var aliasesDraftByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var nameDraftByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var speakerReviewMenuKey by remember { mutableStateOf<String?>(null) }
    var speakerReviewOffsetByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var castMergeMenuKey by remember { mutableStateOf<String?>(null) }
    var castRoleMenuKey by remember { mutableStateOf<String?>(null) }
    var newCharacterNameByProject by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var notesDraftByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var chaptersByProject by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorChapterEntity>>>(emptyMap()) }
    var segmentsByChapter by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorSegmentEntity>>>(emptyMap()) }
    var exportsByProject by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorExportEntity>>>(emptyMap()) }
    var pendingExport by remember { mutableStateOf<com.example.readalong.data.generator.GeneratorExportEntity?>(null) }
    var m4bExportScopePickerProjectId by remember { mutableStateOf<String?>(null) }
    var pendingArchiveProjectId by remember { mutableStateOf<String?>(null) }
    var reviewChapterIndexByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var chapterPageByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var chapterCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var projectSegmentCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var projectExportReadySegmentCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var projectCompletedExportChapterCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var projectCurrentProgressReadyCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var projectFullyExportReadyChapterCountByProject by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }

    suspend fun loadProjectChapterPage(projectId: String, requestedPage: Int, selectedIndex: Int = 0) {
        val chapterCount = app.generatorRepository.getChapterCount(projectId)
        val lastPage = if (chapterCount == 0) 0 else (chapterCount - 1) / GENERATOR_CHAPTER_PAGE_SIZE
        val pageNumber = requestedPage.coerceIn(0, lastPage)
        val chapters = if (chapterCount == 0) emptyList() else app.generatorRepository.getChapterPage(
            projectId, pageNumber * GENERATOR_CHAPTER_PAGE_SIZE, GENERATOR_CHAPTER_PAGE_SIZE,
        )
        val oldChapterIds = chaptersByProject[projectId].orEmpty().map { it.id }.toSet()
        val pageSegments = linkedMapOf<String, List<com.example.readalong.data.generator.GeneratorSegmentEntity>>()
        chapters.forEach { chapter ->
            pageSegments[chapter.id] = app.generatorRepository.getChapterSegmentPage(
                projectId, chapter.id, 0, com.example.readalong.data.generator.GeneratorRepository.DEFAULT_PAGE_SIZE,
            )
        }
        chaptersByProject = chaptersByProject + (projectId to chapters)
        segmentsByChapter = segmentsByChapter.filterKeys { it !in oldChapterIds } + pageSegments
        chapterPageByProject = chapterPageByProject + (projectId to pageNumber)
        chapterCountByProject = chapterCountByProject + (projectId to chapterCount)
        projectSegmentCountByProject = projectSegmentCountByProject + (
            projectId to app.generatorRepository.getProjectSegmentCount(projectId)
        )
        projectExportReadySegmentCountByProject = projectExportReadySegmentCountByProject + (
            projectId to app.generatorRepository.getProjectExportReadySegmentCount(projectId)
        )
        projectCompletedExportChapterCountByProject = projectCompletedExportChapterCountByProject + (
            projectId to app.generatorRepository.getProjectCompletedExportChapterCount(projectId)
        )
        projectCurrentProgressReadyCountByProject = projectCurrentProgressReadyCountByProject + (
            projectId to app.generatorRepository.getProjectCurrentProgressReadyCount(projectId)
        )
        projectFullyExportReadyChapterCountByProject = projectFullyExportReadyChapterCountByProject + (
            projectId to app.generatorRepository.getProjectFullyExportReadyChapterCount(projectId)
        )
        reviewChapterIndexByProject = reviewChapterIndexByProject + (
            projectId to selectedIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
        )
    }

    suspend fun findNextIncompleteChapter(projectId: String): com.example.readalong.data.generator.GeneratorChapterEntity? {
        val count = app.generatorRepository.getChapterCount(projectId)
        var offset = 0
        while (offset < count) {
            val page = app.generatorRepository.getChapterPage(projectId, offset, GENERATOR_CHAPTER_PAGE_SIZE)
            if (page.isEmpty()) error("Chapter paging ended unexpectedly while finding the next chapter.")
            val found = page.firstOrNull { candidate ->
                candidate.analysisJson?.let { !JSONObject(it).optBoolean("complete") } ?: true
            }
            if (found != null) return found
            offset += page.size
        }
        return null
    }

    fun submitM4BExport(projectId: String, exportScope: com.example.readalong.data.generator.GeneratorM4BExportScope) {
        m4bExportScopePickerProjectId = null
        loading = true
        qwenProgress = "Verifying phone audio and building encrypted M4B input…"
        scope.launch {
            try {
                app.generatorM4BExportCoordinator.submitExport(
                    projectId,
                    onProgress = { progress -> scope.launch { qwenProgress = progress } },
                    exportScope = exportScope,
                )
                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                message = "Submitted ${exportScope.displayName.lowercase()} M4B export. GitHub will return a verified snapshot without changing your saved audio."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", "Could not submit scoped M4B export.", failure)
                message = failure.message ?: "Could not submit the M4B export."
            } finally {
                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                loading = false
                qwenProgress = null
            }
        }
    }

    val importProjectLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            loading = true
            try {
                val staged = File(context.cacheDir, "incoming-project-${UUID.randomUUID()}.zip")
                try {
                    withContext(Dispatchers.IO) {
                        val initialFree = android.os.StatFs(context.cacheDir.absolutePath).availableBytes
                        require(initialFree >= 1024L * 1024 * 1024) {
                            "Free at least 1 GB in app storage before importing a project archive."
                        }
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            staged.outputStream().buffered().use { output ->
                                val buffer = ByteArray(128 * 1024)
                                var copied = 0L
                                while (true) {
                                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    copied = Math.addExact(copied, count.toLong())
                                    require(copied <= 8L * 1024 * 1024 * 1024) {
                                        "Project archive exceeds the 8 GB import limit."
                                    }
                                    output.write(buffer, 0, count)
                                    require(android.os.StatFs(context.cacheDir.absolutePath).availableBytes >= 256L * 1024 * 1024) {
                                        "Import paused to protect free storage. Free more space and try again."
                                    }
                                }
                            }
                        } ?: error("Could not read the selected project archive.")
                    }
                    val result = app.generatorProjectArchive.import(staged)
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "project-import", "Imported audiobook project ${result.projectId}; assets=${result.assets}; bytes=${result.bytes}")
                    message = "Imported '${result.title}' with ${result.assets} verified files. Your existing projects were not overwritten."
                } finally {
                    staged.delete()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-import-error", "Audiobook project import failed", failure)
                message = failure.message ?: "Could not import the audiobook project."
            } finally {
                loading = false
            }
        }
    }
    val diarizationAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val projectId = pendingDiarizationProjectId
        pendingDiarizationProjectId = null
        if (uri != null && projectId != null) scope.launch {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val duration = withContext(Dispatchers.IO) {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    } finally { retriever.release() }
                } ?: error("Could not read the audiobook duration.")
                require(duration > 0) { "Selected audio has no playable duration." }
                diarizationAudioUriByProject = diarizationAudioUriByProject + (projectId to uri.toString())
                val previous = app.generatorRepository.getDiarizationState(projectId)
                val relinkingPortableSource = previous != null && previous.status == "needs_audio" &&
                    kotlin.math.abs(previous.durationMs - duration) <= 1_000L
                if (relinkingPortableSource) {
                    app.generatorRepository.saveDiarizationState(projectId, uri.toString(), duration,
                        previous?.checkpointJson, "ready")
                } else if (previous?.audioUri != uri.toString() || kotlin.math.abs((previous?.durationMs ?: duration) - duration) > 1_000L) {
                    app.generatorRepository.clearDiarizationTurns(projectId)
                    app.generatorRepository.clearSourceTranscripts(projectId)
                    app.generatorRepository.saveDiarizationState(projectId, uri.toString(), duration, null, "ready")
                } else if (previous == null) {
                    app.generatorRepository.saveDiarizationState(projectId, uri.toString(), duration, null, "ready")
                }
                diarizationTurnCountByProject = diarizationTurnCountByProject + (projectId to app.generatorRepository.getSourceSpeakerTurnCount(projectId))
                diarizationSpeakerCountByProject = diarizationSpeakerCountByProject + (projectId to app.generatorRepository.getSourceSpeakerIds(projectId).size)
                message = "Audiobook selected. Speaker detection will run locally on this phone."
            } catch (failure: Exception) {
                message = failure.message ?: "Could not select the audiobook."
            }
        }
    }

    val cloneReferenceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val castMemberId = pendingCloneCastMemberId
        val projectId = pendingCloneProjectId
        pendingCloneCastMemberId = null
        pendingCloneProjectId = null
        if (uri != null && castMemberId != null && projectId != null) scope.launch {
            loading = true
            qwenProgress = "Preparing reference recording…"
            val staged = File(context.cacheDir, "qwen-reference-${UUID.randomUUID()}.wav")
            try {
                val transcript = cloneTranscriptByCast[castMemberId].orEmpty().trim()
                require(transcript.isNotBlank() && transcript.length <= 500) {
                    "Enter the exact spoken transcript (1–500 characters) before selecting the WAV."
                }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        staged.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied = Math.addExact(copied, count.toLong())
                                require(copied <= 20L * 1024L * 1024L) {
                                    "Reference WAV exceeds the 20 MB limit. Choose a shorter, clean speaker clip."
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                    } ?: error("Could not read the selected reference WAV.")
                }
                val profile = app.generatorQwenSpeechGenerator.createClonedVoiceFromReference(
                    projectId = projectId,
                    castMemberId = castMemberId,
                    referenceWav = staged,
                    referenceTranscript = transcript,
                    onProgress = { progress ->
                        scope.launch { qwenProgress = "Cloning reference voice: ${progress.fileName} · ${progress.downloadedBytes / (1024 * 1024)} MB" }
                    },
                )
                castByProject = castByProject + (projectId to app.generatorRepository.getCastMembers(projectId))
                message = "Created and assigned a reusable reference voice profile (${profile.id.take(18)}) to the selected character."
                com.example.readalong.data.diagnostics.DebugLog.record(app, "voice-cloning", "Created reference-audio voice profile for cast member $castMemberId.")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "voice-cloning-error", "Reference-audio voice cloning failed.", failure)
                message = failure.message ?: "Could not clone the reference voice."
            } finally {
                staged.delete()
                loading = false
                qwenProgress = null
            }
        }
    }

    val exportProjectLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val projectId = pendingArchiveProjectId
        pendingArchiveProjectId = null
        if (uri != null && projectId != null) scope.launch {
            loading = true
            val staged = File(context.cacheDir, "outgoing-project-${UUID.randomUUID()}.zip")
            try {
                val result = app.generatorProjectArchive.export(projectId, staged)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { output ->
                        staged.inputStream().use { input -> input.copyTo(output, 128 * 1024) }
                    } ?: error("Could not write the selected archive destination.")
                }
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-export", "Exported audiobook project ${result.projectId}; assets=${result.assets}; bytes=${result.bytes}")
                message = "Exported '${result.title}' with ${result.assets} verified files."
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-export-error", "Audiobook project export failed", failure)
                message = failure.message ?: "Could not export the audiobook project."
            } finally {
                staged.delete()
                loading = false
            }
        }
    }

    val saveM4bLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri ->
        val selected = pendingExport
        if (uri != null && selected != null) {
            scope.launch {
                try {
                    val source = app.generatorM4BExportStore.resolve(selected)
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri)
                            ?: error("Could not open the selected destination.")
                        output.use { destination ->
                            FileInputStream(source).use { input -> input.copyTo(destination) }
                        }
                    }
                    message = "Saved " + (selected.bytes / (1024L * 1024L)) + " MB M4B to the selected folder."
                } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                    message = failure.message ?: "Could not save the M4B file."
                } finally {
                    pendingExport = null
                }
            }
        } else {
            pendingExport = null
        }
    }

    val selectedAnalysisMode = runCatching {
        com.example.readalong.data.generator.GeneratorAnalysisMode.valueOf(generatorPreferences.generatorAnalysisMode)
    }.getOrDefault(com.example.readalong.data.generator.GeneratorAnalysisMode.LOCAL_ONLY)
    val currentProviderPlan = com.example.readalong.data.generator.GeneratorAnalysisProviderPolicy.plan(
        selectedAnalysisMode,
        com.example.readalong.data.generator.GeneratorAnalysisAvailability(
            localReady = localAnalysisEngineReady,
            cloudReady = tokenSaved && payloadKeySaved,
            cloudPermitted = generatorPreferences.generatorCloudAllowed,
        ),
        allowCloudFallback = generatorPreferences.generatorCloudFallbackAllowed,
    )

    LaunchedEffect(projects.map { it.id }) {
        if (projects.isNotEmpty()) {
            exportsByProject = projects.associate { project ->
                project.id to runCatching { app.generatorRepository.getExports(project.id) }.getOrDefault(emptyList())
            }
        }
    }

    LaunchedEffect(Unit) {
        diarizationModelsReady = withContext(Dispatchers.IO) { diarizationModelStore.status().installed }
        qwenSpeechReady = withContext(Dispatchers.IO) { app.generatorQwenSpeechGenerator.isSpeechModelReady() }
        chatterboxReady = withContext(Dispatchers.IO) { chatterboxModelStore.status().installed }
        qwenVoiceDesignReady = withContext(Dispatchers.IO) { app.generatorQwenSpeechGenerator.isVoiceDesignModelReady() }
        localAnalysisModelReady = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.status().verified }
        val memoryStatus = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.memoryStatus(generatorPreferences.generatorRamReserveMb.toLong() * 1024L * 1024L) }
        localAnalysisMemoryReady = memoryStatus.ready
        localAnalysisMemoryMessage = memoryStatus.message
        localAnalysisEngineReady = app.generatorLocalAnalysisEngine.isAvailable()
        editions = withContext(Dispatchers.IO) { app.database.importedEpubDao().all() }
        tokenSaved = app.generatorGitHubTokenVault.read() != null
        payloadKeySaved = app.generatorPayloadKeyVault.read() != null
        if (tokenSaved) runs = runCatching { app.generatorGitHubActions.recentRuns(10) }.getOrDefault(emptyList())
    }

    LaunchedEffect(projects.map { it.id }, tokenSaved) {
        if (tokenSaved) {
            projects.forEach { project ->
                runCatching { app.generatorJobMonitor.sync(project.id) }
            }
            runs = runCatching { app.generatorGitHubActions.recentRuns(10) }.getOrDefault(runs)
        }
        localJobs = projects.flatMap { project ->
            runCatching { app.generatorRepository.getJobs(project.id) }.getOrDefault(emptyList())
        }
        castByProject = projects.associate { project ->
            project.id to runCatching { app.generatorRepository.getCastMembers(project.id) }.getOrDefault(emptyList())
        }
        projects.forEach { project ->
            val requestedPage = chapterPageByProject[project.id] ?: 0
            try {
                loadProjectChapterPage(project.id, requestedPage)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Navigation or a newer project update can cancel this effect. Cancellation is
                // control flow, not a generator failure; never swallow or report it as an error.
                throw cancelled
            } catch (failure: Exception) {
                // Keep safe context separate from the exception event. DebugLog intentionally
                // suppresses arbitrary exception messages because libraries may include book text
                // or private paths in them.
                com.example.readalong.data.diagnostics.DebugLog.record(
                    app, "generator-page-load-context",
                    "Chapter page load failed; project=${project.id.take(12)}; page=$requestedPage",
                )
                com.example.readalong.data.diagnostics.DebugLog.record(
                    app, "generator-page-load-error", "Could not load the current chapter page.", failure,
                )
            }
        }
        exportsByProject = projects.associate { project ->
            project.id to runCatching { app.generatorRepository.getExports(project.id) }.getOrDefault(emptyList())
        }
        projects.forEach { project ->
            runCatching {
                val state = app.generatorRepository.getDiarizationState(project.id)
                if (state != null) {
                    if (state.audioUri.isNotBlank()) {
                        diarizationAudioUriByProject = diarizationAudioUriByProject + (project.id to state.audioUri)
                    }
                    sourceTranscriptCountByProject = sourceTranscriptCountByProject + (project.id to app.generatorRepository.getSourceTranscriptCount(project.id))
                    diarizationTurnCountByProject = diarizationTurnCountByProject + (project.id to app.generatorRepository.getSourceSpeakerTurnCount(project.id))
                    diarizationSpeakerCountByProject = diarizationSpeakerCountByProject + (project.id to app.generatorRepository.getSourceSpeakerIds(project.id).size)
                }
            }
        }
    }

    fun createProject(edition: ImportedEpubEntity) {
        if (loading) return
        loading = true
        message = null
        scope.launch {
            try {
                val source = File(Uri.parse(edition.uri).path ?: error("The imported EPUB path is missing."))
                require(source.isFile) { "The imported EPUB is no longer available. Re-import it from the book screen." }
                val fingerprint = withContext(Dispatchers.IO) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    source.inputStream().buffered().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                }
                val id = "epub-${fingerprint.take(40)}"
                val project = app.generatorRepository.createProject(id, edition.title, fingerprint, source.absolutePath, edition.bookId, edition.editionId)
                var indexedCount = 0
                com.example.readalong.data.generator.GeneratorEpubIndexer(
                    app.database,
                    app.generatorRepository,
                ).indexEach(project.id, edition.bookId, edition.editionId) { indexedCount++ }
                val existingSource = app.generatorRepository.getDiarizationState(project.id)
                if (existingSource == null) {
                    val sourceAudio = app.database.mediaDao().audioFiles(edition.bookId).singleOrNull()
                    if (sourceAudio != null) {
                        val audioUri = Uri.parse(sourceAudio.uri)
                        val duration = sourceAudio.durationMs ?: withContext(Dispatchers.IO) {
                            val retriever = android.media.MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(context, audioUri)
                                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                            } finally { retriever.release() }
                        }
                        if (duration != null && duration > 0L) {
                            app.generatorRepository.saveDiarizationState(project.id, sourceAudio.uri, duration, null, "ready")
                            diarizationAudioUriByProject = diarizationAudioUriByProject + (project.id to sourceAudio.uri)
                        }
                    }
                }
                loadProjectChapterPage(project.id, 0)
                activeProjectId = project.id
                showStudioTools = true
                showAdvancedWorkspace = false
                message = if (existingSource == null && app.database.mediaDao().audioFiles(edition.bookId).size != 1) {
                    "Project ready: ${project.title}. Indexed $indexedCount chapter sections. Select one complete source audiobook file to clone its narrator voice."
                } else "Project ready: ${project.title}. Indexed $indexedCount chapter sections in bounded batches. Your matched audiobook and EPUB are linked automatically."
            } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                message = failure.message ?: "Could not create the project."
            } finally {
                loading = false
            }
        }
    }

    fun continueAudiobook(project: com.example.readalong.data.generator.GeneratorProjectEntity) {
        if (loading) return
        loading = true
        message = null
        com.example.readalong.data.generator.GeneratorContinuationWork.enqueue(context, project.id)
        message = "Your audiobook is queued. You can leave this screen; progress and the time estimate are on the Queue page."
        loading = false
    }

    LaunchedEffect(initialBookId, editions) {
        val bookId = initialBookId
        if (!initialBookHandled && !bookId.isNullOrBlank()) {
            val matchedEdition = editions.firstOrNull { it.bookId == bookId }
            if (matchedEdition != null) {
                initialBookHandled = true
                createProject(matchedEdition)
            }
        }
    }

    Scaffold { insets ->
        if (!showStudioTools) {
            Column(
                Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onBack) { Text("Back") }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Make an audiobook", style = MaterialTheme.typography.headlineLarge)
                    Text(
                        "Turn a book you already own into an audiobook you can read along with.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Your book. Your narrator. Your audiobook.", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "ReadAlong uses your original audiobook as the voice reference, then creates the new narration on this phone. It keeps one consistent narrator and adds natural changes in delivery as the story changes.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "ONE NARRATOR  ·  ON-DEVICE",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Speech engine", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (generatorPreferences.generatorTtsEngine == "SYSTEM")
                                "Android system TTS · uses the voice and language installed on your phone. This is a temporary, non-cloned fallback."
                            else
                                "Qwen neural TTS · local voice cloning. Chatterbox integration is being prepared.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { ttsEngineMenu = true }) {
                                Text(if (generatorPreferences.generatorTtsEngine == "SYSTEM") "Android system TTS" else "Qwen neural TTS")
                            }
                            DropdownMenu(expanded = ttsEngineMenu, onDismissRequest = { ttsEngineMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Android system TTS") },
                                    onClick = {
                                        ttsEngineMenu = false
                                        scope.launch { app.appPreferences.update { it.copy(generatorTtsEngine = "SYSTEM") } }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Qwen neural TTS") },
                                    onClick = {
                                        ttsEngineMenu = false
                                        scope.launch { app.appPreferences.update { it.copy(generatorTtsEngine = "QWEN") } }
                                    },
                                )
                            }
                        }
                    }
                }
                Text("Your audiobook projects", style = MaterialTheme.typography.titleLarge)
                if (projects.isEmpty()) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("No project started yet", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (editions.isEmpty()) "First, add an EPUB to a book in your ReadAlong library. Then come back here and it will appear ready to use."
                                else "Choose the book you want to turn into an audiobook.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                projects.forEach { project ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(project.title, style = MaterialTheme.typography.titleMedium)
                            Text("Your work is saved on this phone. You can leave and continue later.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Button(onClick = { activeProjectId = project.id; showStudioTools = true; showAdvancedWorkspace = false }, modifier = Modifier.fillMaxWidth()) {
                                Text("Continue")
                            }
                        }
                    }
                }
                if (editions.isNotEmpty()) {
                    Text(if (projects.isEmpty()) "Choose a book" else "Start another audiobook", style = MaterialTheme.typography.titleMedium)
                    editions.forEach { edition ->
                        val book = books.firstOrNull { it.id == edition.bookId }
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(edition.title.ifBlank { book?.title ?: "Imported book" }, style = MaterialTheme.typography.titleMedium)
                                Text("Already in your library", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Button(enabled = !loading, onClick = {
                                    createProject(edition)
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Use this book")
                                }
                            }
                        }
                    }
                }
                if (loading) CircularProgressIndicator()
                message?.let { Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) }
            }
        } else if (!showAdvancedWorkspace) {
            val activeProject = projects.firstOrNull { it.id == activeProjectId } ?: projects.firstOrNull()
            Column(
                Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { showStudioTools = false; showAdvancedWorkspace = false }) { Text("My books") }
                    Text("Audiobook", style = MaterialTheme.typography.titleLarge)
                }
                if (activeProject == null) {
                    Text("Choose a book first", style = MaterialTheme.typography.headlineSmall)
                    Text("Open a book in your library and attach its EPUB and original audiobook.")
                } else {
                    Text(activeProject.title, style = MaterialTheme.typography.headlineLarge)
                    Text("ReadAlong uses the audiobook already attached to this book to learn its narrator, then creates synced narration on this phone.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("One narrator, like the original", style = MaterialTheme.typography.titleMedium)
                            Text("No voice assignment or speech settings. ReadAlong handles narrator recovery, story analysis, audio and word timing automatically.", style = MaterialTheme.typography.bodyMedium)
                            Text("Your original audiobook stays untouched.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Button(
                        enabled = !loading && !speechGenerationRunning,
                        onClick = { continueAudiobook(activeProject) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (loading) "Working…" else "Continue audiobook")
                    }
                    if (loading) {
                        CircularProgressIndicator()
                        qwenProgress?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary) }
            }
        } else {
            Column(
                Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onBack) { Text("Back") }
                    Text("Advanced audiobook tools", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { showAdvancedWorkspace = false }) { Text("Simple view") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onAnalysis) { Text("Story setup") }
                    TextButton(onClick = onCredentials) { Text("Settings") }
                }
    
                Text(
                    "Your EPUB, audiobook, transcripts, cast, voice profiles, generated audio, synchronization, and finished exports stay on this phone. Local Qwen models handle analysis and speech generation without uploading book text. Gemini chapter analysis is optional; GitHub Actions is used only when you choose cloud analysis or request M4B assembly.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Project backup and transfer", style = MaterialTheme.typography.titleMedium)
                        Text("Export a portable ZIP containing the source EPUB and audiobook, chapter analysis, cast and aliases, voice assets, generated segment audio, checkpoints, and M4B exports. Import verifies every file checksum and refuses to overwrite an existing project. Credentials and model weights are never included.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(enabled = !loading, onClick = { importProjectLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }) {
                            Text("Import project ZIP")
                        }
                    }
                }
    
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Local AI performance", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Choose how hard local analysis and speech synthesis work your phone. Changes apply when an inference model next loads.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { cpuThreadsMenu = true }) {
                                Text("CPU: " + if (generatorPreferences.generatorCpuThreads == 0) "Auto" else "${generatorPreferences.generatorCpuThreads} threads")
                            }
                            DropdownMenu(expanded = cpuThreadsMenu, onDismissRequest = { cpuThreadsMenu = false }) {
                                (listOf(0, 1, 2, 4, 6, 8)).forEach { count ->
                                    DropdownMenuItem(
                                        text = { Text(if (count == 0) "Auto" else "$count threads") },
                                        onClick = {
                                            cpuThreadsMenu = false
                                            scope.launch { app.appPreferences.update { it.copy(generatorCpuThreads = count) } }
                                        },
                                    )
                                }
                            }
                            OutlinedButton(onClick = { ramReserveMenu = true }) {
                                Text("RAM reserve: " + if (generatorPreferences.generatorRamReserveMb == 0) "Auto" else "${generatorPreferences.generatorRamReserveMb} MB")
                            }
                            DropdownMenu(expanded = ramReserveMenu, onDismissRequest = { ramReserveMenu = false }) {
                                (listOf(0, 256, 512, 1024, 1536)).forEach { reserve ->
                                    DropdownMenuItem(
                                        text = { Text(if (reserve == 0) "Auto (no extra reserve)" else "Keep ${reserve} MB free") },
                                        onClick = {
                                            ramReserveMenu = false
                                            scope.launch { app.appPreferences.update { it.copy(generatorRamReserveMb = reserve) } }
                                        },
                                    )
                                }
                            }
                        }
                        Text(
                            "GPU / NPU: not available in the current Android inference backends. Qwen speech and local text analysis currently run on CPU; ReadAlong will not show a GPU option until a real supported backend is integrated.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Text-analysis provider", style = MaterialTheme.typography.titleMedium)
                        Text("Mode: " + generatorPreferences.generatorAnalysisMode.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Local inference is separate from Qwen speech. Download the Qwen3 0.6B Instruct Q4_K_M model to enable local analysis. The self-test is an optional diagnostic; it never blocks analysis or audiobook generation.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Local model: " + (if (localAnalysisModelReady) "downloaded and SHA-256 verified" else "not downloaded") +
                                " · engine: " + (if (localAnalysisEngineReady) "ready" else "not ready") +
                                " · self-test: " + (if (localAnalysisSelfTestPassed) "passed (optional)" else "not run (optional)") + " · 484 MB",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !loading && !localAnalysisModelReady, onClick = {
                                loading = true
                                scope.launch {
                                    try {
                                        app.generatorAnalysisModelStore.download { progress ->
                                            scope.launch { localAnalysisModelProgress = progress }
                                        }
                                        localAnalysisModelReady = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.status().verified }
                                        val memoryStatus = app.generatorAnalysisModelStore.memoryStatus()
                                        localAnalysisMemoryReady = memoryStatus.ready
                                        localAnalysisMemoryMessage = memoryStatus.message
                                        localAnalysisEngineReady = app.generatorLocalAnalysisEngine.isAvailable()
                                        message = if (localAnalysisEngineReady) "Local Qwen3 model downloaded, verified, and ready for on-device analysis." else "Model downloaded and verified, but the native inference library is unavailable on this build."
                                    } catch (failure: Exception) {
                                        message = failure.message ?: "Could not download the local analysis model."
                                    } finally {
                                        localAnalysisModelProgress = null
                                        loading = false
                                    }
                                }
                            }) { Text(if (localAnalysisModelReady) "Model verified" else "Download local model") }
                            TextButton(enabled = !loading && localAnalysisModelReady, onClick = {
                                scope.launch {
                                    runCatching { app.generatorAnalysisModelStore.delete() }
                                        .onSuccess {
                                            localAnalysisModelReady = false
                                            localAnalysisEngineReady = false
                                            message = "Local analysis model deleted."
                                        }
                                        .onFailure { message = it.message ?: "Could not delete the model." }
                                }
                            }) { Text("Delete") }
                        }
                        localAnalysisModelProgress?.let { progress ->
                            Text(
                                "Downloaded " + (progress.downloadedBytes / (1024 * 1024)) + " MB" +
                                    (progress.totalBytes?.let { " / " + (it / (1024 * 1024)) + " MB" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            localAnalysisMemoryMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            enabled = localAnalysisEngineReady && localAnalysisMemoryReady && !localAnalysisTestBusy && !loading,
                            onClick = {
                                scope.launch {
                                    localAnalysisTestBusy = true
                                    val startedAt = android.os.SystemClock.elapsedRealtime()
                                    val testChapterId = "local-model-self-test"
                                    val excerpt = "Mira stepped into the room. \"Stop right there,\" she said."
                                    val chunk = JSONObject()
                                        .put("chunk_index", 0)
                                        .put("block_offset", 0)
                                        .put("char_offset", 0)
                                        .put("next_block_offset", 1)
                                        .put("next_char_offset", 0)
                                        .put("end_reached", true)
                                    try {
                                        val runtimeInfo = app.generatorLocalAnalysisEngine.runtimeInfo()
                                        val raw = app.generatorLocalAnalysisEngine.generate(
                                            com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.systemPrompt(),
                                            com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.userPrompt(
                                                testChapterId, "Local model self-test", excerpt, JSONArray(),
                                            ),
                                            maxTokens = 500,
                                        )
                                        com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.parseAndValidate(
                                            raw, testChapterId, excerpt, emptySet(), chunk,
                                        )
                                        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                                        app.appPreferences.update {
                                            it.copy(generatorLocalAnalysisValidatedVersion = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current())
                                        }
                                        com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                        localAnalysisTestMessage = "Local model passed schema and quote checks in ${elapsed} ms."
                                        com.example.readalong.data.diagnostics.DebugLog.record(
                                            app,
                                            "local-analysis-self-test",
                                            "Local model passed on-device self-test; durationMs=${elapsed}; runtime=${runtimeInfo.take(800)}",
                                        )
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        localAnalysisTestMessage = failure.message ?: "Local model self-test failed."
                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-self-test-error", "Local model failed on-device self-test", failure)
                                    } finally {
                                        runCatching { app.generatorLocalAnalysisEngine.unload() }
                                        localAnalysisTestBusy = false
                                    }
                                }
                            },
                        ) { Text(if (localAnalysisTestBusy) "Testing local model…" else "Optional self-test") }
                        localAnalysisTestMessage?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = { aiModePicker = true }) { Text("Choose analysis mode") }
                        TextButton(onClick = {
                            scope.launch {
                                app.appPreferences.update { it.copy(generatorCloudAllowed = !it.generatorCloudAllowed) }
                            }
                        }) { Text(if (generatorPreferences.generatorCloudAllowed) "Disable cloud analysis" else "Allow cloud analysis") }
                        TextButton(onClick = {
                            scope.launch {
                                app.appPreferences.update { it.copy(generatorCloudFallbackAllowed = !it.generatorCloudFallbackAllowed) }
                            }
                        }) { Text(if (generatorPreferences.generatorCloudFallbackAllowed) "Disable cloud fallback" else "Allow cloud fallback") }
                        Text(
                            "Cloud text analysis: ${if (generatorPreferences.generatorCloudAllowed) "permitted" else "blocked"} · fallback: ${if (generatorPreferences.generatorCloudFallbackAllowed) "permitted" else "blocked"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
    
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("On-device Qwen speech", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Speech runs locally on this phone; no cloud GPU, Qwen API key, or paid inference account is required. The 0.6B CustomVoice model creates one reusable narrator voice from your source audiobook. Character voices and the 1.7B VoiceDesign model are not part of this workflow.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("Speech model: ${if (qwenSpeechReady) "verified and ready" else "not downloaded"}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = !loading && !qwenSpeechReady, onClick = {
                                loading = true
                                qwenProgress = "Preparing Speech model download…"
                                scope.launch {
                                    try {
                                        app.generatorQwenSpeechGenerator.downloadSpeechModel { progress ->
                                            scope.launch {
                                                val total = progress.totalBytes?.let { " / ${it / (1024 * 1024)} MB" }.orEmpty()
                                                qwenProgress = "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB$total"
                                            }
                                        }
                                        qwenSpeechReady = app.generatorQwenSpeechGenerator.isSpeechModelReady()
                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "model", "Qwen speech model download and checksum verification completed")
                                        message = "Qwen Speech model downloaded and SHA-256 verified on this phone."
                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                        message = failure.message ?: "Could not download Qwen CustomVoice."
                                    } finally {
                                        loading = false
                                        qwenProgress = null
                                    }
                                }
                            }) { Text(if (qwenSpeechReady) "Speech model ready" else "Download speech model") }
                        }
                        qwenProgress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            "Model files stay in private phone storage. The first download is large; interrupted downloads resume and each file is checksum-verified.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
    
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Hugging Face models", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Chatterbox Turbo ONNX · Q4F16 · MIT license. Downloads the pinned model files directly from Hugging Face, verifies every file with SHA-256, and keeps everything on this phone.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            if (chatterboxReady) "Model files installed and verified" else "Not downloaded · approximately 560 MB",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            enabled = !loading && !chatterboxReady,
                            onClick = {
                                loading = true
                                chatterboxProgress = "Reading Hugging Face model manifest…"
                                scope.launch {
                                    try {
                                        chatterboxModelStore.install { progress ->
                                            scope.launch {
                                                val percent = if (progress.totalBytes > 0L)
                                                    (progress.downloadedBytes * 100L / progress.totalBytes).coerceIn(0L, 100L)
                                                else 0L
                                                chatterboxProgress = "$percent% · ${progress.fileName} · ${progress.completedFiles}/${progress.totalFiles} files"
                                            }
                                        }
                                        chatterboxReady = chatterboxModelStore.status().installed
                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "model", "Hugging Face Chatterbox Turbo Q4F16 model downloaded and SHA-256 verified")
                                        message = "Chatterbox Turbo model files are installed and verified on this phone. The Android inference adapter is not connected yet."
                                    } catch (failure: Exception) {
                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Hugging Face model download failed", failure)
                                        message = failure.message ?: "Could not download the Hugging Face model."
                                    } finally {
                                        loading = false
                                        chatterboxProgress = null
                                    }
                                }
                            },
                        ) { Text(if (chatterboxReady) "Model installed" else "Download Chatterbox Turbo") }
                        chatterboxProgress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            "This installs model files only. It does not switch generation away from Qwen or system TTS yet; the Android runtime and narrator-conditioning adapter must be integrated and tested separately.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text("Create a project from an imported EPUB", style = MaterialTheme.typography.titleMedium)
                if (editions.isEmpty()) {
                    Text("No EPUB is attached to a library book yet. Open a book, import its EPUB, then return here.")
                } else {
                    editions.forEach { edition ->
                        val book = books.firstOrNull { it.id == edition.bookId }
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(edition.title.ifBlank { book?.title ?: "Imported EPUB" }, style = MaterialTheme.typography.titleSmall)
                                Text(book?.title ?: "Library book", style = MaterialTheme.typography.bodySmall)
                                Button(enabled = !loading, onClick = { createProject(edition) }) {
                                    Text("Create or resume project")
                                }
                            }
                        }
                    }
                }
    
                if (projects.isNotEmpty()) {
                    Text("On-device projects", style = MaterialTheme.typography.titleMedium)
                    projects.forEach { project ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(project.title, style = MaterialTheme.typography.titleSmall)
                                Text("Project ${project.id.take(18)}… · ${project.status}", style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(enabled = !loading, onClick = {
                                    pendingArchiveProjectId = project.id
                                    val safeName = project.title.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(48).ifBlank { "ReadAlong_Project" }
                                    exportProjectLauncher.launch("$safeName.readalong.zip")
                                }) { Text("Export project ZIP") }
                                OutlinedButton(enabled = !loading, onClick = {
                                    pendingArchiveProjectId = project.id
                                    val safeName = project.title.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(48).ifBlank { "ReadAlong_Project" }
                                    exportProjectLauncher.launch("$safeName.readalong.zip")
                                }) { Text("Export project ZIP") }
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("Local audiobook speaker detection", style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "Choose the original audiobook. ReadAlong will detect speech turns and keep speaker identities consistent across the entire recording. Audio is processed in bounded 30-second windows on this phone.",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Text(
                                            "Speaker models: ${if (diarizationModelsReady) "installed and verified" else "not installed"} · detected turns: ${diarizationTurnCountByProject[project.id] ?: 0} · voices: ${diarizationSpeakerCountByProject[project.id] ?: 0}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        if (!diarizationModelsReady) {
                                            OutlinedButton(enabled = !loading && diarizationRunningProjectId == null, onClick = {
                                                loading = true
                                                scope.launch {
                                                    try {
                                                        diarizationModelStore.download { progress ->
                                                            scope.launch {
                                                                diarizationProgressByProject = diarizationProgressByProject + (project.id to "${progress.model}: ${progress.downloaded / (1024 * 1024)} MB")
                                                            }
                                                        }
                                                        diarizationModelsReady = true
                                                        message = "Offline speaker models installed and verified."
                                                    } catch (failure: Exception) {
                                                        message = failure.message ?: "Could not install speaker models."
                                                    } finally { loading = false }
                                                }
                                            }) { Text("Download local speaker models") }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(enabled = !loading && diarizationRunningProjectId == null, onClick = {
                                                pendingDiarizationProjectId = project.id
                                                diarizationAudioLauncher.launch(arrayOf("audio/*"))
                                            }) { Text(if (diarizationAudioUriByProject[project.id].isNullOrBlank()) "Choose audiobook" else "Change audiobook") }
                                            Button(enabled = diarizationModelsReady && !diarizationAudioUriByProject[project.id].isNullOrBlank() &&
                                                diarizationRunningProjectId == null && !loading, onClick = {
                                                scope.launch {
                                                    val state = app.generatorRepository.getDiarizationState(project.id)
                                                    if (state == null) { message = "Choose the source audiobook first."; return@launch }
                                                    diarizationRunningProjectId = project.id
                                                    var latestCheckpoint = state.checkpointJson
                                                    try {
                                                        app.generatorRepository.saveDiarizationState(project.id, state.audioUri, state.durationMs, latestCheckpoint, "running")
                                                        val engine = com.example.readalong.data.generator.LocalSpeakerDiarizationEngine(
                                                            context = context,
                                                            models = diarizationModelStore,
                                                            onWindowCompleted = { turns ->
                                                                app.generatorRepository.saveDiarizationTurns(project.id, turns)
                                                            },
                                                            onCheckpoint = { checkpoint ->
                                                                latestCheckpoint = checkpoint
                                                                app.generatorRepository.saveDiarizationState(project.id, state.audioUri, state.durationMs, checkpoint, "running")
                                                            },
                                                            onProgress = { progress ->
                                                                scope.launch {
                                                                    diarizationProgressByProject = diarizationProgressByProject + (project.id to "${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s")
                                                                }
                                                            },
                                                        )
                                                        engine.diarize(Uri.parse(state.audioUri), state.durationMs, state.checkpointJson).collect { }
                                                        app.generatorRepository.saveDiarizationState(project.id, state.audioUri, state.durationMs, latestCheckpoint, "completed")
                                                        val turnCount = app.generatorRepository.getSourceSpeakerTurnCount(project.id)
                                                        val speakerCount = app.generatorRepository.getSourceSpeakerIds(project.id).size
                                                        diarizationTurnCountByProject = diarizationTurnCountByProject + (project.id to turnCount)
                                                        diarizationSpeakerCountByProject = diarizationSpeakerCountByProject + (project.id to speakerCount)
                                                        message = "Detected $speakerCount voice identities across $turnCount speech turns."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        app.generatorRepository.saveDiarizationState(
                                                            project.id, state.audioUri, state.durationMs, latestCheckpoint, "paused",
                                                        )
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        app.generatorRepository.saveDiarizationState(project.id, state.audioUri, state.durationMs, latestCheckpoint, "failed")
                                                        message = failure.message ?: "Local speaker detection failed."
                                                    } finally { diarizationRunningProjectId = null }
                                                }
                                            }) { Text(if (diarizationRunningProjectId == project.id) "Detecting…" else "Detect speakers") }
                                        OutlinedButton(
                                            enabled = !loading && diarizationRunningProjectId == null &&
                                                !diarizationAudioUriByProject[project.id].isNullOrBlank(),
                                            onClick = {
                                                scope.launch {
                                                    val state = app.generatorRepository.getDiarizationState(project.id)
                                                    if (state == null) { message = "Choose the source audiobook first."; return@launch }
                                                    diarizationRunningProjectId = project.id
                                                    try {
                                                        val pipeline = com.example.readalong.data.generator.GeneratorSourceAudioPipeline(
                                                            context = context,
                                                            repository = app.generatorRepository,
                                                            diarizationModels = diarizationModelStore,
                                                            speechModel = app.speechModel,
                                                            transcriptionEngine = app.whistleEngine,
                                                            speechGenerator = app.generatorQwenSpeechGenerator,
                                                            chapterReader = app.generatorChapterReader,
                                                            localAnalysisEngine = app.generatorLocalAnalysisEngine,
                                                            buildFingerprint = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                        )
                                                        val result = pipeline.prepare(
                                                            projectId = project.id,
                                                            onProgress = { progress ->
                                                                diarizationProgressByProject = diarizationProgressByProject + (project.id to progress)
                                                            },
                                                            onDiarizationDownload = { progress ->
                                                                scope.launch {
                                                                    val total = progress.total?.takeIf { it > 0L }
                                                                    qwenProgress = if (total == null) "${progress.model}: ${progress.downloaded / (1024 * 1024)} MB"
                                                                    else "${progress.model}: ${(progress.downloaded * 100 / total).coerceIn(0, 100)}%"
                                                                }
                                                            },
                                                            onQwenDownload = { progress ->
                                                                scope.launch {
                                                                    val total = progress.totalBytes?.takeIf { it > 0L }
                                                                    qwenProgress = if (total == null) "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB"
                                                                    else "${progress.fileName}: ${(progress.downloadedBytes * 100 / total).coerceIn(0, 100)}%"
                                                                }
                                                            },
                                                        )
                                                        val turnCount = app.generatorRepository.getSourceSpeakerTurnCount(project.id)
                                                        val speakerCount = app.generatorRepository.getSourceSpeakerIds(project.id).size
                                                        diarizationTurnCountByProject = diarizationTurnCountByProject + (project.id to turnCount)
                                                        diarizationSpeakerCountByProject = diarizationSpeakerCountByProject + (project.id to speakerCount)
                                                        sourceTranscriptCountByProject = sourceTranscriptCountByProject + (
                                                            project.id to app.generatorRepository.getSourceTranscriptCount(project.id)
                                                        )
                                                        castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                        diarizationModelsReady = diarizationModelStore.status().installed
                                                        message = "Source-audio preparation finished: ${result.detectedSpeakers} speakers, ${result.transcriptPassages} transcript passages, and ${result.recoveredVoices} narrator voice recovered. ${result.unresolvedSpeakers} source samples were skipped; ${result.failures.size} attempts failed."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        message = failure.message ?: "Automatic source-audio preparation failed."
                                                    } finally {
                                                        diarizationRunningProjectId = null
                                                        qwenProgress = null
                                                    }
                                                }
                                            },
                                        ) { Text("Prepare single narrator voice automatically") }
                                        }
                                        OutlinedButton(
                                            enabled = !loading && diarizationRunningProjectId == null &&
                                                !diarizationAudioUriByProject[project.id].isNullOrBlank(),
                                            onClick = {
                                                scope.launch {
                                                    val state = app.generatorRepository.getDiarizationState(project.id)
                                                    if (state == null) { message = "Choose the source audiobook first."; return@launch }
                                                    diarizationRunningProjectId = project.id
                                                    try {
                                                        check(app.speechModel.available()) {
                                                            "Install the offline speech-recognition model in Settings before preparing the narrator voice."
                                                        }
                                                        val transcriber = com.example.readalong.data.generator.GeneratorSourceTranscriber(
                                                            engine = app.whistleEngine,
                                                            repository = app.generatorRepository,
                                                            onCheckpoint = { checkpoint ->
                                                                app.generatorRepository.saveDiarizationState(
                                                                    project.id, state.audioUri, state.durationMs, checkpoint, "running",
                                                                )
                                                            },
                                                            onProgress = { progress ->
                                                                diarizationProgressByProject = diarizationProgressByProject +
                                                                    (project.id to "Transcribed ${progress.processedMs / 1000}s / ${progress.totalMs / 1000}s · ${progress.savedSegments} new passages")
                                                            },
                                                        )
                                                        val total = transcriber.transcribe(
                                                            projectId = project.id,
                                                            audioUri = state.audioUri,
                                                            durationMs = state.durationMs,
                                                            checkpoint = state.checkpointJson,
                                                        )
                                                        app.generatorRepository.saveDiarizationState(
                                                            project.id, state.audioUri, state.durationMs,
                                                            app.generatorRepository.getDiarizationState(project.id)?.checkpointJson,
                                                            "completed",
                                                        )
                                                        val count = app.generatorRepository.getSourceTranscriptCount(project.id)
                                                        sourceTranscriptCountByProject = sourceTranscriptCountByProject + (project.id to count)
                                                        message = "Local transcription saved $total new passages. $count source passages are now available for character matching."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        message = failure.message ?: "Local source transcription failed."
                                                    } finally {
                                                        diarizationRunningProjectId = null
                                                    }
                                                }
                                            },
                                        ) { Text("Transcribe source audio locally") }
                                        Text(
                                            "Local transcript passages: ${sourceTranscriptCountByProject[project.id] ?: 0}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        OutlinedButton(
                                            enabled = !loading && diarizationRunningProjectId == null &&
                                                !diarizationAudioUriByProject[project.id].isNullOrBlank(),
                                            onClick = {
                                                scope.launch {
                                                    val state = app.generatorRepository.getDiarizationState(project.id)
                                                    if (state == null) { message = "Choose the source audiobook first."; return@launch }
                                                    diarizationRunningProjectId = project.id
                                                    try {
                                                        val recovery = com.example.readalong.data.generator.GeneratorSourceVoiceRecovery(
                                                            context = context,
                                                            repository = app.generatorRepository,
                                                            speechGenerator = app.generatorQwenSpeechGenerator,
                                                        )
                                                        val result = recovery.recover(
                                                            projectId = project.id,
                                                            audioUri = state.audioUri,
                                                            durationMs = state.durationMs,
                                                            checkpoint = state.checkpointJson,
                                                            onProgress = { progress -> qwenProgress = progress },
                                                            onModelProgress = { progress ->
                                                                scope.launch {
                                                                    val total = progress.totalBytes?.takeIf { it > 0L }
                                                                    qwenProgress = if (total == null) "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB"
                                                                    else "${progress.fileName}: ${(progress.downloadedBytes * 100 / total).coerceIn(0, 100)}%"
                                                                }
                                                            },
                                                        )
                                                        castByProject = castByProject + (
                                                            project.id to app.generatorRepository.getCastMembers(project.id)
                                                        )
                                                        message = "Recovered ${result.cloned} single narrator voice profile locally. ${result.skipped.size} source samples were skipped; ${result.failures.size} attempts failed."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        message = failure.message ?: "Original voice recovery failed."
                                                    } finally {
                                                        diarizationRunningProjectId = null
                                                        qwenProgress = null
                                                    }
                                                }
                                            },
                                        ) { Text("Recover single narrator voice locally") }
                                        diarizationProgressByProject[project.id]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                    }
                                }
                                castByProject[project.id].orEmpty().forEach { castMember ->
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            "Cast: ${castMember.displayName} · ${castMember.genderPresentation} · ${if (castMember.voiceProfileId == null) "voice pending" else "voice ready"}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        val appearances = chaptersByProject[project.id].orEmpty().filter { chapter ->
                                            runCatching {
                                                val analysis = chapter.analysisJson?.let(::JSONObject) ?: JSONObject()
                                                val entities = analysis.optJSONArray("entities") ?: JSONArray()
                                                val dialogue = analysis.optJSONArray("dialogue") ?: JSONArray()
                                                val entityMatch = (0 until entities.length()).any { index ->
                                                    entities.optJSONObject(index)?.optString("speaker_id") == castMember.id
                                                }
                                                val dialogueMatch = (0 until dialogue.length()).any { index ->
                                                    dialogue.optJSONObject(index)?.optString("resolved_speaker_id") == castMember.id
                                                }
                                                entityMatch || dialogueMatch
                                            }.getOrDefault(false)
                                        }
                                        Text(
                                            "Role: ${castMember.castRole} · ${if (castMember.identityLocked) "identity locked" else "editable identity"}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Box {
                                            OutlinedButton(enabled = !loading, onClick = {
                                                castRoleMenuKey = if (castRoleMenuKey == castMember.id) null else castMember.id
                                            }) { Text("Change role · ${castMember.castRole}") }
                                            DropdownMenu(expanded = castRoleMenuKey == castMember.id, onDismissRequest = { castRoleMenuKey = null }) {
                                                listOf("character", "incidental", "narrator").forEach { nextRole ->
                                                    DropdownMenuItem(text = { Text(nextRole.replaceFirstChar { it.uppercase() }) }, onClick = {
                                                        castRoleMenuKey = null
                                                        scope.launch {
                                                            try {
                                                                val aliasText = aliasesDraftByCast[castMember.id] ?: runCatching {
                                                                    val aliases = JSONArray(castMember.aliasesJson)
                                                                    (0 until aliases.length()).map { aliases.optString(it) }.joinToString(", ")
                                                                }.getOrDefault("")
                                                                app.generatorRepository.updateCastIdentity(
                                                                    castMember.id, nameDraftByCast[castMember.id] ?: castMember.displayName,
                                                                    aliasText.split(","), notesDraftByCast[castMember.id] ?: castMember.notes,
                                                                    castMember.identityLocked, nextRole,
                                                                )
                                                                castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                                message = "Changed ${castMember.displayName} to the $nextRole role."
                                                            } catch (failure: Exception) {
                                                                com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", "Could not change cast role.", failure)
                                                                message = failure.message ?: "Could not change cast role."
                                                            }
                                                        }
                                                    })
                                                }
                                            }
                                        }
    
                                        if (castMember.analysisEvidence.isNotBlank()) {
                                            Text("Analysis evidence: ${castMember.analysisEvidence}", style = MaterialTheme.typography.bodySmall)
                                            Text(
                                                "Speaker/character confidence: ${(castMember.analysisConfidence * 100).toInt()}%",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        Text(
                                            if (appearances.isEmpty()) "Chapter appearances: not identified yet"
                                            else "First appearance: ${appearances.first().title} · Latest: ${appearances.last().title} · ${appearances.size} chapter(s)",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        val usedSegments = segmentsByChapter.values.flatten().count { it.speakerId == castMember.id }
                                        Text("Assigned dialogue/narration segments: $usedSegments", style = MaterialTheme.typography.bodySmall)
                                        OutlinedTextField(
                                            value = nameDraftByCast[castMember.id] ?: castMember.displayName,
                                            onValueChange = { nameDraftByCast = nameDraftByCast + (castMember.id to it) },
                                            modifier = Modifier.fillMaxWidth(),
                                            label = { Text("Character name") },
                                            singleLine = true,
                                        )
                                        OutlinedTextField(
                                            value = aliasesDraftByCast[castMember.id] ?: runCatching {
                                                val a = JSONArray(castMember.aliasesJson)
                                                (0 until a.length()).map { a.optString(it) }.joinToString(", ")
                                            }.getOrDefault(""),
                                            onValueChange = { aliasesDraftByCast = aliasesDraftByCast + (castMember.id to it) },
                                            modifier = Modifier.fillMaxWidth(),
                                            label = { Text("Aliases (comma-separated)") },
                                        )
                                        OutlinedTextField(
                                            value = notesDraftByCast[castMember.id] ?: castMember.notes,
                                            onValueChange = { notesDraftByCast = notesDraftByCast + (castMember.id to it) },
                                            modifier = Modifier.fillMaxWidth(),
                                            label = { Text("Identity / appearance / personality notes") },
                                            minLines = 2,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(enabled = !loading, onClick = {
                                                scope.launch {
                                                    try {
                                                        val aliasText = aliasesDraftByCast[castMember.id] ?: runCatching {
                                                            val a = JSONArray(castMember.aliasesJson)
                                                            (0 until a.length()).map { a.optString(it) }.joinToString(", ")
                                                        }.getOrDefault("")
                                                        app.generatorRepository.updateCastIdentity(
                                                            castMember.id, nameDraftByCast[castMember.id] ?: castMember.displayName, aliasText.split(","),
                                                            notesDraftByCast[castMember.id] ?: castMember.notes,
                                                            castMember.identityLocked, castMember.castRole,
                                                        )
                                                        castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                        message = "Saved identity details for ${castMember.displayName}."
                                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                        message = failure.message ?: "Could not save character details."
                                                    }
                                                }
                                            }) { Text("Save character details") }
                                            TextButton(enabled = !loading, onClick = {
                                                scope.launch {
                                                    try {
                                                        val aliasText = aliasesDraftByCast[castMember.id] ?: runCatching {
                                                            val a = JSONArray(castMember.aliasesJson)
                                                            (0 until a.length()).map { a.optString(it) }.joinToString(", ")
                                                        }.getOrDefault("")
                                                        val nextLock = !castMember.identityLocked
                                                        app.generatorRepository.updateCastIdentity(
                                                            castMember.id, nameDraftByCast[castMember.id] ?: castMember.displayName, aliasText.split(","),
                                                            notesDraftByCast[castMember.id] ?: castMember.notes,
                                                            nextLock, castMember.castRole,
                                                        )
                                                        castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                        message = if (nextLock) "Locked ${castMember.displayName}; chapter analysis will preserve this identity." else "Unlocked ${castMember.displayName}."
                                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                        message = failure.message ?: "Could not change identity lock."
                                                    }
                                                }
                                            }) { Text(if (castMember.identityLocked) "Unlock identity" else "Lock identity") }
                                        }
                                        if (castByProject[project.id].orEmpty().size > 1) {
                                            Box {
                                                OutlinedButton(enabled = !loading, onClick = {
                                                    castMergeMenuKey = if (castMergeMenuKey == castMember.id) null else castMember.id
                                                }) { Text("Merge identity into…") }
                                                DropdownMenu(expanded = castMergeMenuKey == castMember.id, onDismissRequest = { castMergeMenuKey = null }) {
                                                    castByProject[project.id].orEmpty().filter { it.id != castMember.id }.forEach { target ->
                                                        DropdownMenuItem(text = { Text(target.displayName) }, onClick = {
                                                            castMergeMenuKey = null
                                                            loading = true
                                                            scope.launch {
                                                                try {
                                                                    app.generatorRepository.mergeCastMembers(project.id, castMember.id, target.id)
                                                                    castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                                    message = "Merged ${castMember.displayName} into ${target.displayName}. Audio made with a different voice was invalidated for regeneration."
                                                                } catch (failure: Exception) {
                                                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", "Cast merge failed.", failure)
                                                                    message = failure.message ?: "Could not merge these identities."
                                                                } finally { loading = false }
                                                            }
                                                        })
                                                    }
                                                }
                                            }
                                        }
    
                                    }
                                }
                                if (castByProject[project.id].orEmpty().none { it.castRole == "narrator" }) {
                                    OutlinedButton(enabled = !loading, onClick = {
                                        scope.launch {
                                            try {
                                                val narrator = app.generatorRepository.ensureProvisionalCastMember(project.id, "Narrator", "Narration voice for the audiobook.")
                                                app.generatorRepository.updateCastIdentity(
                                                    narrator.id, narrator.displayName, emptyList(),
                                                    narrator.notes, narrator.identityLocked, "narrator",
                                                )
                                                castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                message = "Added a narrator voice slot."
                                            } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                message = failure.message ?: "Could not add narrator."
                                            }
                                        }
                                    }) { Text("Add narrator") }
                                }
                                OutlinedTextField(
                                    value = newCharacterNameByProject[project.id] ?: "",
                                    onValueChange = { newCharacterNameByProject = newCharacterNameByProject + (project.id to it) },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Add a character to this book") },
                                    singleLine = true,
                                )
                                OutlinedButton(
                                    enabled = !loading && !newCharacterNameByProject[project.id].isNullOrBlank(),
                                    onClick = {
                                        scope.launch {
                                            try {
                                                val character = app.generatorRepository.createConfirmedCastMember(
                                                    project.id, newCharacterNameByProject[project.id].orEmpty(),
                                                )
                                                castByProject = castByProject + (
                                                    project.id to app.generatorRepository.getCastMembers(project.id)
                                                )
                                                newCharacterNameByProject = newCharacterNameByProject + (project.id to "")
                                                message = "Added or confirmed ${character.displayName} in this book's character list."
                                            } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                message = failure.message ?: "Could not add this character."
                                            }
                                        }
                                    },
                                ) { Text("Add character") }
                                val unresolvedDialogue = chaptersByProject[project.id].orEmpty().flatMap { chapter ->
                                    val entries = runCatching {
                                        chapter.analysisJson?.let {
                                            val analysis = JSONObject(it)
                                            if (analysis.optBoolean("complete")) analysis.optJSONArray("dialogue") else null
                                        } ?: JSONArray()
                                    }.getOrDefault(JSONArray())
                                    (0 until entries.length()).mapNotNull { index ->
                                        val entry = entries.optJSONObject(index) ?: return@mapNotNull null
                                        val confidence = entry.optDouble("confidence", 0.0)
                                        val resolvedId = entry.optString("resolved_speaker_id")
                                        val resolvedMember = castByProject[project.id].orEmpty()
                                            .firstOrNull { it.id == resolvedId }
                                        val needsReview = resolvedId.isBlank() || resolvedMember == null ||
                                            resolvedMember.castRole == "narrator" ||
                                            (confidence < 0.75 && !entry.optBoolean("manual_reviewed"))
                                        if (needsReview && entry.optString("quote").isNotBlank()) {
                                            Triple(chapter, index, entry)
                                        } else null
                                    }
                                }
                                if (unresolvedDialogue.isNotEmpty()) {
                                    Text(
                                        "Speaker review · ${unresolvedDialogue.size} dialogue passage(s) need a character",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        "Review these before planning speech. Unreviewed dialogue is not automatically assigned to a character.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    val reviewOffset = (speakerReviewOffsetByProject[project.id] ?: 0)
                                        .coerceIn(0, (unresolvedDialogue.size - 1).coerceAtLeast(0))
                                    Text(
                                        "Showing ${reviewOffset + 1}–${minOf(reviewOffset + 30, unresolvedDialogue.size)} of ${unresolvedDialogue.size}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    unresolvedDialogue.drop(reviewOffset).take(30).forEach { (chapter, dialogueIndex, entry) ->
                                        val reviewKey = "${chapter.id}:$dialogueIndex"
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(
                                                "${chapter.title} · ${entry.optString("speaker_name").ifBlank { "Unattributed speaker" }}",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                            Text("“${entry.optString("quote").take(500)}”", style = MaterialTheme.typography.bodySmall)
                                            Box {
                                                OutlinedButton(
                                                    enabled = !loading && castByProject[project.id].orEmpty().any { it.castRole != "narrator" },
                                                    onClick = { speakerReviewMenuKey = reviewKey },
                                                ) { Text("Assign character") }
                                                DropdownMenu(
                                                    expanded = speakerReviewMenuKey == reviewKey,
                                                    onDismissRequest = { speakerReviewMenuKey = null },
                                                ) {
                                                    castByProject[project.id].orEmpty()
                                                        .filter { it.castRole != "narrator" }
                                                        .forEach { member ->
                                                            DropdownMenuItem(
                                                                text = { Text(member.displayName) },
                                                                onClick = {
                                                                    speakerReviewMenuKey = null
                                                                    scope.launch {
                                                                        try {
                                                                            app.generatorRepository.reviewDialogueSpeaker(
                                                                                project.id, chapter.id, dialogueIndex, member.id,
                                                                            )
                                                                            loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                                            castByProject = castByProject + (
                                                                                project.id to app.generatorRepository.getCastMembers(project.id)
                                                                            )
                                                                            message = "Assigned this dialogue to ${member.displayName}. Re-plan the chapter before generating speech."
                                                                        } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                                            message = failure.message ?: "Could not save speaker review."
                                                                        }
                                                                    }
                                                                },
                                                            )
                                                        }
                                                }
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            enabled = reviewOffset > 0,
                                            onClick = {
                                                speakerReviewOffsetByProject = speakerReviewOffsetByProject +
                                                    (project.id to (reviewOffset - 30).coerceAtLeast(0))
                                            },
                                        ) { Text("Previous 30") }
                                        OutlinedButton(
                                            enabled = reviewOffset + 30 < unresolvedDialogue.size,
                                            onClick = {
                                                speakerReviewOffsetByProject = speakerReviewOffsetByProject +
                                                    (project.id to (reviewOffset + 30))
                                            },
                                        ) { Text("Next 30") }
                                    }
                                }
                                val analyzedChapters = chaptersByProject[project.id].orEmpty().filter { chapter ->
                                    runCatching { chapter.analysisJson?.let { JSONObject(it).optBoolean("complete") } == true }.getOrDefault(false)
                                }
                                val allPlannedSegments = segmentsByChapter.values.flatten().filter { segment ->
                                    analyzedChapters.any { it.id == segment.chapterId }
                                }
                                val projectAudioSegments = allPlannedSegments.filter { it.audioPath != null && it.audioSha256 != null }
                                val projectUnalignedSegments = projectAudioSegments.filter { it.alignmentJson == null }
                                val projectChapters = chaptersByProject[project.id].orEmpty()
                                val projectChapterIds = projectChapters.map { it.id }.toSet()
                                val allProjectSegments = segmentsByChapter.filterKeys { it in projectChapterIds }.values.flatten()
                                val everyChapterHasSegments = projectChapters.isNotEmpty() &&
                                    projectChapters.all { chapter -> allProjectSegments.any { it.chapterId == chapter.id } }
                                val exportReady = (chapterCountByProject[project.id] ?: 0) > 0 &&
                                    projectFullyExportReadyChapterCountByProject[project.id] == chapterCountByProject[project.id] &&
                                    (projectSegmentCountByProject[project.id] ?: 0) > 0 &&
                                    projectExportReadySegmentCountByProject[project.id] == projectSegmentCountByProject[project.id]
                                Text(
                                    "${analyzedChapters.size} chapters analyzed · ${allPlannedSegments.size} segments planned · ${projectAudioSegments.size} audio segments saved",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    "Create the single narrator voice from your source audiobook first. All narration and dialogue will use that same voice.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedButton(
                                    enabled = localAnalysisEngineReady && !loading &&
                                        (chapterCountByProject[project.id] ?: 0) > 0,
                                    onClick = {
                                        loading = true
                                        qwenProgress = "Starting complete local EPUB analysis…"
                                        scope.launch {
                                            try {
                                                val analyzer = com.example.readalong.data.generator.GeneratorLocalProjectAnalyzer(
                                                    repository = app.generatorRepository,
                                                    chapterReader = app.generatorChapterReader,
                                                    engine = app.generatorLocalAnalysisEngine,
                                                    buildFingerprint = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                    onProgress = { progress -> qwenProgress = progress },
                                                )
                                                val result = analyzer.analyzeAll(project.id)
                                                castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                message = "Local-only analysis finished: ${result.completedChapters} chapters, ${result.processedChunks} chunks. ${result.remainingChapters} chapters remain. ${result.unresolvedDialogueLines} dialogue lines still need speaker review; none were silently assigned to the narrator."
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                com.example.readalong.data.diagnostics.DebugLog.record(app, "local-project-analysis-error", "Complete local EPUB analysis stopped; saved chunk checkpoints can resume.", failure)
                                                message = failure.message ?: "Complete local EPUB analysis failed."
                                            } finally {
                                                loading = false
                                                qwenProgress = null
                                            }
                                        }
                                    },
                                ) { Text("Analyze entire book locally") }
                                Button(
                                    enabled = localAnalysisEngineReady &&
                                        !loading && (chapterCountByProject[project.id] ?: 0) > 0,
                                    onClick = {
                                        loading = true
                                        qwenProgress = "Preparing the complete local audiobook pipeline…"
                                        scope.launch {
                                            try {
                                                check(app.speechModel.available()) {
                                                    "Install the offline speech-recognition model in Settings before generating and aligning the audiobook."
                                                }
                                                val sourceState = app.generatorRepository.getDiarizationState(project.id)
                                                if (sourceState?.audioUri?.isNotBlank() == true) {
                                                    val pipeline = com.example.readalong.data.generator.GeneratorSourceAudioPipeline(
                                                        context = context,
                                                        repository = app.generatorRepository,
                                                        diarizationModels = diarizationModelStore,
                                                        speechModel = app.speechModel,
                                                        transcriptionEngine = app.whistleEngine,
                                                        speechGenerator = app.generatorQwenSpeechGenerator,
                                                        chapterReader = app.generatorChapterReader,
                                                        localAnalysisEngine = app.generatorLocalAnalysisEngine,
                                                        buildFingerprint = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                    )
                                                    pipeline.prepare(
                                                        projectId = project.id,
                                                        onProgress = { progress -> scope.launch { qwenProgress = progress } },
                                                        onDiarizationDownload = { progress ->
                                                            scope.launch {
                                                                val total = progress.total?.takeIf { it > 0L }
                                                                qwenProgress = if (total == null) "${progress.model}: ${progress.downloaded / (1024 * 1024)} MB"
                                                                else "${progress.model}: ${(progress.downloaded * 100 / total).coerceIn(0, 100)}%"
                                                            }
                                                        },
                                                        onQwenDownload = { progress ->
                                                            scope.launch {
                                                                val total = progress.totalBytes?.takeIf { it > 0L }
                                                                qwenProgress = if (total == null) "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB"
                                                                else "${progress.fileName}: ${(progress.downloadedBytes * 100 / total).coerceIn(0, 100)}%"
                                                            }
                                                        },
                                                    )
                                                }
    
                                                check(app.speechModel.available()) {
                                                    "Install the offline speech-recognition model in Settings before generating and aligning the audiobook."
                                                }
                                                val cast = app.generatorRepository.getCastMembers(project.id)
                                                // Dialogue speaker attribution is metadata only: the narrator reads every line.
                                                val narrator = cast.firstOrNull { it.castRole == "narrator" }
                                                    ?: error("The project has no narrator voice role. Re-run local analysis to initialize it.")
                                                val narratorProfileId = narrator.voiceProfileId
                                                    ?: error("Recover the single narrator voice from your source audiobook before generating.")
                                                val narratorProfile = app.generatorRepository.getVoiceProfile(narratorProfileId)
                                                check(
                                                    narratorProfile?.status == "ready" &&
                                                        !narratorProfile.reusablePromptPath.isNullOrBlank() &&
                                                        !narratorProfile.reusablePromptSha256.isNullOrBlank() &&
                                                        app.generatorVoiceAssetStore.verify(
                                                            narratorProfile.reusablePromptPath,
                                                            narratorProfile.reusablePromptSha256,
                                                        )
                                                ) {
                                                    "The source-audiobook narrator voice is not ready. Run Recover single narrator voice locally first."
                                                }
                                                app.generatorRepository.enforceSingleNarratorVoice(
                                                    project.id, narrator.id, narratorProfileId,
                                                )
    
                                                castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                speechGenerationPaused = false
                                                speechGenerationRunning = true
                                                var plannedChapters = 0
                                                var plannedSegments = 0
                                                var generated = 0
                                                var aligned = 0
                                                val planner = com.example.readalong.data.generator.GeneratorChapterSegmentPlanner(
                                                    app.generatorRepository, app.generatorChapterReader,
                                                )
                                                val analyzer = com.example.readalong.data.generator.GeneratorLocalProjectAnalyzer(
                                                    repository = app.generatorRepository,
                                                    chapterReader = app.generatorChapterReader,
                                                    engine = app.generatorLocalAnalysisEngine,
                                                    buildFingerprint = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                    onProgress = { progress -> qwenProgress = progress },
                                                )
                                                try {
                                                    analyzer.analyzeAll(project.id) { chapter ->
                                                        val plan = planner.planChapter(project.id, chapter.id)
                                                        plannedChapters++
                                                        plannedSegments += plan.createdOrReusedSegments
                                                        val chapterSegments = app.generatorRepository.getChapterSegmentCount(project.id, chapter.id)
                                                        if (chapterSegments > 0) {
                                                            generated += app.generatorQwenSpeechGenerator.generateChapterSegments(
                                                                project.id, chapter.id,
                                                            ) { done, total, segmentId ->
                                                                qwenProgress = "Chapter ${chapter.ordinal + 1}: generated $done of $total · ${segmentId.take(14)}"
                                                            }
                                                            val chapterAlignment = app.generatorSegmentAligner.alignChapter(
                                                                project.id, chapter.id, ::wavDurationMs,
                                                            ) { done, total, segmentId ->
                                                                qwenProgress = "Chapter ${chapter.ordinal + 1}: aligned $done of $total · ${segmentId.take(14)}"
                                                            }
                                                            aligned += chapterAlignment.aligned + chapterAlignment.alreadyAligned
                                                            check(chapterAlignment.failed == 0) {
                                                                "Chapter ${chapter.title} has ${chapterAlignment.failed} segments that need word-alignment retry. Their audio remains saved."
                                                            }
                                                        }
                                                        qwenProgress = "Finished chapter ${chapter.ordinal + 1} · $plannedChapters chapters analyzed · $generated segments generated · $aligned aligned"
                                                    }
                                                } finally {
                                                    speechGenerationRunning = false
                                                }
                                                loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                app.generatorM4BExportCoordinator.submitExport(
                                                    project.id,
                                                    onProgress = { progress -> scope.launch { qwenProgress = progress } },
                                                )
                                                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                                message = "Full audiobook generation is complete on this phone: $plannedChapters chapters, $generated speech segments, and $aligned aligned segments. Encrypted M4B assembly has been submitted; save the returned artifact to your phone when the GitHub job finishes."
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                com.example.readalong.data.diagnostics.DebugLog.record(
                                                    app, "full-audiobook-pipeline-error",
                                                    "Full audiobook pipeline stopped. Completed chapter analysis, voice profiles, generated segments, and alignments remain saved for resume.",
                                                    failure,
                                                )
                                                message = failure.message ?: "Full audiobook generation stopped."
                                            } finally {
                                                speechGenerationRunning = false
                                                loading = false
                                                qwenProgress = null
                                            }
                                        }
                                    },
                                ) { Text("Run full generation pipeline") }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        enabled = (chapterCountByProject[project.id] ?: 0) > 0 && !loading,
                                        onClick = {
                                            loading = true
                                            qwenProgress = "Planning all analyzed chapters…"
                                            scope.launch {
                                                try {
                                                    var plannedChapters = 0
                                                    var plannedSegments = 0
                                                    com.example.readalong.data.generator.GeneratorChapterSegmentPlanner(
                                                        app.generatorRepository, app.generatorChapterReader
                                                    ).planProjectEach(project.id) { result ->
                                                        plannedChapters++
                                                        plannedSegments += result.createdOrReusedSegments
                                                    }
                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                    message = "Planned $plannedSegments segments across $plannedChapters analyzed chapters."
                                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not plan project speech."
                                                } finally {
                                                    loading = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text("Plan analyzed chapters") }
                                    Button(
                                        enabled = qwenSpeechReady && (projectSegmentCountByProject[project.id] ?: 0) > 0 && !loading,
                                        onClick = {
                                            loading = true
                                            speechGenerationRunning = true
                                            speechGenerationPaused = false
                                            qwenProgress = "Generating all audiobook speech…"
                                            scope.launch {
                                                try {
                                                    val count = app.generatorQwenSpeechGenerator.generateProjectSegments(project.id) { done, total, segmentId ->
                                                        scope.launch { qwenProgress = "Generated segment $done of $total · ${segmentId.take(16)}" }
                                                    }
                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                    message = "Generated or verified $count speech segments across the analyzed chapters."
                                                } catch (stopped: com.example.readalong.data.generator.GeneratorGenerationStoppedException) {
                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                    message = stopped.message
                                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not generate project speech."
                                                } finally {
                                                    loading = false
                                                    speechGenerationRunning = false
                                                    speechGenerationPaused = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text("Generate all speech") }
                                }
                                if (speechGenerationRunning) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(enabled = !speechGenerationPaused, onClick = {
                                            app.generatorQwenSpeechGenerator.pauseProjectGeneration()
                                            speechGenerationPaused = true
                                            qwenProgress = "Pausing after the current segment…"
                                        }) { Text("Pause after segment") }
                                        OutlinedButton(enabled = speechGenerationPaused, onClick = {
                                            app.generatorQwenSpeechGenerator.resumeProjectGeneration()
                                            speechGenerationPaused = false
                                            qwenProgress = "Resuming speech generation…"
                                        }) { Text("Resume") }
                                        TextButton(onClick = {
                                            app.generatorQwenSpeechGenerator.stopProjectGeneration()
                                            qwenProgress = "Stopping after the current segment…"
                                        }) { Text("Stop") }
                                    }
                                }
                                OutlinedButton(
                                    enabled = (projectSegmentCountByProject[project.id] ?: 0) > 0 && !loading,
                                    onClick = {
                                        loading = true
                                        qwenProgress = "Aligning all real word timestamps…"
                                        scope.launch {
                                            var aligned = 0
                                            var failed = 0
                                            var processed = 0
                                            try {
                                                val alignment = app.generatorSegmentAligner.alignProject(
                                                    project.id, ::wavDurationMs,
                                                ) { checked, total, segmentId ->
                                                    qwenProgress = "Aligned $checked of $total segments · ${segmentId.take(14)}"
                                                }
                                                aligned = alignment.aligned + alignment.alreadyAligned
                                                failed = alignment.failed
                                                loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                val detail = alignment.failures.take(3).joinToString("; ")
                                                message = "Saved word-level timing for $aligned segments. " +
                                                    (if (failed > 0) "$failed segments need retry. $detail" else "")
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                                                com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                message = failure.message ?: "Could not align project speech."
                                            } finally {
                                                loading = false
                                                qwenProgress = null
                                            }
                                        }
                                    },
                                ) { Text("Align all word timings") }
                                val orderedExportChapters = projectChapters.sortedBy { it.ordinal }
                                val exportSegmentsByChapter = allProjectSegments.groupBy { it.chapterId }
                                    .mapValues { (_, items) -> items.sortedBy { it.ordinal } }
                                // Export readiness is verified against every chapter/segment by the
                                // archive builder; the UI only needs the project-wide segment count.
                                val completedChaptersAvailable =
                                    (projectCompletedExportChapterCountByProject[project.id] ?: 0) > 0
                                val currentProgressAvailable =
                                    (projectCurrentProgressReadyCountByProject[project.id] ?: 0) > 0
                                val hasAnyExportableAudio = completedChaptersAvailable || currentProgressAvailable
                                OutlinedButton(
                                    enabled = hasAnyExportableAudio && tokenSaved && payloadKeySaved && !loading,
                                    onClick = { m4bExportScopePickerProjectId = project.id },
                                ) { Text("Export M4B…") }
                                if (m4bExportScopePickerProjectId == project.id) {
                                    AlertDialog(
                                        onDismissRequest = { m4bExportScopePickerProjectId = null },
                                        title = { Text("Choose M4B export") },
                                        text = {
                                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text("Each export is a new snapshot built from existing verified audio. Rebuilding never regenerates or replaces saved segments.")
                                                TextButton(
                                                    enabled = completedChaptersAvailable,
                                                    onClick = {
                                                        submitM4BExport(project.id, com.example.readalong.data.generator.GeneratorM4BExportScope.COMPLETED_CHAPTERS)
                                                    },
                                                ) {
                                                    Text("Completed chapters only")
                                                }
                                                TextButton(
                                                    enabled = currentProgressAvailable,
                                                    onClick = {
                                                        submitM4BExport(project.id, com.example.readalong.data.generator.GeneratorM4BExportScope.CURRENT_PROGRESS)
                                                    },
                                                ) {
                                                    Text("Current progress + ready segment prefix")
                                                }
                                                TextButton(
                                                    enabled = exportReady,
                                                    onClick = {
                                                        submitM4BExport(project.id, com.example.readalong.data.generator.GeneratorM4BExportScope.FULL)
                                                    },
                                                ) {
                                                    Text("Full audiobook")
                                                }
                                                Text(
                                                    "Partial exports stop at the first unfinished chapter so playback never skips ahead over missing story content.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        },
                                        confirmButton = {
                                            TextButton(onClick = { m4bExportScopePickerProjectId = null }) { Text("Cancel") }
                                        },
                                    )
                                }
                                exportsByProject[project.id].orEmpty().forEach { export ->
                                    val exportScopeLabel = when (export.exportScope) {
                                        "COMPLETED_CHAPTERS" -> "Completed chapters"
                                        "CURRENT_PROGRESS" -> "Progress snapshot"
                                        else -> "Full audiobook"
                                    }
                                    val exportedSegmentCount = runCatching { JSONArray(export.segmentIdsJson).length() }.getOrDefault(0)
                                    Text(
                                        "Saved $exportScopeLabel M4B · ${export.chapterCount} chapters" +
                                            (if (exportedSegmentCount > 0) " · $exportedSegmentCount segments" else "") +
                                            " · ${export.bytes / (1024L * 1024L)} MB",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            enabled = !loading,
                                            onClick = {
                                                pendingExport = export
                                                saveM4bLauncher.launch("${project.title}-${export.exportScope.lowercase().replace('_', '-')}-${export.createdAt}.m4b")
                                            },
                                        ) { Text("Save to Downloads") }
                                        TextButton(
                                            enabled = !loading && export.exportScope == "FULL",
                                            onClick = {
                                                loading = true
                                                qwenProgress = "Verifying generated audio and connecting EPUB word timings…"
                                                scope.launch {
                                                    try {
                                                        val result = app.generatorPlaybackSyncCoordinator.createPlayableBook(export.id)
                                                        message = "Added the generated audiobook to your library with its source EPUB and ${result.wordCount} word timings. Open the new book to read along; the original audiobook is unchanged."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-sync-error", "Could not publish generated audiobook with synchronized EPUB timings.", failure)
                                                        message = failure.message ?: "Could not add the generated audiobook to your library."
                                                    } finally {
                                                        loading = false
                                                        qwenProgress = null
                                                    }
                                                }
                                            },
                                        ) { Text("Add to library & sync") }
                                        TextButton(
                                            enabled = !loading,
                                            onClick = {
                                                scope.launch {
                                                    try {
                                                        app.generatorM4BExportStore.deleteExport(export.id)
                                                        exportsByProject = exportsByProject + (project.id to app.generatorRepository.getExports(project.id))
                                                        message = "Deleted the phone-local M4B export."
                                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                        message = failure.message ?: "Could not delete M4B export."
                                                    }
                                                }
                                            },
                                        ) { Text("Delete") }
                                    }
                                }
                                qwenProgress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                val reviewChapters = chaptersByProject[project.id].orEmpty()
                                val reviewIndex = (reviewChapterIndexByProject[project.id] ?: 0).coerceIn(0, (reviewChapters.size - 1).coerceAtLeast(0))
                                val chapterPage = chapterPageByProject[project.id] ?: 0
                                val totalChapterCount = chapterCountByProject[project.id] ?: reviewChapters.size
                                val absoluteChapterIndex = chapterPage * GENERATOR_CHAPTER_PAGE_SIZE + reviewIndex
                                if (reviewChapters.isNotEmpty()) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("Chapter ${absoluteChapterIndex + 1} of $totalChapterCount", style = MaterialTheme.typography.labelLarge)
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            TextButton(enabled = !loading && absoluteChapterIndex > 0, onClick = {
                                                if (reviewIndex > 0) {
                                                    reviewChapterIndexByProject = reviewChapterIndexByProject + (project.id to (reviewIndex - 1))
                                                } else {
                                                    scope.launch {
                                                        loading = true
                                                        try {
                                                            loadProjectChapterPage(project.id, chapterPage - 1, GENERATOR_CHAPTER_PAGE_SIZE - 1)
                                                        } finally {
                                                            loading = false
                                                        }
                                                    }
                                                }
                                            }) { Text("Previous") }
                                            TextButton(enabled = !loading && absoluteChapterIndex + 1 < totalChapterCount, onClick = {
                                                if (reviewIndex < reviewChapters.lastIndex) {
                                                    reviewChapterIndexByProject = reviewChapterIndexByProject + (project.id to (reviewIndex + 1))
                                                } else {
                                                    scope.launch {
                                                        loading = true
                                                        try {
                                                            loadProjectChapterPage(project.id, chapterPage + 1, 0)
                                                        } finally {
                                                            loading = false
                                                        }
                                                    }
                                                }
                                            }) { Text("Next") }
                                        }
                                    }
                                }
                                reviewChapters.drop(reviewIndex).take(1).forEach { chapter ->
                                    val chapterKey = chapter.id
                                    val chapterComplete = runCatching { chapter.analysisJson?.let { JSONObject(it).optBoolean("complete") } == true }.getOrDefault(false)
                                    val plannedSegments = segmentsByChapter[chapterKey].orEmpty()
                                    Text("${chapter.title} · ${if (chapterComplete) "analysis complete" else "analysis pending"} · ${plannedSegments.size} speech segments", style = MaterialTheme.typography.bodySmall)
                                    val providerComparison = runCatching {
                                        chapter.analysisJson?.let { JSONObject(it).optJSONObject("provider_comparison") }
                                    }.getOrNull()
                                    providerComparison?.let { comparison ->
                                        val discrepancies = comparison.optJSONArray("discrepancies") ?: JSONArray()
                                        val pendingDiscrepancies = (0 until discrepancies.length()).mapNotNull { index ->
                                            discrepancies.optJSONObject(index)?.takeIf { it.optString("resolution") == "needs_review" }
                                        }
                                        Card(Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text("AI comparison · ${pendingDiscrepancies.size} needs review", style = MaterialTheme.typography.titleSmall)
                                                Text(
                                                    if (pendingDiscrepancies.isEmpty()) "All detected differences have been reviewed. Provider evidence remains available in the project record."
                                                    else "Local and cloud results differ. Review each item; neither provider silently replaces the canonical cast or a manually confirmed speaker.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                                pendingDiscrepancies.forEach { discrepancy ->
                                                    Text("Chunk " + (discrepancy.optInt("chunk_index", -1) + 1) + " · " + discrepancy.optString("type").replace('_', ' ') + " · " + discrepancy.optString("key").take(180), style = MaterialTheme.typography.bodyMedium)
                                                    Text("Cloud: " + discrepancy.optString("cloud_value").ifBlank { "not detected" }, style = MaterialTheme.typography.bodySmall)
                                                    Text("Local: " + discrepancy.optString("local_value").ifBlank { "not detected" }, style = MaterialTheme.typography.bodySmall)
                                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        OutlinedButton(enabled = !loading, onClick = {
                                                            scope.launch {
                                                                runCatching {
                                                                    app.generatorRepository.resolveProviderDiscrepancy(project.id, chapter.id, discrepancy.optString("id"), "accepted")
                                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                                }.onFailure { failure -> message = failure.message ?: "Could not save review." }
                                                            }
                                                        }) { Text("Mark reviewed") }
                                                        TextButton(enabled = !loading, onClick = {
                                                            scope.launch {
                                                                runCatching {
                                                                    app.generatorRepository.resolveProviderDiscrepancy(project.id, chapter.id, discrepancy.optString("id"), "rejected")
                                                                    loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                                }.onFailure { failure -> message = failure.message ?: "Could not save review." }
                                                            }
                                                        }) { Text("Dismiss") }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    val chapterChunks = runCatching {
                                        chapter.analysisJson?.let { JSONObject(it).optJSONArray("chunks") } ?: JSONArray()
                                    }.getOrDefault(JSONArray())
                                    val comparedChunkIndices = buildSet {
                                        val indices = providerComparison?.optJSONArray("compared_chunk_indices") ?: JSONArray()
                                        for (index in 0 until indices.length()) indices.optInt(index, -1).takeIf { it >= 0 }?.let { add(it) }
                                        if (indices.length() == 0) {
                                            val legacyCount = providerComparison?.optInt("chunks_compared", 0) ?: 0
                                            for (index in 0 until minOf(legacyCount, chapterChunks.length())) {
                                                chapterChunks.optJSONObject(index)?.optJSONObject("chunk")?.optInt("chunk_index", -1)
                                                    ?.takeIf { it >= 0 }?.let { add(it) }
                                            }
                                        }
                                        val rows = providerComparison?.optJSONArray("discrepancies") ?: JSONArray()
                                        for (index in 0 until rows.length()) rows.optJSONObject(index)?.optInt("chunk_index", -1)?.takeIf { it >= 0 }?.let { add(it) }
                                        val unverifiable = providerComparison?.optJSONArray("unverifiable_chunks") ?: JSONArray()
                                        val currentBuild = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current()
                                        for (index in 0 until unverifiable.length()) {
                                            val entry = unverifiable.optJSONObject(index) ?: continue
                                            if (entry.optString("app_build") == currentBuild) {
                                                entry.optInt("chunk_index", -1).takeIf { it >= 0 }?.let { add(it) }
                                            }
                                        }
                                    }
                                    val currentLocalBuild = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current()
                                    val unverifiableEntries = providerComparison?.optJSONArray("unverifiable_chunks") ?: JSONArray()
                                    val unverifiableChunkCount = (0 until unverifiableEntries.length()).count { index ->
                                        unverifiableEntries.optJSONObject(index)?.optString("app_build") == currentLocalBuild
                                    }
                                    if (unverifiableChunkCount > 0) {
                                        Text(
                                            "$unverifiableChunkCount chunk(s) exceed the local model's safe context and were not compared. Their cloud results remain intact; local comparison was skipped.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    val pendingLocalChunks = (0 until chapterChunks.length()).count { index ->
                                        val chunkIndex = chapterChunks.optJSONObject(index)?.optJSONObject("chunk")?.optInt("chunk_index", -1) ?: -1
                                        chunkIndex >= 0 && chunkIndex !in comparedChunkIndices
                                    }
                                    val localVerificationMode = generatorPreferences.generatorAnalysisMode in setOf("CLOUD_FIRST", "HYBRID")
                                    if (pendingLocalChunks > 0 && localVerificationMode && localAnalysisEngineReady) {
                                        OutlinedButton(
                                            enabled = !loading && !localVerificationBusy,
                                            onClick = {
                                                scope.launch {
                                                    localVerificationBusy = true
                                                    try {
                                                        val result = app.generatorLocalAnalysisVerifier.verifyPending(project.id, chapter.id, maxChunks = 1)
                                                        loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                        message = result.message
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Exception) {
                                                        message = failure.message ?: "Local verification failed."
                                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-manual-verify-error", "Manual local verification failed", failure)
                                                    } finally {
                                                        localVerificationBusy = false
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(if (localVerificationBusy) "Verifying locally…" else "Verify next chunk locally ($pendingLocalChunks)")
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            enabled = chapterComplete && !loading,
                                            onClick = {
                                                loading = true
                                                scope.launch {
                                                    try {
                                                        val result = com.example.readalong.data.generator.GeneratorChapterSegmentPlanner(
                                                            app.generatorRepository, app.generatorChapterReader
                                                        ).planChapter(project.id, chapter.id)
                                                        segmentsByChapter = segmentsByChapter + (chapter.id to app.generatorRepository.getChapterSegmentPage(
                                                            project.id, chapter.id, 0,
                                                            com.example.readalong.data.generator.GeneratorRepository.DEFAULT_PAGE_SIZE,
                                                        ))
                                                        message = "Planned ${result.createdOrReusedSegments} segments: ${result.narratorSegments} narrator, ${result.dialogueSegments} character dialogue, and ${result.unresolvedDialogueQuotes} unassigned dialogue passages to review."
                                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                        message = failure.message ?: "Could not plan chapter speech."
                                                    } finally { loading = false }
                                                }
                                            },
                                        ) { Text("Plan segments") }
                                        Button(
                                            enabled = qwenSpeechReady && plannedSegments.isNotEmpty() && !loading,
                                            onClick = {
                                                loading = true
                                                qwenProgress = "Generating chapter speech…"
                                                scope.launch {
                                                    try {
                                                        val count = app.generatorQwenSpeechGenerator.generateChapterSegments(project.id, chapter.id) { done, total, segmentId ->
                                                            scope.launch { qwenProgress = "Generated segment $done of $total · ${segmentId.take(16)}" }
                                                        }
                                                        segmentsByChapter = segmentsByChapter + (chapter.id to app.generatorRepository.getChapterSegmentPage(
                                                            project.id, chapter.id, 0,
                                                            com.example.readalong.data.generator.GeneratorRepository.DEFAULT_PAGE_SIZE,
                                                        ))
                                                        message = "Generated or verified $count chapter speech segments on this phone."
                                                    } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                        message = failure.message ?: "Could not generate chapter speech."
                                                    } finally {
                                                        loading = false
                                                        qwenProgress = null
                                                    }
                                                }
                                            },
                                        ) { Text("Generate speech") }
                                    }
                                    val audioReadySegments = plannedSegments.filter { it.audioPath != null && it.audioSha256 != null }
                                    val unalignedSegments = audioReadySegments.filter { it.alignmentJson == null }
                                    OutlinedButton(
                                        enabled = audioReadySegments.isNotEmpty() && unalignedSegments.isNotEmpty() && !loading,
                                        onClick = {
                                            loading = true
                                            qwenProgress = "Aligning real word timestamps…"
                                            scope.launch {
                                                var aligned = 0
                                                var failed = 0
                                                try {
                                                    val alignment = app.generatorSegmentAligner.alignSegments(
                                                        unalignedSegments.map { it.id }, ::wavDurationMs,
                                                    ) { checked, total, segmentId ->
                                                        qwenProgress = "Aligned $checked of $total · ${segmentId.take(14)}"
                                                    }
                                                    aligned = alignment.aligned + alignment.alreadyAligned
                                                    failed = alignment.failed
                                                    segmentsByChapter = segmentsByChapter + (chapter.id to app.generatorRepository.getChapterSegmentPage(
                                                            project.id, chapter.id, 0,
                                                            com.example.readalong.data.generator.GeneratorRepository.DEFAULT_PAGE_SIZE,
                                                        ))
                                                    val detail = alignment.failures.take(3).joinToString("; ")
                                                    message = "Saved real word-level timestamps for $aligned segments. " +
                                                        (if (failed > 0) "$failed segments need an alignment retry. $detail" else "")
                                                } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not align generated speech."
                                                } finally {
                                                    loading = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text("Align word timings") }
                                }
                                Button(
                                    enabled = currentProviderPlan.canStart && !loading,
                                    onClick = {
                                        loading = true
                                        scope.launch {
                                            try {
                                                val now = System.currentTimeMillis()
                                                val job = com.example.readalong.data.generator.GeneratorJobEntity(
                                                    id = "validate-${UUID.randomUUID()}",
                                                    projectId = project.id,
                                                    segmentId = null,
                                                    operation = "validate-project",
                                                    idempotencyKey = "validate-${project.id}-${UUID.randomUUID()}",
                                                    createdAt = now,
                                                    updatedAt = now,
                                                )
                                                val payload = JSONObject()
                                                    .put("schema_version", 1)
                                                    .put("project_id", project.id)
                                                    .put("job_id", job.id)
                                                    .put("operation", job.operation)
                                                    .toString()
                                                com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-submit", "Submitting cloud job operation=${job.operation}; job=${job.id}")
                                                val submitted = app.generatorJobSubmission.submit(job, payload)
                                                com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                                message = if (submitted.alreadySubmitted) {
                                                    "This validation job was already submitted."
                                                } else {
                                                    "Encrypted validation job uploaded and dispatched to GitHub Actions."
                                                }
                                            } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                message = failure.message ?: "Could not submit the validation job."
                                            } finally { loading = false }
                                        }
                                    },
                                ) { Text("Test encrypted GitHub job") }
                                Button(
                                    enabled = currentProviderPlan.canStart && !loading,
                                    onClick = {
                                        loading = true
                                        scope.launch {
                                            try {
                                                val chapter = findNextIncompleteChapter(project.id)
                                                    ?: error("All indexed chapters have completed analysis.")
                                                val currentChapter = app.generatorRepository.getChapter(chapter.id) ?: chapter
                                                val analysisMode = runCatching {
                                                    com.example.readalong.data.generator.GeneratorAnalysisMode.valueOf(generatorPreferences.generatorAnalysisMode)
                                                }.getOrDefault(com.example.readalong.data.generator.GeneratorAnalysisMode.CLOUD_FIRST)
                                                val providerPlan = com.example.readalong.data.generator.GeneratorAnalysisProviderPolicy.plan(
                                                    analysisMode,
                                                    com.example.readalong.data.generator.GeneratorAnalysisAvailability(
                                                        localReady = localAnalysisEngineReady,
                                                        cloudReady = tokenSaved && payloadKeySaved,
                                                        cloudPermitted = generatorPreferences.generatorCloudAllowed,
                                                    ),
                                                    allowCloudFallback = generatorPreferences.generatorCloudFallbackAllowed,
                                                )
                                                require(providerPlan.canStart) {
                                                    providerPlan.blockedReason ?: "No permitted audiobook analysis provider is ready."
                                                }
                                                val primaryProvider = providerPlan.primary.first()
                                                val verifyLocally = providerPlan.verification.contains(com.example.readalong.data.generator.GeneratorAnalysisProvider.LOCAL) ||
                                                    (analysisMode == com.example.readalong.data.generator.GeneratorAnalysisMode.HYBRID &&
                                                        providerPlan.primary.contains(com.example.readalong.data.generator.GeneratorAnalysisProvider.LOCAL))
                                                val previousAnalysis = currentChapter.analysisJson?.let { JSONObject(it) }
                                                require(previousAnalysis?.optBoolean("complete") != true) {
                                                    "This chapter has already been fully analyzed."
                                                }
                                                val blockOffset = previousAnalysis?.optInt("next_block_offset") ?: 0
                                                val charOffset = previousAnalysis?.optInt("next_char_offset") ?: 0
                                                val chunkIndex = (previousAnalysis?.optInt("last_chunk_index", -1) ?: -1) + 1
                                                val textChunk = app.generatorChapterReader.readTextChunk(
                                                    projectId = project.id,
                                                    chapterId = chapter.id,
                                                    blockOffset = blockOffset,
                                                    charOffset = charOffset,
                                                    maxChars = if (primaryProvider == com.example.readalong.data.generator.GeneratorAnalysisProvider.LOCAL || verifyLocally) 4_000 else 60_000,
                                                )
                                                require(textChunk.text.isNotBlank()) { "The selected chapter chunk contains no readable text." }
                                                val knownCast = JSONArray().apply {
                                                    app.generatorRepository.getCastMembers(project.id).take(50).forEach { member ->
                                                        put(JSONObject()
                                                            .put("speaker_id", member.id)
                                                            .put("canonical_name", member.displayName)
                                                            .put("identity_kind", member.identityKind)
                                                            .put("gender_presentation", member.genderPresentation)
                                                            .put("aliases", runCatching { JSONArray(member.aliasesJson) }.getOrDefault(JSONArray()))
                                                            .put("notes", member.notes)
                                                            .put("voice_profile_id", member.voiceProfileId))
                                                    }
                                                }
                                                val now = System.currentTimeMillis()
                                                val job = com.example.readalong.data.generator.GeneratorJobEntity(
                                                    id = "analysis-${UUID.randomUUID()}",
                                                    projectId = project.id,
                                                    segmentId = null,
                                                    operation = "analyze-chapter",
                                                    idempotencyKey = "analysis-${project.id}-${UUID.randomUUID()}",
                                                    createdAt = now,
                                                    updatedAt = now,
                                                )
                                                val payload = JSONObject()
                                                    .put("schema_version", 1)
                                                    .put("project_id", project.id)
                                                    .put("job_id", job.id)
                                                    .put("operation", job.operation)
                                                    .put("chapter", JSONObject()
                                                        .put("chapter_id", chapter.id)
                                                        .put("title", chapter.title)
                                                        .put("text", textChunk.text)
                                                        .put("known_cast", knownCast))
                                                    .put("chunk", JSONObject()
                                                        .put("chunk_index", chunkIndex)
                                                        .put("block_offset", blockOffset)
                                                        .put("char_offset", charOffset)
                                                        .put("next_block_offset", textChunk.nextBlockOffset)
                                                        .put("next_char_offset", textChunk.nextCharOffset)
                                                        .put("end_reached", textChunk.endReached))
                                                    .toString()
                                                if (primaryProvider == com.example.readalong.data.generator.GeneratorAnalysisProvider.LOCAL) {
                                                    val localJob = job.copy(
                                                        id = "local-analysis-${UUID.randomUUID()}",
                                                        operation = "analyze-chapter-local",
                                                        idempotencyKey = "local-analysis-${project.id}-${UUID.randomUUID()}",
                                                    )
                                                    app.generatorRepository.enqueueJob(localJob)
                                                    app.generatorRepository.recordJobResult(localJob.id, "running")
                                                    try {
                                                        com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis", "Running local chapter analysis; job=${localJob.id}; chunk=${chunkIndex}")
                                                        val raw = app.generatorLocalAnalysisEngine.generate(
                                                            com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.systemPrompt(),
                                                            com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.userPrompt(
                                                                chapter.id,
                                                                chapter.title,
                                                                textChunk.text,
                                                                com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.boundedKnownCast(knownCast, textChunk.text),
                                                            ),
                                                        )
                                                        val localKnownCast = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.boundedKnownCast(knownCast, textChunk.text)
                                                        val knownIds = (0 until localKnownCast.length()).mapNotNull { index ->
                                                            localKnownCast.optJSONObject(index)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                                                        }.toSet()
                                                        val analysis = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.attachProvenance(
                                                            com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.parseAndValidate(
                                                                raw, chapter.id, textChunk.text, knownIds, JSONObject(payload).getJSONObject("chunk"),
                                                            ),
                                                            com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                        )
                                                        app.generatorRepository.saveChapterAnalysis(project.id, chapter.id, analysis.toString())
                                                        app.generatorRepository.recordJobResult(localJob.id, "result_saved")
                                                        castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                        loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
                                                        message = "Local Qwen3 analysis saved for chunk ${chunkIndex + 1} of ${chapter.title}. Remaining chapter text: ${!textChunk.endReached}."
                                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                        throw cancelled
                                                    } catch (localFailure: Exception) {
                                                        app.generatorRepository.recordJobResult(localJob.id, "failed", error = localFailure.message ?: "Local analysis failed.")
                                                        if (com.example.readalong.data.generator.GeneratorAnalysisProvider.CLOUD in providerPlan.fallback) {
                                                            val fallbackJob = job.copy(
                                                                id = "analysis-cloud-${UUID.randomUUID()}",
                                                                idempotencyKey = "analysis-cloud-${project.id}-${UUID.randomUUID()}",
                                                            )
                                                            val fallbackPayload = JSONObject(payload)
                                                                .put("job_id", fallbackJob.id)
                                                                .put("operation", fallbackJob.operation)
                                                                .toString()
                                                            com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-fallback", "Local analysis failed; explicit cloud fallback permitted; job=${fallbackJob.id}", localFailure)
                                                            app.generatorJobSubmission.submit(fallbackJob, fallbackPayload)
                                                            com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                                            message = "Local analysis failed validation. Your enabled cloud fallback was submitted."
                                                        } else {
                                                            throw localFailure
                                                        }
                                                    } finally {
                                                        runCatching { app.generatorLocalAnalysisEngine.unload() }
                                                    }
                                                } else {
                                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-submit", "Submitting cloud job operation=${job.operation}; job=${job.id}")
                                                    app.generatorJobSubmission.submit(job, payload)
                                                    com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                                    message = "Submitted chapter chunk ${chunkIndex + 1} (${textChunk.text.length} characters) of ${chapter.title}. Remaining chapter text: ${!textChunk.endReached}."
                                                }
                                                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                message = failure.message ?: "Could not submit chapter analysis."
                                            } finally { loading = false }
                                        }
                                    },
                                ) { Text("Analyze / continue next chapter") }
                            }
                        }
                    }
                }
                if (localJobs.isNotEmpty()) {
                    Text("On-device job checkpoints", style = MaterialTheme.typography.titleMedium)
                    localJobs.sortedByDescending { it.updatedAt }.forEach { job ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(job.operation, style = MaterialTheme.typography.titleSmall)
                                Text("${job.id.take(22)}… · ${job.status}", style = MaterialTheme.typography.bodySmall)
                                if (job.operation == "assemble-m4b" && job.status == "succeeded") {
                                    Button(
                                        enabled = !loading,
                                        onClick = {
                                            loading = true
                                            scope.launch {
                                                try {
                                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-download", "Downloading completed M4B export job=${job.id}")
                                                    val saved = app.generatorJobMonitor.downloadM4BExport(
                                                        job.id,
                                                        File(context.cacheDir, job.id + ".artifact.zip"),
                                                        app.generatorM4BExportStore,
                                                    )
                                                    exportsByProject = exportsByProject + (job.projectId to app.generatorRepository.getExports(job.projectId))
                                                    localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                                    message = "Saved verified M4B to phone storage: " + saved.chapterCount + " chapters, " + (saved.bytes / (1024L * 1024L)) + " MB."
                                                } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not save the M4B artifact."
                                                } finally {
                                                    loading = false
                                                }
                                            }
                                        },
                                    ) { Text("Save M4B to phone") }
                                }
                                if (job.operation == "analyze-chapter" && job.status == "succeeded") {
                                    Button(
                                        enabled = !loading,
                                        onClick = {
                                            loading = true
                                            scope.launch {
                                                try {
                                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-download", "Downloading completed chapter analysis job=${job.id}")
                                                    val result = app.generatorJobMonitor.downloadChapterAnalysis(job.id)
                                                    com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                                    message = "Saved cloud chapter analysis on this phone: ${result.entityCount} entities and ${result.dialogueCount} dialogue entries."
                                                    val currentMode = runCatching {
                                                        com.example.readalong.data.generator.GeneratorAnalysisMode.valueOf(generatorPreferences.generatorAnalysisMode)
                                                    }.getOrDefault(com.example.readalong.data.generator.GeneratorAnalysisMode.CLOUD_FIRST)
                                                    val shouldVerifyLocally = localAnalysisEngineReady &&
                                                        currentMode in setOf(
                                                            com.example.readalong.data.generator.GeneratorAnalysisMode.CLOUD_FIRST,
                                                            com.example.readalong.data.generator.GeneratorAnalysisMode.HYBRID,
                                                        )
                                                    if (shouldVerifyLocally && result.chunkJson != null && result.chunkIndex >= 0) {
                                                        try {
                                                            val chunk = JSONObject(result.chunkJson)
                                                            val excerpt = app.generatorChapterReader.readTextChunk(
                                                                projectId = job.projectId,
                                                                chapterId = result.chapterId,
                                                                blockOffset = chunk.optInt("block_offset"),
                                                                charOffset = chunk.optInt("char_offset"),
                                                                maxChars = 4_000,
                                                            )
                                                            require(
                                                                excerpt.nextBlockOffset == chunk.optInt("next_block_offset") &&
                                                                    excerpt.nextCharOffset == chunk.optInt("next_char_offset")
                                                            ) { "This cloud chunk is larger than the local verifier's safe context. Use smaller chunks for hybrid verification." }
                                                            val cast = JSONArray().apply {
                                                                app.generatorRepository.getCastMembers(job.projectId).forEach { member ->
                                                                    put(JSONObject()
                                                                        .put("speaker_id", member.id)
                                                                        .put("canonical_name", member.displayName)
                                                                        .put("identity_kind", member.identityKind)
                                                                        .put("gender_presentation", member.genderPresentation)
                                                                        .put("aliases", runCatching { JSONArray(member.aliasesJson) }.getOrDefault(JSONArray()))
                                                                        .put("notes", member.notes)
                                                                        .put("voice_profile_id", member.voiceProfileId))
                                                                }
                                                            }
                                                            val localCast = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.boundedKnownCast(cast, excerpt.text)
                                                            val chapterTitle = app.generatorRepository.getChapter(result.chapterId)?.title ?: result.chapterId
                                                            val localRaw = app.generatorLocalAnalysisEngine.generate(
                                                                com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.systemPrompt(),
                                                                com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.userPrompt(
                                                                    result.chapterId, chapterTitle, excerpt.text, localCast,
                                                                ),
                                                            )
                                                            val knownIds = (0 until localCast.length()).mapNotNull { index ->
                                                                localCast.optJSONObject(index)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                                                            }.toSet()
                                                            val localResult = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.parseAndValidate(
                                                                localRaw, result.chapterId, excerpt.text, knownIds, chunk,
                                                            )
                                                            val cloudResult = JSONObject()
                                                                .put("chapter_id", result.chapterId)
                                                                .put("entities", JSONArray(result.entitiesJson))
                                                                .put("dialogue", JSONArray(result.dialogueJson))
                                                                .put("chunk", chunk)
                                                            val comparison = app.generatorRepository.saveProviderComparison(
                                                                job.projectId, result.chapterId, cloudResult.toString(), localResult.toString(),
                                                            )
                                                            message = "Saved cloud analysis and ran local verification. ${comparison.optInt("discrepancy_count")} total differences; ${comparison.optInt("unresolved_count")} need review."
                                                            com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-verify", "Compared cloud and local chapter results; chapter=${result.chapterId}; chunk=${result.chunkIndex}")
                                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                            throw cancelled
                                                        } catch (verificationFailure: Exception) {
                                                            message = "Cloud analysis was saved. Local verification could not complete: " + (verificationFailure.message ?: "unknown local verification error")
                                                            com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-verify-error", "Cloud result saved but local verification failed", verificationFailure)
                                                        } finally {
                                                            runCatching { app.generatorLocalAnalysisEngine.unload() }
                                                        }
                                                    }
                                                    localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                                    castByProject = castByProject + (job.projectId to app.generatorRepository.getCastMembers(job.projectId))
                                                    loadProjectChapterPage(job.projectId, chapterPageByProject[job.projectId] ?: 0)
                                                } catch (failure: Exception) {
                        com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not download chapter analysis."
                                                } finally {
                                                    loading = false
                                                }
                                            }
                                        },
                                    ) { Text("Save analysis to phone") }
                                }
                            }
                        }
                    }
                }
    
                if (loading) CircularProgressIndicator()
                message?.let { Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) }
                Text(
                    "Qwen voice design, speech generation, segment planning, and real word-timing alignment run on-device. Full-book M4B assembly runs on GitHub Actions using encrypted temporary release assets; the finished file is saved locally and can be copied to Downloads. Gemini chapter analysis needs the GEMINI_API_KEY repository secret. EPUB import streams books up to 512 MiB, with 8 MiB per text entry and up to 1 million paragraphs; reader pages are loaded on demand.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

    }
    if (aiModePicker) {
        val modes = listOf(
            "CLOUD_FIRST" to "Cloud first · cloud is primary; local verifies",
            "LOCAL_FIRST" to "Local first · local is primary; cloud only on permitted fallback",
            "HYBRID" to "Hybrid · require cloud and local verification",
            "LOCAL_ONLY" to "Local only · never upload book text",
            "CLOUD_ONLY" to "Cloud only",
        )
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { aiModePicker = false },
            title = { Text("Text-analysis mode") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    modes.forEach { (mode, label) ->
                        TextButton(onClick = {
                            scope.launch { app.appPreferences.update { it.copy(generatorAnalysisMode = mode) } }
                            aiModePicker = false
                        }) {
                            Text(if (generatorPreferences.generatorAnalysisMode == mode) "✓ $label" else label)
                        }
                    }
                    Text(
                        "These modes control chapter text analysis. Final M4B assembly still uploads encrypted generated audio to GitHub Actions for FFmpeg packaging; temporary release assets are removed after processing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { aiModePicker = false }) { Text("Close") } },
        )
    }
}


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
    require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(header, 8, 4, Charsets.US_ASCII) == "WAVE" &&
        String(header, 36, 4, Charsets.US_ASCII) == "data"
    ) { "Generated audio is not a supported PCM WAV." }
    val sampleRate = buffer.getInt(24)
    val channels = buffer.getShort(22).toInt()
    val bitsPerSample = buffer.getShort(34).toInt()
    val dataBytes = buffer.getInt(40).toLong() and 0xffffffffL
    require(sampleRate > 0 && channels == 1 && bitsPerSample == 16 && dataBytes > 0L) {
        "Generated WAV format is not supported for word alignment."
    }
    return dataBytes * 1_000L / (sampleRate.toLong() * channels * bitsPerSample / 8L)
}
