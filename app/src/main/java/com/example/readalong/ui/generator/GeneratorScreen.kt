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
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Local story analysis", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Character, dialogue, relationship, scene and performance analysis runs on this phone. The local model downloads and verifies automatically when you continue; book text is not sent to a cloud model.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Model: " + (if (localAnalysisModelReady) "downloaded and verified" else "will download automatically") +
                                " · runtime: " + (if (localAnalysisEngineReady) "ready" else "waiting for available memory or native runtime"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            localAnalysisMemoryMessage,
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
                                        Text("Original audiobook", style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "This is the source recording used to recover one narrator voice and find the exact continuation point. Audio stays on this phone.",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(enabled = !loading, onClick = {
                                                pendingDiarizationProjectId = project.id
                                                diarizationAudioLauncher.launch(arrayOf("audio/*"))
                                            }) { Text(if (diarizationAudioUriByProject[project.id].isNullOrBlank()) "Choose audiobook" else "Change audiobook") }
                                        }
                                        Text(
                                            "Transcription, narrator recovery, story analysis, generation and synchronization run automatically when you continue.",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        castByProject[project.id].orEmpty().forEach { castMember ->
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            "${if (castMember.castRole == "narrator") "Narrator" else "Character"}: ${castMember.displayName} · ${castMember.genderPresentation}",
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
                                    "ReadAlong recovers one narrator from the source audiobook automatically. Character and dialogue analysis remains separate from voice identity.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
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
