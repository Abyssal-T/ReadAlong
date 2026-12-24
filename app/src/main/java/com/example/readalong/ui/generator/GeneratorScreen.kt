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
fun GeneratorScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val books by app.bookRepository.observeBooks().collectAsStateWithLifecycle(emptyList())
    val projects by app.generatorRepository.observeProjects().collectAsStateWithLifecycle(emptyList())
    val generatorPreferences by app.appPreferences.preferences.collectAsStateWithLifecycle(com.example.readalong.data.preferences.AppPreferences())
    val localAnalysisSelfTestPassed = generatorPreferences.generatorLocalAnalysisValidatedVersion == com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current()
    var aiModePicker by remember { mutableStateOf(false) }
    var editions by remember { mutableStateOf<List<ImportedEpubEntity>>(emptyList()) }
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
            localReady = localAnalysisEngineReady && localAnalysisSelfTestPassed,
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
        qwenVoiceDesignReady = withContext(Dispatchers.IO) { app.generatorQwenSpeechGenerator.isVoiceDesignModelReady() }
        localAnalysisModelReady = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.status().verified }
        val memoryStatus = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.memoryStatus() }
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
            runCatching {
                loadProjectChapterPage(project.id, chapterPageByProject[project.id] ?: 0)
            }.onFailure { failure ->
                com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-page-load-error", "Could not load the current chapter page.", failure)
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
                loadProjectChapterPage(project.id, 0)
                message = "Project ready: ${project.title}. Indexed $indexedCount chapter sections in bounded batches. Your EPUB remains on this phone."
            } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                message = failure.message ?: "Could not create the project."
            } finally {
                loading = false
            }
        }
    }

    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("Full-cast generator", style = MaterialTheme.typography.headlineSmall)
            }

            Text(
                "Your EPUB, audiobook, transcripts, cast, voice profiles, generated audio, synchronization, and finished exports stay on this phone. Local Qwen models handle analysis and speech generation without uploading book text. Gemini chapter analysis is optional; GitHub Actions is used only when you choose cloud analysis or request M4B assembly.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Project backup and transfer", style = MaterialTheme.typography.titleMedium)
                    Text("Export a portable ZIP containing the source EPUB, chapter analysis, cast and aliases, voice assets, generated segment audio, checkpoints, and M4B exports. Import verifies every file checksum and refuses to overwrite an existing project. Credentials and model weights are never included.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(enabled = !loading, onClick = { importProjectLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }) {
                        Text("Import project ZIP")
                    }
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Text-analysis provider", style = MaterialTheme.typography.titleMedium)
                    Text("Mode: " + generatorPreferences.generatorAnalysisMode.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Local inference is separate from Qwen speech. Download the Qwen3 0.6B Instruct Q4_K_M model, then run the on-device self-test before enabling local-only, local-first, or hybrid analysis.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Local model: " + (if (localAnalysisModelReady) "downloaded and SHA-256 verified" else "not downloaded") +
                            " · engine: " + (if (localAnalysisEngineReady) "ready" else "not ready") +
                            " · self-test: " + (if (localAnalysisSelfTestPassed) "passed for this app build" else "required") + " · 484 MB",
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
                                    app.appPreferences.update { it.copy(generatorLocalAnalysisValidatedVersion = "") }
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
                                        app.appPreferences.update { it.copy(generatorLocalAnalysisValidatedVersion = "") }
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
                                    app.appPreferences.update { it.copy(generatorLocalAnalysisValidatedVersion = "") }
                                    localAnalysisTestMessage = failure.message ?: "Local model self-test failed."
                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "local-analysis-self-test-error", "Local model failed on-device self-test", failure)
                                } finally {
                                    runCatching { app.generatorLocalAnalysisEngine.unload() }
                                    localAnalysisTestBusy = false
                                }
                            }
                        },
                    ) { Text(if (localAnalysisTestBusy) "Testing local model…" else "Test local model") }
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
                        "Speech can run locally on this phone; no cloud GPU, Qwen API key, or paid inference account is required. Download the 0.6B CustomVoice model (~860 MB) for character speech and the 1.7B VoiceDesign model (~1.4 GB) to create original synthetic character voices. Both share the tokenizer.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("Speech model: ${if (qwenSpeechReady) "verified and ready" else "not downloaded"} · VoiceDesign: ${if (qwenVoiceDesignReady) "verified and ready" else "not downloaded"}", style = MaterialTheme.typography.bodySmall)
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
                        Button(enabled = !loading && !qwenVoiceDesignReady, onClick = {
                            loading = true
                            qwenProgress = "Preparing VoiceDesign download…"
                            scope.launch {
                                try {
                                    app.generatorQwenSpeechGenerator.downloadVoiceDesignModel { progress ->
                                        scope.launch {
                                            val total = progress.totalBytes?.let { " / ${it / (1024 * 1024)} MB" }.orEmpty()
                                            qwenProgress = "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB$total"
                                        }
                                    }
                                    qwenVoiceDesignReady = app.generatorQwenSpeechGenerator.isVoiceDesignModelReady()
                                    com.example.readalong.data.diagnostics.DebugLog.record(app, "model", "Qwen VoiceDesign model download and checksum verification completed")
                                    message = "Qwen VoiceDesign model downloaded and SHA-256 verified on this phone."
                                } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                    message = failure.message ?: "Could not download Qwen VoiceDesign."
                                } finally {
                                    loading = false
                                    qwenProgress = null
                                }
                            }
                        }) { Text(if (qwenVoiceDesignReady) "VoiceDesign ready" else "Download VoiceDesign") }
                    }
                    qwenProgress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    Text(
                        "Model files stay in private phone storage. The first download is large; interrupted downloads resume and each file is checksum-verified. VoiceDesign needs roughly 4.5 GB of free RAM while loading; close background apps if it reports low memory.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("GitHub connection", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (tokenSaved) "A GitHub token is encrypted on this device." else "Create a fine-grained token for this repository with Actions: read/write and Contents: read/write permissions.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("GitHub token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = token.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    runCatching { app.generatorGitHubTokenVault.save(token.trim()) }
                                        .onSuccess {
                                            token = ""
                                            tokenSaved = true
                                            message = "GitHub token saved encrypted on this device."
                                            com.example.readalong.data.generator.GeneratorJobSyncScheduler.enqueueNow(app)
                                        }
                                        .onFailure { message = it.message ?: "Could not save the token." }
                                }
                            },
                        ) { Text("Save securely") }
                        TextButton(
                            enabled = tokenSaved,
                            onClick = {
                                scope.launch {
                                    app.generatorGitHubTokenVault.clear()
                                    tokenSaved = false
                                    runs = emptyList()
                                    message = "GitHub token cleared from this device."
                                }
                            },
                        ) { Text("Clear token") }
                    }
                    TextButton(
                        enabled = tokenSaved && !loading,
                        onClick = {
                            loading = true
                            scope.launch {
                                try {
                                    runs = app.generatorGitHubActions.recentRuns(10)
                                    projects.forEach { project -> app.generatorJobMonitor.sync(project.id) }
                                    localJobs = projects.flatMap { project -> app.generatorRepository.getJobs(project.id) }
                                    message = "GitHub connection and local job checkpoints refreshed."
                                } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                    message = failure.message ?: "GitHub connection failed."
                                } finally { loading = false }
                            }
                        },
                    ) { Text("Check workflow connection") }
                    if (runs.isNotEmpty()) {
                        Text("Recent workflow runs", style = MaterialTheme.typography.titleSmall)
                        runs.take(5).forEach { run ->
                            Text("${run.name} · ${run.status}${run.conclusion?.let { " · $it" } ?: ""}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }


            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Encrypted GitHub job transfer", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "No separate storage account is needed. The phone encrypts job data and audio archives with AES-256-GCM. Small job payloads use a temporary GitHub branch; large M4B audio archives use temporary encrypted GitHub Release assets. GitHub Actions removes the temporary branch, release, and tag after processing.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        if (payloadKeySaved) "An AES-256 payload key is encrypted on this device."
                        else "Generate a shared AES-256 key. The phone encrypts each job before upload; GitHub Actions decrypts it only after download.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = payloadKey,
                        onValueChange = { payloadKey = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Base64 AES-256 key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = payloadKey.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        val normalized = app.generatorPayloadKeyVault.normalizeBase64Key(payloadKey.trim())
                                        app.generatorPayloadKeyVault.save(normalized)
                                        normalized
                                    }.onSuccess { normalized ->
                                            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                                .setPrimaryClip(ClipData.newPlainText("ReadAlong payload key", normalized))
                                            payloadKey = ""
                                            payloadKeySaved = true
                                            message = "Payload key saved encrypted and copied. Add it to GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64."
                                        }
                                        .onFailure { message = it.message ?: "Could not save the payload key." }
                                }
                            },
                        ) { Text("Save key") }
                        Button(
                            onClick = {
                                scope.launch {
                                    val generated = app.generatorPayloadKeyVault.generateBase64Key()
                                    try {
                                        app.generatorPayloadKeyVault.save(generated)
                                        payloadKey = generated
                                        payloadKeySaved = true
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                            .setPrimaryClip(ClipData.newPlainText("ReadAlong payload key", generated))
                                        message = "Random AES-256 key saved and copied. Add it to GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64."
                                    } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                        message = failure.message ?: "Could not create the payload key."
                                    }
                                }
                            },
                        ) { Text("Generate & copy") }
                        TextButton(
                            enabled = payloadKeySaved,
                            onClick = {
                                scope.launch {
                                    app.generatorPayloadKeyVault.clear()
                                    payloadKeySaved = false
                                    payloadKey = ""
                                    message = "Payload encryption key cleared from this device."
                                }
                            },
                        ) { Text("Clear") }
                    }
                    Text(
                        "After generating, add the same copied value to this repository's Settings → Secrets and variables → Actions as GENERATOR_PAYLOAD_KEY_B64.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
                    }) { Text("Create GitHub fine-grained token") }
                    Text(
                        "For this repository, give the fine-grained token Actions: write and Contents: write. The token stays encrypted in Android Keystore; the AES key is stored separately as the repository secret.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Abyssal-T/ReadAlong/settings/secrets/actions")))
                    }) { Text("Open repository Actions secrets") }
                    Text(
                        "Chapter analysis uses Gemini. Creating an API key in Google AI Studio can be done in your phone browser; free-tier quotas apply. Add the key as GEMINI_API_KEY in the repository Actions secrets.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/api-keys")))
                    }) { Text("Get Gemini API key") }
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
                                        enabled = localAnalysisEngineReady && localAnalysisSelfTestPassed && !loading &&
                                            diarizationRunningProjectId == null && !diarizationAudioUriByProject[project.id].isNullOrBlank(),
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
                                                    message = "Source-audio preparation finished: ${result.detectedSpeakers} speakers, ${result.transcriptPassages} transcript passages, ${result.matchedCharacters} character matches, and ${result.recoveredVoices} recovered voices. ${result.unresolvedSpeakers} voices remain uncertain; ${result.failures.size} clone attempts failed."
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
                                    ) { Text("Prepare original audiobook voices automatically") }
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
                                                        "Install the offline speech-recognition model in Settings before transcribing the source audiobook."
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
                                            (sourceTranscriptCountByProject[project.id] ?: 0) > 0,
                                        onClick = {
                                            scope.launch {
                                                val state = app.generatorRepository.getDiarizationState(project.id)
                                                if (state == null) { message = "Choose the source audiobook first."; return@launch }
                                                diarizationRunningProjectId = project.id
                                                try {
                                                    val matcher = com.example.readalong.data.generator.GeneratorSourceCharacterMatcher(
                                                        repository = app.generatorRepository,
                                                        onProgress = { progress ->
                                                            diarizationProgressByProject = diarizationProgressByProject + (project.id to progress)
                                                        },
                                                    )
                                                    val result = matcher.match(project.id)
                                                    val checkpoint = org.json.JSONObject(state.checkpointJson ?: "{}")
                                                        .put("schema_version", 1)
                                                        .put("speaker_cast_map", matcher.checkpointMap(result))
                                                    app.generatorRepository.saveDiarizationState(
                                                        project.id, state.audioUri, state.durationMs, checkpoint.toString(), "completed",
                                                    )
                                                    message = "Matched ${result.matches.size} detected voices to EPUB characters from ${result.checkedDialogue} dialogue lines. ${result.unresolvedSpeakerIds.size} voices remain uncertain and will not be guessed."
                                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                                                    message = failure.message ?: "Automatic character matching failed."
                                                } finally {
                                                    diarizationRunningProjectId = null
                                                }
                                            }
                                        },
                                    ) { Text("Match detected voices to characters") }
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
                                                    message = "Recovered ${result.cloned} original character voices locally. ${result.skipped.size} were skipped because no clean, confidently matched sample was available. ${result.failures.size} cloning attempts failed."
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
                                    ) { Text("Recover original voices locally") }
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
                                    val defaultVoicePrompt = when (castMember.genderPresentation) {
                                        "feminine" -> "A natural adult feminine voice, expressive but restrained, clear diction, warm mid-range tone."
                                        "masculine" -> "A natural adult masculine voice, expressive but restrained, clear diction, warm mid-range tone."
                                        "androgynous" -> "A natural androgynous adult voice, expressive but restrained, clear diction, balanced mid-range tone."
                                        else -> "A natural adult neutral voice, expressive but restrained, clear diction, warm balanced tone."
                                    }
                                    OutlinedTextField(
                                        value = voicePromptByCast[castMember.id] ?: defaultVoicePrompt,
                                        onValueChange = { value -> voicePromptByCast = voicePromptByCast + (castMember.id to value) },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text("Voice design · ${castMember.displayName}") },
                                    )
                                    OutlinedButton(
                                        enabled = qwenVoiceDesignReady && !loading,
                                        onClick = {
                                            loading = true
                                            qwenProgress = "Designing voice for ${castMember.displayName}…"
                                            scope.launch {
                                                try {
                                                    val prompt = voicePromptByCast[castMember.id] ?: defaultVoicePrompt
                                                    app.generatorQwenSpeechGenerator.createDesignedVoice(
                                                        projectId = project.id,
                                                        castMemberId = castMember.id,
                                                        designPrompt = prompt,
                                                        onProgress = { progress ->
                                                            scope.launch { qwenProgress = "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB" }
                                                        },
                                                    )
                                                    castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                                    qwenSpeechReady = app.generatorQwenSpeechGenerator.isSpeechModelReady()
                                                    message = "Created an original synthetic voice and reusable Qwen prompt for ${castMember.displayName}."
                                                } catch (failure: Exception) {
                    com.example.readalong.data.diagnostics.DebugLog.record(app, "generator-error", failure.message ?: "Generator operation failed", failure)
                                                    message = failure.message ?: "Could not create the character voice."
                                                } finally {
                                                    loading = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text(if (castMember.voiceProfileId == null) "Create synthetic voice" else "Regenerate synthetic voice") }
                                    OutlinedTextField(
                                        value = cloneTranscriptByCast[castMember.id] ?: "",
                                        onValueChange = { value ->
                                            cloneTranscriptByCast = cloneTranscriptByCast + (castMember.id to value.take(500))
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text("Reference clip transcript · exact words spoken") },
                                        supportingText = { Text("For original-audiobook voice recovery: use a clean WAV clip with one speaker and enter its verbatim transcript (max 500 characters).") },
                                        minLines = 2,
                                    )
                                    OutlinedButton(
                                        enabled = qwenSpeechReady && !loading &&
                                            !cloneTranscriptByCast[castMember.id].isNullOrBlank() &&
                                            cloneTranscriptByCast[castMember.id].orEmpty().length <= 500,
                                        onClick = {
                                            pendingCloneCastMemberId = castMember.id
                                            pendingCloneProjectId = project.id
                                            cloneReferenceLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/wave", "application/octet-stream"))
                                        },
                                    ) { Text("Clone voice from reference WAV") }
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
                                "Create a synthetic voice for the narrator and each character first. If you create or change a voice after planning, plan again before generating.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                enabled = localAnalysisEngineReady && localAnalysisSelfTestPassed && !loading &&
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
                                enabled = localAnalysisEngineReady && localAnalysisSelfTestPassed &&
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
                                            } else {
                                                val analyzer = com.example.readalong.data.generator.GeneratorLocalProjectAnalyzer(
                                                    repository = app.generatorRepository,
                                                    chapterReader = app.generatorChapterReader,
                                                    engine = app.generatorLocalAnalysisEngine,
                                                    buildFingerprint = com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                                                    onProgress = { progress -> qwenProgress = progress },
                                                )
                                                analyzer.analyzeAll(project.id)
                                            }
                                            check(app.speechModel.available()) {
                                                "Install the offline speech-recognition model in Settings before generating and aligning the audiobook."
                                            }
                                            val cast = app.generatorRepository.getCastMembers(project.id)
                                            val castById = cast.associateBy { it.id }
                                            val usedCastIds = mutableSetOf<String>()
                                            val unresolvedDialogue = mutableListOf<String>()
                                            var analysisOffset = 0
                                            val analysisChapterCount = app.generatorRepository.getChapterCount(project.id)
                                            while (analysisOffset < analysisChapterCount) {
                                                val analysisPage = app.generatorRepository.getChapterPage(project.id, analysisOffset, 10)
                                                require(analysisPage.isNotEmpty()) { "Chapter list ended unexpectedly while collecting the speaking cast." }
                                                for (chapter in analysisPage) {
                                                    val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                                                    val chunks = analysis.optJSONArray("chunks")
                                                    val dialogueArrays = if (chunks != null) {
                                                        (0 until chunks.length()).mapNotNull { chunks.optJSONObject(it)?.optJSONArray("dialogue") }
                                                    } else {
                                                        listOfNotNull(analysis.optJSONArray("dialogue"))
                                                    }
                                                    for (dialogue in dialogueArrays) {
                                                        for (dialogueIndex in 0 until dialogue.length()) {
                                                            val entry = dialogue.optJSONObject(dialogueIndex) ?: continue
                                                            val speakerId = entry.optString("resolved_speaker_id")
                                                                .ifBlank { entry.optString("matched_speaker_id") }
                                                            val member = castById[speakerId]
                                                            val confidence = entry.optDouble("confidence", 0.0)
                                                            val reviewed = entry.optBoolean("manual_reviewed")
                                                            val narratorFallback = entry.optString("speaker_resolution") == "narrator_fallback" &&
                                                                member?.castRole == "narrator"
                                                            val accepted = member != null && (
                                                                (member.castRole != "narrator" && (confidence >= 0.75 || reviewed)) ||
                                                                    narratorFallback
                                                                )
                                                            if (accepted) {
                                                                usedCastIds += speakerId
                                                            } else {
                                                                val quote = entry.optString("quote").take(110)
                                                                unresolvedDialogue += "${chapter.title}: ${quote.ifBlank { "Unattributed dialogue" }}"
                                                            }
                                                        }
                                                    }
                                                }
                                                analysisOffset += analysisPage.size
                                            }
                                            check(unresolvedDialogue.isEmpty()) {
                                                "${unresolvedDialogue.size} dialogue passage(s) still need a reliable character assignment. No voice generation was started, and they were not assigned to the narrator. First examples: ${unresolvedDialogue.take(3).joinToString(" | ")}"
                                            }
                                            val narrator = cast.firstOrNull { it.castRole == "narrator" }
                                                ?: error("The project has no narrator voice role. Re-run local analysis to initialize it.")
                                            val activeCast = cast.filter { it.castRole == "narrator" || it.id in usedCastIds }
                                            val voiceRequests = activeCast.mapNotNull { member ->
                                                val existing = member.voiceProfileId?.let { app.generatorRepository.getVoiceProfile(it) }
                                                val ready = existing?.let {
                                                    val path = it.reusablePromptPath
                                                    val sha = it.reusablePromptSha256
                                                    it.status == "ready" && !path.isNullOrBlank() &&
                                                        !sha.isNullOrBlank() && app.generatorVoiceAssetStore.verify(path, sha)
                                                } == true
                                                if (ready) null else {
                                                    val voiceType = when (member.genderPresentation) {
                                                        "feminine" -> "adult feminine"
                                                        "masculine" -> "adult masculine"
                                                        "androgynous" -> "adult androgynous"
                                                        else -> "adult neutral"
                                                    }
                                                    val evidence = listOf(member.notes, member.analysisEvidence)
                                                        .filter { it.isNotBlank() }.joinToString(". ").take(900)
                                                    val prompt = (if (member.castRole == "narrator") {
                                                        "A clear, expressive audiobook narrator with a natural $voiceType voice, consistent pacing, precise diction, and warm sustained delivery. $evidence"
                                                    } else {
                                                        "A distinct, natural $voiceType character voice for ${member.displayName}. Keep it expressive, emotionally nuanced, and consistent. Use only these textual voice cues: $evidence"
                                                    }).take(2_000)
                                                    com.example.readalong.data.generator.QwenDesignedVoiceRequest(member.id, prompt)
                                                }
                                            }
                                            if (voiceRequests.isNotEmpty()) {
                                                qwenProgress = "Creating ${voiceRequests.size} remaining local cast voices…"
                                                val voiceResult = app.generatorQwenSpeechGenerator.createDesignedVoices(
                                                    projectId = project.id,
                                                    requests = voiceRequests,
                                                    onProgress = { done, total, castId ->
                                                        scope.launch { qwenProgress = "Designed voice ${done + 1} of $total · ${castId.take(14)}" }
                                                    },
                                                    onModelProgress = { progress ->
                                                        scope.launch {
                                                            val total = progress.totalBytes?.takeIf { it > 0L }
                                                            qwenProgress = if (total == null) "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB"
                                                            else "${progress.fileName}: ${(progress.downloadedBytes * 100 / total).coerceIn(0, 100)}%"
                                                        }
                                                    },
                                                )
                                                check(voiceResult.failures.isEmpty()) {
                                                    "Some local character voices could not be prepared: ${voiceResult.failures.take(3).joinToString("; ")}"
                                                }
                                            }

                                            castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                            qwenProgress = "Planning all analyzed chapters…"
                                            var plannedChapters = 0
                                            var plannedSegments = 0
                                            com.example.readalong.data.generator.GeneratorChapterSegmentPlanner(
                                                app.generatorRepository, app.generatorChapterReader,
                                            ).planProjectEach(project.id) { result ->
                                                plannedChapters++
                                                plannedSegments += result.createdOrReusedSegments
                                                qwenProgress = "Planned $plannedSegments speech segments across $plannedChapters chapters"
                                            }
                                            speechGenerationPaused = false
                                            speechGenerationRunning = true
                                            val generated = try {
                                                app.generatorQwenSpeechGenerator.generateProjectSegments(project.id) { done, total, segmentId ->
                                                    scope.launch { qwenProgress = "Generated speech $done of $total · ${segmentId.take(14)}" }
                                                }
                                            } finally {
                                                speechGenerationRunning = false
                                            }
                                            val alignment = app.generatorSegmentAligner.alignProject(
                                                project.id, ::wavDurationMs,
                                            ) { checked, total, segmentId ->
                                                qwenProgress = "Aligned word timings $checked of $total · ${segmentId.take(14)}"
                                            }
                                            val aligned = alignment.aligned + alignment.alreadyAligned
                                            check(alignment.failed == 0) {
                                                val details = alignment.failures.take(3).joinToString("; ")
                                                "${alignment.failed} generated segments could not be aligned. Their audio is preserved; retry alignment before export. " +
                                                    details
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
                            ) { Text("Generate complete audiobook automatically") }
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
                                if (pendingLocalChunks > 0 && localVerificationMode && localAnalysisEngineReady && localAnalysisSelfTestPassed) {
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
                                                    localReady = localAnalysisEngineReady && localAnalysisSelfTestPassed,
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
                                                val shouldVerifyLocally = localAnalysisEngineReady && localAnalysisSelfTestPassed &&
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
