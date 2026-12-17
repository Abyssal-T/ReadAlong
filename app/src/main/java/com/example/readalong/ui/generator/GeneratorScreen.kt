package com.example.readalong.ui.generator

import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

@Composable
fun GeneratorScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val books by app.bookRepository.observeBooks().collectAsStateWithLifecycle(emptyList())
    val projects by app.generatorRepository.observeProjects().collectAsStateWithLifecycle(emptyList())
    var editions by remember { mutableStateOf<List<ImportedEpubEntity>>(emptyList()) }
    var token by remember { mutableStateOf("") }
    var tokenSaved by remember { mutableStateOf(false) }
    var payloadKey by remember { mutableStateOf("") }
    var payloadKeySaved by remember { mutableStateOf(false) }
    var brokerEndpoint by remember { mutableStateOf("") }
    var brokerToken by remember { mutableStateOf("") }
    var brokerSaved by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var runs by remember { mutableStateOf<List<com.example.readalong.data.generator.GeneratorWorkflowRun>>(emptyList()) }
    var localJobs by remember { mutableStateOf<List<com.example.readalong.data.generator.GeneratorJobEntity>>(emptyList()) }
    var castByProject by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorCastEntity>>>(emptyMap()) }
    var qwenBaseReady by remember { mutableStateOf(false) }
    var qwenVoiceDesignReady by remember { mutableStateOf(false) }
    var qwenProgress by remember { mutableStateOf<String?>(null) }
    var voicePromptByCast by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var chaptersByProject by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorChapterEntity>>>(emptyMap()) }
    var segmentsByChapter by remember { mutableStateOf<Map<String, List<com.example.readalong.data.generator.GeneratorSegmentEntity>>>(emptyMap()) }

    LaunchedEffect(Unit) {
        qwenBaseReady = withContext(Dispatchers.IO) { app.generatorQwenSpeechGenerator.isBaseModelReady() }
        qwenVoiceDesignReady = withContext(Dispatchers.IO) { app.generatorQwenSpeechGenerator.isVoiceDesignModelReady() }
        editions = withContext(Dispatchers.IO) { app.database.importedEpubDao().all() }
        tokenSaved = app.generatorGitHubTokenVault.read() != null
        payloadKeySaved = app.generatorPayloadKeyVault.read() != null
        val broker = app.generatorTransferBrokerVault.read()
        brokerEndpoint = broker?.endpoint.orEmpty()
        brokerSaved = broker != null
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
        chaptersByProject = projects.associate { project ->
            project.id to runCatching { app.generatorRepository.getChapters(project.id) }.getOrDefault(emptyList())
        }
        segmentsByChapter = projects.flatMap { project ->
            runCatching { app.generatorRepository.getSegments(project.id) }.getOrDefault(emptyList())
        }.groupBy { it.chapterId }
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
                val chapters = com.example.readalong.data.generator.GeneratorEpubIndexer(
                    app.database,
                    app.generatorRepository,
                ).index(project.id, edition.bookId, edition.editionId)
                chaptersByProject = chaptersByProject + (project.id to chapters)
                message = "Project ready: ${project.title}. Indexed ${chapters.size} chapter sections in bounded pages. Your EPUB remains on this phone."
            } catch (failure: Exception) {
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
                "Projects, cast identities, voice profiles, checkpoints, and generated audio are stored locally. GitHub Actions will run the production jobs; its temporary workspace is not your permanent storage.",
                style = MaterialTheme.typography.bodyMedium,
            )

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("On-device Qwen speech", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Speech can run locally on this phone; no cloud GPU, Qwen API key, or paid inference account is required. Download the 0.6B Base model (~884 MB) for character speech and the 1.7B VoiceDesign model (~1.4 GB) to create original synthetic character voices. Both share the tokenizer.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("Base model: ${if (qwenBaseReady) "verified and ready" else "not downloaded"} · VoiceDesign: ${if (qwenVoiceDesignReady) "verified and ready" else "not downloaded"}", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = !loading && !qwenBaseReady, onClick = {
                            loading = true
                            qwenProgress = "Preparing Base model download…"
                            scope.launch {
                                try {
                                    app.generatorQwenSpeechGenerator.downloadBaseModel { progress ->
                                        scope.launch {
                                            val total = progress.totalBytes?.let { " / ${it / (1024 * 1024)} MB" }.orEmpty()
                                            qwenProgress = "${progress.fileName}: ${progress.downloadedBytes / (1024 * 1024)} MB$total"
                                        }
                                    }
                                    qwenBaseReady = app.generatorQwenSpeechGenerator.isBaseModelReady()
                                    message = "Qwen Base model downloaded and SHA-256 verified on this phone."
                                } catch (failure: Exception) {
                                    message = failure.message ?: "Could not download Qwen Base."
                                } finally {
                                    loading = false
                                    qwenProgress = null
                                }
                            }
                        }) { Text(if (qwenBaseReady) "Base ready" else "Download Base") }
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
                                    message = "Qwen VoiceDesign model downloaded and SHA-256 verified on this phone."
                                } catch (failure: Exception) {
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
                        "Model files stay in private phone storage. The first download is large; interrupted downloads resume, and each completed file is checksum-verified before use.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("GitHub connection", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (tokenSaved) "A token is encrypted on this device." else "Create a fine-grained GitHub token for this repository with Actions: write permission.",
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
                                        .onSuccess { token = ""; tokenSaved = true; message = "GitHub token saved encrypted on this device." }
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
                    Text("Encrypted job transfer", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = brokerEndpoint,
                onValueChange = { brokerEndpoint = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Transfer broker HTTPS endpoint") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = brokerToken,
                onValueChange = { brokerToken = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Transfer broker API token") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = brokerEndpoint.isNotBlank() && brokerToken.isNotBlank() && !loading,
                    onClick = {
                        scope.launch {
                            loading = true
                            try {
                                app.generatorTransferBrokerVault.save(brokerEndpoint, brokerToken)
                                brokerToken = ""
                                brokerSaved = true
                                message = "Transfer broker credentials saved in Android Keystore."
                            } catch (failure: Exception) {
                                message = failure.message ?: "Could not save transfer broker."
                            } finally { loading = false }
                        }
                    },
                ) { Text("Save broker") }
                OutlinedButton(
                    enabled = brokerSaved && !loading,
                    onClick = {
                        scope.launch {
                            app.generatorTransferBrokerVault.clear()
                            brokerEndpoint = ""
                            brokerToken = ""
                            brokerSaved = false
                            message = "Transfer broker credentials cleared."
                        }
                    },
                ) { Text("Clear") }
            }
            Text(
                "Deploy the Cloudflare Worker template in tools/audiobook_generator/transfer_broker. Use the same broker token as the Worker BROKER_API_TOKEN secret and the repository Actions secret GENERATOR_TRANSFER_BROKER_TOKEN. Enter the Worker HTTPS URL and token here. Payloads are encrypted before upload and expire after six hours.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                                            message = "Payload key saved encrypted and copied. Add the copied value to GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64."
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
                                        message = "Random AES-256 key saved and copied. Add the copied value to GitHub Actions secret GENERATOR_PAYLOAD_KEY_B64."
                                    } catch (failure: Exception) {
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
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Abyssal-T/ReadAlong/settings/secrets/actions")))
                    }) { Text("Open repository Actions secrets") }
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
                            castByProject[project.id].orEmpty().take(20).forEach { castMember ->
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        "Cast: ${castMember.displayName} · ${castMember.genderPresentation} · ${if (castMember.voiceProfileId == null) "voice pending" else "voice ready"}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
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
                                                    message = "Created and saved an original synthetic voice for ${castMember.displayName}."
                                                } catch (failure: Exception) {
                                                    message = failure.message ?: "Could not create the character voice."
                                                } finally {
                                                    loading = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text(if (castMember.voiceProfileId == null) "Create synthetic voice" else "Regenerate synthetic voice") }
                                }
                            }
                            if (castByProject[project.id].orEmpty().none { it.displayName.equals("Narrator", ignoreCase = true) }) {
                                OutlinedButton(enabled = !loading, onClick = {
                                    scope.launch {
                                        try {
                                            app.generatorRepository.ensureProvisionalCastMember(project.id, "Narrator", "Narration voice for the audiobook.")
                                            castByProject = castByProject + (project.id to app.generatorRepository.getCastMembers(project.id))
                                            message = "Added a narrator voice slot."
                                        } catch (failure: Exception) {
                                            message = failure.message ?: "Could not add narrator."
                                        }
                                    }
                                }) { Text("Add narrator") }
                            }
                            chaptersByProject[project.id].orEmpty().take(1).forEach { chapter ->
                                val chapterKey = chapter.id
                                val chapterComplete = runCatching { chapter.analysisJson?.let { JSONObject(it).optBoolean("complete") } == true }.getOrDefault(false)
                                val plannedSegments = segmentsByChapter[chapterKey].orEmpty()
                                Text("First chapter: ${chapter.title} · ${if (chapterComplete) "analysis complete" else "analysis pending"} · ${plannedSegments.size} speech segments", style = MaterialTheme.typography.bodySmall)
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
                                                    segmentsByChapter = segmentsByChapter + (chapter.id to app.generatorRepository.getChapterSegments(project.id, chapter.id))
                                                    message = "Planned ${result.createdOrReusedSegments} segments: ${result.narratorSegments} narrator and ${result.dialogueSegments} character dialogue."
                                                } catch (failure: Exception) {
                                                    message = failure.message ?: "Could not plan chapter speech."
                                                } finally { loading = false }
                                            }
                                        },
                                    ) { Text("Plan segments") }
                                    Button(
                                        enabled = qwenBaseReady && plannedSegments.isNotEmpty() && !loading,
                                        onClick = {
                                            loading = true
                                            qwenProgress = "Generating chapter speech…"
                                            scope.launch {
                                                try {
                                                    val count = app.generatorQwenSpeechGenerator.generateChapterSegments(project.id, chapter.id) { done, total, segmentId ->
                                                        scope.launch { qwenProgress = "Generated segment $done of $total · ${segmentId.take(16)}" }
                                                    }
                                                    segmentsByChapter = segmentsByChapter + (chapter.id to app.generatorRepository.getChapterSegments(project.id, chapter.id))
                                                    message = "Generated or verified $count chapter speech segments on this phone."
                                                } catch (failure: Exception) {
                                                    message = failure.message ?: "Could not generate chapter speech."
                                                } finally {
                                                    loading = false
                                                    qwenProgress = null
                                                }
                                            }
                                        },
                                    ) { Text("Generate speech") }
                                }
                            }
                            Button(
                                enabled = tokenSaved && payloadKeySaved && brokerSaved && !loading,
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
                                            val submitted = app.generatorJobSubmission.submit(job, payload)
                                            localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                            message = if (submitted.alreadySubmitted) {
                                                "This validation job was already submitted."
                                            } else {
                                                "Encrypted validation job uploaded and dispatched to GitHub Actions."
                                            }
                                        } catch (failure: Exception) {
                                            message = failure.message ?: "Could not submit the validation job."
                                        } finally { loading = false }
                                    }
                                },
                            ) { Text("Test encrypted GitHub job") }
                            Button(
                                enabled = tokenSaved && payloadKeySaved && brokerSaved && !loading,
                                onClick = {
                                    loading = true
                                    scope.launch {
                                        try {
                                            val chapter = app.generatorRepository.getChapters(project.id).firstOrNull()
                                                ?: error("No chapter sections were indexed for this project.")
                                            val currentChapter = app.generatorRepository.getChapter(chapter.id) ?: chapter
                                            val previousAnalysis = currentChapter.analysisJson?.let { JSONObject(it) }
                                            require(previousAnalysis?.optBoolean("complete") != true) {
                                                "The first chapter has already been fully analyzed."
                                            }
                                            val blockOffset = previousAnalysis?.optInt("next_block_offset") ?: 0
                                            val charOffset = previousAnalysis?.optInt("next_char_offset") ?: 0
                                            val chunkIndex = (previousAnalysis?.optInt("last_chunk_index", -1) ?: -1) + 1
                                            val textChunk = app.generatorChapterReader.readTextChunk(
                                                projectId = project.id,
                                                chapterId = chapter.id,
                                                blockOffset = blockOffset,
                                                charOffset = charOffset,
                                                maxChars = 60_000,
                                            )
                                            require(textChunk.text.isNotBlank()) { "The first chapter chunk contains no readable text." }
                                            val knownCast = JSONArray().apply {
                                                app.generatorRepository.getCastMembers(project.id).forEach { member ->
                                                    put(JSONObject()
                                                        .put("speaker_id", member.id)
                                                        .put("canonical_name", member.displayName)
                                                        .put("identity_kind", member.identityKind)
                                                        .put("gender_presentation", member.genderPresentation)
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
                                            app.generatorJobSubmission.submit(job, payload)
                                            localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                            message = "Submitted chapter chunk ${chunkIndex + 1} (${textChunk.text.length} characters) of ${chapter.title}. Remaining chapter text: ${!textChunk.endReached}."
                                        } catch (failure: Exception) {
                                            message = failure.message ?: "Could not submit chapter analysis."
                                        } finally { loading = false }
                                    }
                                },
                            ) { Text("Analyze / continue first chapter") }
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
                            if (job.operation == "analyze-chapter" && job.status == "succeeded") {
                                Button(
                                    enabled = !loading,
                                    onClick = {
                                        loading = true
                                        scope.launch {
                                            try {
                                                val result = app.generatorJobMonitor.downloadChapterAnalysis(job.id)
                                                message = "Saved chapter analysis on this phone: ${result.entityCount} entities and ${result.dialogueCount} dialogue entries."
                                                localJobs = projects.flatMap { app.generatorRepository.getJobs(it.id) }
                                                castByProject = castByProject + (job.projectId to app.generatorRepository.getCastMembers(job.projectId))
                                                chaptersByProject = chaptersByProject + (job.projectId to app.generatorRepository.getChapters(job.projectId))
                                            } catch (failure: Exception) {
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
                "Qwen voice design and Base speech synthesis now have an on-device CPU path. The production worker still needs segment planning, automated speech generation orchestration, word alignment, and M4B export integration. Gemini chapter analysis still needs the short-lived transfer broker and GEMINI_API_KEY secret. The legacy EPUB importer still has its 128 MiB archive and 48 MiB extracted-text limits.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
