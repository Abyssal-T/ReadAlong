package com.example.readalong.ui.generator

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.generator.GeneratorChapterEntity
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private data class AnalysisProjectChapters(
    val project: com.example.readalong.data.generator.GeneratorProjectEntity,
    val chapters: List<GeneratorChapterEntity>,
    val totalCount: Int,
)

@Composable
fun GeneratorAnalysisScreen(app: ReadAlongApplication, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val projects by app.generatorRepository.observeProjects().collectAsStateWithLifecycle(emptyList())
    val preferences by app.appPreferences.preferences.collectAsStateWithLifecycle(com.example.readalong.data.preferences.AppPreferences())
    val validated = preferences.generatorLocalAnalysisValidatedVersion ==
        com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current()
    var projectChapters by remember { mutableStateOf<List<AnalysisProjectChapters>>(emptyList()) }
    var selectedProjectId by remember { mutableStateOf<String?>(null) }
    var selectedChapterId by remember { mutableStateOf<String?>(null) }
    var chapterPage by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var testSummary by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(projects.map { it.id }) {
        projectChapters = projects.map { project ->
            val count = app.generatorRepository.getChapterCount(project.id)
            val chapters = if (count == 0) emptyList() else app.generatorRepository.getChapterPage(project.id, 0, 100)
            AnalysisProjectChapters(project, chapters, count)
        }
        if (selectedProjectId !in projectChapters.map { it.project.id }) {
            selectedProjectId = projectChapters.firstOrNull()?.project?.id
            selectedChapterId = null
        }
    }
    LaunchedEffect(selectedProjectId, chapterPage) {
        val project = projects.firstOrNull { it.id == selectedProjectId } ?: return@LaunchedEffect
        val count = app.generatorRepository.getChapterCount(project.id)
        val lastPage = if (count == 0) 0 else (count - 1) / 100
        val page = chapterPage.coerceIn(0, lastPage)
        if (page != chapterPage) chapterPage = page
        val pageRows = if (count == 0) emptyList() else app.generatorRepository.getChapterPage(project.id, page * 100, 100)
        projectChapters = projectChapters.map { entry ->
            if (entry.project.id == project.id) entry.copy(chapters = pageRows, totalCount = count) else entry
        }
        if (selectedChapterId !in pageRows.map { it.id }) selectedChapterId = pageRows.firstOrNull()?.id
    }
    val selectedProject = projectChapters.firstOrNull { it.project.id == selectedProjectId }
    val chapters = selectedProject?.chapters.orEmpty()
    val selectedChapter = chapters.firstOrNull { it.id == selectedChapterId }
    val completeCount = chapters.count { chapter ->
        runCatching { chapter.analysisJson?.let { JSONObject(it).optBoolean("complete") } == true }.getOrDefault(false)
    }

    suspend fun analyzeSelected(testOnly: Boolean) {
        val project = selectedProject?.project ?: error("Create or resume an audiobook project first.")
        val chapter = selectedChapter ?: error("Select a chapter first.")
        check(app.generatorLocalAnalysisEngine.isAvailable()) { "The local Qwen analysis engine is not ready." }
        check(validated) { "Run the local model self-test in Generator setup before analyzing chapters." }
        busy = true
        status = if (testOnly) "Testing selected chapter…" else "Analyzing selected chapter…"
        testSummary = null
        try {
            val knownCast = app.generatorRepository.getCastMembers(project.id)
            val cast = JSONArray().apply {
                knownCast.forEach { member ->
                    put(JSONObject()
                        .put("speaker_id", member.id)
                        .put("canonical_name", member.displayName)
                        .put("identity_kind", member.identityKind)
                        .put("gender_presentation", member.genderPresentation)
                        .put("aliases", JSONArray(member.aliasesJson))
                        .put("notes", member.notes.take(120))
                        .put("voice_profile_id", member.voiceProfileId ?: ""))
                }
            }
            val previous = chapter.analysisJson?.let { JSONObject(it) }
            val restartCompleted = previous?.optBoolean("complete") == true
            var blockOffset = if (testOnly || restartCompleted) 0 else previous?.optInt("next_block_offset", 0) ?: 0
            var charOffset = if (testOnly || restartCompleted) 0 else previous?.optInt("next_char_offset", 0) ?: 0
            var chunkIndex = if (testOnly || restartCompleted) 0 else (previous?.optInt("last_chunk_index", -1) ?: -1) + 1
            var entityCount = 0
            var dialogueCount = 0
            var checkedCharacters = 0
            var chunksProcessed = 0
            var reachedEnd = false
            do {
                require(chunksProcessed < 1_000) { "Chapter exceeds the supported analysis chunk count." }
                val sourceChunk = app.generatorChapterReader.readTextChunk(
                    project.id, chapter.id, blockOffset, charOffset, 4_000, 200,
                )
                require(sourceChunk.text.isNotBlank()) { "The selected chapter has no readable text at its current checkpoint." }
                val cursor = JSONObject()
                    .put("chunk_index", chunkIndex)
                    .put("block_offset", blockOffset)
                    .put("char_offset", charOffset)
                    .put("next_block_offset", sourceChunk.nextBlockOffset)
                    .put("next_char_offset", sourceChunk.nextCharOffset)
                    .put("end_reached", sourceChunk.endReached)
                val localCast = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.boundedKnownCast(cast, sourceChunk.text)
                val raw = app.generatorLocalAnalysisEngine.generate(
                    com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.systemPrompt(),
                    com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.userPrompt(chapter.id, chapter.title, sourceChunk.text, localCast),
                )
                val localSpeakerIds = (0 until localCast.length()).mapNotNull { index ->
                    localCast.optJSONObject(index)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                }.toSet()
                val parsed = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.parseAndValidate(
                    raw, chapter.id, sourceChunk.text, localSpeakerIds, cursor,
                )
                val result = com.example.readalong.data.generator.GeneratorLocalAnalysisPrompts.attachProvenance(
                    parsed, com.example.readalong.data.generator.GeneratorLocalAnalysisBuildFingerprint.current(),
                )
                entityCount += result.optJSONArray("entities")?.length() ?: 0
                dialogueCount += result.optJSONArray("dialogue")?.length() ?: 0
                checkedCharacters += sourceChunk.text.length
                if (!testOnly) app.generatorRepository.saveChapterAnalysis(project.id, chapter.id, result.toString())
                blockOffset = sourceChunk.nextBlockOffset
                charOffset = sourceChunk.nextCharOffset
                reachedEnd = sourceChunk.endReached
                chunkIndex++
                chunksProcessed++
                if (testOnly) break
                status = "Analyzed chunk $chunksProcessed of ${chapter.title}…"
            } while (!reachedEnd)
            if (testOnly) {
                testSummary = "Test passed · $entityCount character mentions · $dialogueCount dialogue lines · $checkedCharacters source characters checked. Nothing was saved."
                status = "Selected-chapter test completed."
            } else {
                val refreshed = app.generatorRepository.getChapterPage(project.id, chapter.ordinal, 1).firstOrNull()
                projectChapters = projectChapters.map { entry ->
                    if (entry.project.id == project.id) entry.copy(chapters = entry.chapters.map {
                        if (it.id == chapter.id) refreshed ?: it else it
                    }) else entry
                }
                status = if (reachedEnd) "Finished analyzing ${chapter.title}: $entityCount character mentions and $dialogueCount dialogue lines across $chunksProcessed chunk(s)."
                    else "Saved a resumable analysis checkpoint for ${chapter.title}."
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            status = failure.message ?: "Chapter analysis failed."
        } finally {
            runCatching { app.generatorLocalAnalysisEngine.unload() }
            busy = false
        }
    }

    Scaffold { insets ->
        Column(Modifier.fillMaxSize().padding(insets).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("Chapter analysis", style = MaterialTheme.typography.headlineSmall)
            }
            Text("Choose a project and chapter. Test selected chapter runs the real local analysis and validation pipeline without saving its result. Analyze selected chapter saves the verified result to the project.", style = MaterialTheme.typography.bodySmall)
            if (!validated) Text("Local analysis is locked until the model self-test passes in Generator setup.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            if (projectChapters.isEmpty()) {
                Text("No audiobook projects yet. Create or resume a project from an imported EPUB in Full-cast generator.")
            } else {
                projectChapters.forEach { entry ->
                    Card(Modifier.fillMaxWidth().clickable {
                        selectedProjectId = entry.project.id
                        chapterPage = 0
                        selectedChapterId = entry.chapters.firstOrNull()?.id
                    }) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(entry.project.title, style = MaterialTheme.typography.titleMedium)
                            Text("${entry.chapters.count { it.analysisJson != null }} / ${entry.chapters.size} loaded chapters have analysis saved", style = MaterialTheme.typography.bodySmall)
                            if (selectedProjectId == entry.project.id) Text("Selected project", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text("Chapters · $completeCount analyzed on this page · ${selectedProject?.totalCount ?: 0} total", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = chapterPage > 0 && !busy, onClick = { chapterPage-- }) { Text("Previous 100") }
                    Text("Page ${chapterPage + 1} / ${(((selectedProject?.totalCount ?: 0) + 99) / 100).coerceAtLeast(1)}", style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = (chapterPage + 1) * 100 < (selectedProject?.totalCount ?: 0) && !busy, onClick = { chapterPage++ }) { Text("Next 100") }
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(chapters, key = { it.id }) { chapter ->
                        val chosen = chapter.id == selectedChapterId
                        Card(Modifier.fillMaxWidth().clickable { selectedChapterId = chapter.id }) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text("${chapter.ordinal + 1}. ${chapter.title}", style = MaterialTheme.typography.bodyMedium)
                                    Text(if (chapter.analysisJson != null) "Analysis saved" else chapter.status, style = MaterialTheme.typography.bodySmall)
                                }
                                Text(if (chosen) "Selected" else "Select", color = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && selectedChapter != null && validated, onClick = { scope.launch { analyzeSelected(true) } }) { Text("Test selected chapter") }
                    Button(enabled = !busy && selectedChapter != null && validated, onClick = { scope.launch { analyzeSelected(false) } }) { Text("Analyze & save") }
                }
            }
            if (busy) CircularProgressIndicator()
            testSummary?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
