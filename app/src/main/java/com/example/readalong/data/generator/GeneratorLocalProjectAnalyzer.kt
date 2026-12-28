package com.example.readalong.data.generator

import org.json.JSONArray
import org.json.JSONObject

data class GeneratorLocalProjectAnalysisResult(
    val completedChapters: Int,
    val processedChunks: Int,
    val remainingChapters: Int,
    val unresolvedDialogueLines: Int = 0,
)

data class GeneratorLocalAnalysisProgress(
    val completedChapters: Int,
    val totalChapters: Int,
    val processedChunks: Int,
    val stage: String,
)

/**
 * Runs local chapter analysis across the complete EPUB automatically. Every 4k-character chunk
 * is validated and committed before continuing; the next invocation resumes from saved offsets.
 */
class GeneratorLocalProjectAnalyzer(
    private val repository: GeneratorRepository,
    private val chapterReader: GeneratorChapterReader,
    private val engine: GeneratorLocalAnalysisEngine,
    private val buildFingerprint: String,
    private val onProgress: suspend (String) -> Unit = {},
    private val onModelProgress: (GeneratorAnalysisModelProgress) -> Unit = {},
    private val onDetailedProgress: suspend (GeneratorLocalAnalysisProgress) -> Unit = {},
) {
    suspend fun analyzeAll(
        projectId: String,
        startChapterOrdinal: Int = 0,
        maxChapters: Int = Int.MAX_VALUE,
        onChapterComplete: (suspend (GeneratorChapterEntity) -> Unit)? = null,
    ): GeneratorLocalProjectAnalysisResult {
        require(projectId.isNotBlank()) { "Project id is required." }
        require(buildFingerprint.isNotBlank()) { "Local analysis build fingerprint is missing." }
        if (repository.getCastMembers(projectId).none { it.castRole == "narrator" }) {
            val narrator = repository.ensureProvisionalCastMember(
                projectId, "Narrator", "Narration voice for this audiobook.",
            )
            repository.updateCastIdentity(
                narrator.id, narrator.displayName, emptyList(), narrator.notes,
                narrator.identityLocked, "narrator",
            )
        }
        val bookChapterCount = repository.getChapterCount(projectId)
        require(bookChapterCount > 0) { "This project has no indexed EPUB chapters." }
        require(startChapterOrdinal in 0 until bookChapterCount && maxChapters > 0) {
            "The requested analysis batch is outside the indexed EPUB."
        }
        val endExclusive = minOf(bookChapterCount, startChapterOrdinal + maxChapters)
        val total = endExclusive - startChapterOrdinal
        var knownCast = JSONArray()
        var offset = startChapterOrdinal
        var completed = 0
        var chunks = 0
        var visited = 0
        engine.onModelProgress = onModelProgress
        onDetailedProgress(GeneratorLocalAnalysisProgress(0, total, 0, "Starting local story analysis"))
        try {
            engine.load().also { check(it) { "Local Qwen3 model could not be loaded." } }
            while (offset < endExclusive) {
                val page = repository.getChapterPage(projectId, offset, minOf(CHAPTER_PAGE_SIZE, endExclusive - offset))
                require(page.isNotEmpty()) { "Indexed chapter page ended unexpectedly." }
                for (listedChapter in page) {
                    var chapter = listedChapter
                    var analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (analysis?.optBoolean("complete") == true) {
                        completed++
                        onDetailedProgress(GeneratorLocalAnalysisProgress(completed, total, chunks, "Story analysis"))
                        if (onChapterComplete != null) {
                            engine.unload()
                            try {
                                onChapterComplete(chapter)
                            } finally {
                                check(engine.load()) { "Local analysis model could not be reloaded after chapter generation." }
                            }
                        }
                        continue
                    }
                    knownCast = buildKnownCast(projectId)
                    while (analysis?.optBoolean("complete") != true) {
                        val blockOffset = analysis?.optInt("next_block_offset") ?: 0
                        val charOffset = analysis?.optInt("next_char_offset") ?: 0
                        val chunkIndex = (analysis?.optInt("last_chunk_index", -1) ?: -1) + 1
                        val excerpt = chapterReader.readTextChunk(
                            projectId = projectId,
                            chapterId = chapter.id,
                            blockOffset = blockOffset,
                            charOffset = charOffset,
                            maxChars = MAX_CHARS_PER_CHUNK,
                        )
                        if (excerpt.text.isBlank()) {
                            require(
                                excerpt.endReached || excerpt.nextBlockOffset > blockOffset ||
                                    excerpt.nextCharOffset > charOffset,
                            ) { "Chapter ${chapter.title} has no readable text and did not advance its EPUB cursor." }
                            val emptyChunk = JSONObject()
                                .put("chunk_index", chunkIndex)
                                .put("block_offset", blockOffset)
                                .put("char_offset", charOffset)
                                .put("next_block_offset", excerpt.nextBlockOffset)
                                .put("next_char_offset", excerpt.nextCharOffset)
                                .put("end_reached", excerpt.endReached)
                            val emptyAnalysis = JSONObject()
                                .put("chapter_id", chapter.id)
                                .put("chunk", emptyChunk)
                                .put("entities", JSONArray())
                                .put("dialogue", JSONArray())
                                .put("unresolved_references", JSONArray())
                            repository.saveChapterAnalysis(
                                projectId, chapter.id,
                                GeneratorLocalAnalysisPrompts.attachProvenance(emptyAnalysis, buildFingerprint).toString(),
                            )
                            chunks++
                            chapter = repository.getChapter(chapter.id)
                                ?: error("Chapter disappeared while skipping an empty EPUB section.")
                            analysis = chapter.analysisJson?.let(::JSONObject)
                            continue
                        }
                        val boundedCast = GeneratorLocalAnalysisPrompts.boundedKnownCast(knownCast, excerpt.text)
                        val knownIds = (0 until boundedCast.length()).mapNotNull { index ->
                            boundedCast.optJSONObject(index)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                        }.toSet()
                        val chunk = JSONObject()
                            .put("chunk_index", chunkIndex)
                            .put("block_offset", blockOffset)
                            .put("char_offset", charOffset)
                            .put("next_block_offset", excerpt.nextBlockOffset)
                            .put("next_char_offset", excerpt.nextCharOffset)
                            .put("end_reached", excerpt.endReached)
                        onProgress("Analyzing ${chapter.title} · chunk ${chunkIndex + 1} · chapter ${visited + 1} of $total")
                        val userPrompt = GeneratorLocalAnalysisPrompts.userPrompt(
                            chapter.id, chapter.title, excerpt.text, boundedCast,
                        )
                        val raw = engine.generate(GeneratorLocalAnalysisPrompts.systemPrompt(), userPrompt)
                        val parsed = try {
                            GeneratorLocalAnalysisPrompts.parseAndValidate(
                                raw, chapter.id, excerpt.text, knownIds, chunk,
                            )
                        } catch (firstFailure: Exception) {
                            onProgress("Retrying structured local analysis for ${chapter.title} · chunk ${chunkIndex + 1}")
                            val retry = engine.generate(
                                GeneratorLocalAnalysisPrompts.systemPrompt(),
                                userPrompt + "\n\nReturn only one valid JSON object matching the required schema. Do not include markdown or commentary.",
                            )
                            try {
                                GeneratorLocalAnalysisPrompts.parseAndValidate(
                                    retry, chapter.id, excerpt.text, knownIds, chunk,
                                )
                            } catch (retryFailure: Exception) {
                                retryFailure.addSuppressed(firstFailure)
                                throw retryFailure
                            }
                        }
                        val validated = GeneratorLocalAnalysisPrompts.attachProvenance(parsed, buildFingerprint)
                        repository.saveChapterAnalysis(projectId, chapter.id, validated.toString())
                        chunks++
                        onDetailedProgress(GeneratorLocalAnalysisProgress(completed, total, chunks, "Analyzing ${chapter.title}"))
                        chapter = repository.getChapter(chapter.id) ?: error("Chapter disappeared during local analysis.")
                        analysis = chapter.analysisJson?.let(::JSONObject)
                    }
                    completed++
                    visited++
                    onDetailedProgress(GeneratorLocalAnalysisProgress(completed, total, chunks, "Story analysis"))
                    if (onChapterComplete != null) {
                        // Release the analysis model before local TTS and alignment to stay within
                        // phone memory limits, then reload it for the next chapter.
                        engine.unload()
                        try {
                            onChapterComplete(chapter)
                        } finally {
                            check(engine.load()) { "Local analysis model could not be reloaded after chapter generation." }
                        }
                    }
                    onProgress("Completed $completed of $total chapters · $chunks local analysis chunks")
                }
                offset += page.size
            }
            // Speaker attribution is optional metadata in the single-narrator workflow.
            // Do not spend extra full-book passes rechecking dialogue speakers.
            onProgress("Local analysis complete · $completed chapters · $chunks chunks · one narrator voice will read all passages.")
            return GeneratorLocalProjectAnalysisResult(
                completed, chunks, total - completed, 0,
            )
        } finally {
            engine.unload()
            engine.onModelProgress = null
        }
    }

    private suspend fun resolvePendingDialogue(projectId: String, total: Int): Int {
        var rechecked = 0
        repeat(SPEAKER_RESOLUTION_PASSES) {
            var offset = 0
            while (offset < total) {
                val page = repository.getChapterPage(projectId, offset, CHAPTER_PAGE_SIZE)
            require(page.isNotEmpty()) { "Indexed chapter page ended unexpectedly during speaker resolution." }
            for (listedChapter in page) {
                val chapter = listedChapter
                val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                val chunks = analysis.optJSONArray("chunks") ?: continue
                val hasUnresolvedInChapter = (0 until chunks.length()).any { chunkIndex ->
                    val dialogue = chunks.optJSONObject(chunkIndex)?.optJSONArray("dialogue") ?: return@any false
                    (0 until dialogue.length()).any { dialogueIndex ->
                        dialogue.optJSONObject(dialogueIndex)?.optString("resolved_speaker_id").isNullOrBlank()
                    }
                }
                if (!hasUnresolvedInChapter) continue
                val knownCast = buildKnownCast(projectId)
                for (chunkIndex in 0 until chunks.length()) {
                    val record = chunks.optJSONObject(chunkIndex) ?: continue
                    val chunk = record.optJSONObject("chunk") ?: continue
                    val dialogue = record.optJSONArray("dialogue") ?: continue
                    val hasUnresolved = (0 until dialogue.length()).any { index ->
                        dialogue.optJSONObject(index)?.optString("resolved_speaker_id").isNullOrBlank()
                    }
                    if (!hasUnresolved) continue
                    val excerpt = chapterReader.readTextChunk(
                        projectId = projectId,
                        chapterId = chapter.id,
                        blockOffset = chunk.optInt("block_offset", 0),
                        charOffset = chunk.optInt("char_offset", 0),
                        maxChars = MAX_CHARS_PER_CHUNK,
                    )
                    if (excerpt.text.isBlank()) continue
                    val boundedCast = GeneratorLocalAnalysisPrompts.boundedKnownCast(knownCast, excerpt.text)
                    val knownIds = (0 until boundedCast.length()).mapNotNull { index ->
                        boundedCast.optJSONObject(index)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                    }.toSet()
                    onProgress("Rechecking uncertain dialogue in ${chapter.title} · chunk ${chunk.optInt("chunk_index") + 1}")
                    val userPrompt = GeneratorLocalAnalysisPrompts.userPrompt(
                        chapter.id, chapter.title, excerpt.text, boundedCast,
                    )
                    val raw = engine.generate(GeneratorLocalAnalysisPrompts.systemPrompt(), userPrompt)
                    val parsed = try {
                        GeneratorLocalAnalysisPrompts.parseAndValidate(raw, chapter.id, excerpt.text, knownIds, chunk)
                    } catch (firstFailure: Exception) {
                        val retry = engine.generate(
                            GeneratorLocalAnalysisPrompts.systemPrompt(),
                            userPrompt + "\n\nResolve speakers only when the updated known-cast evidence is clear. Return valid JSON only.",
                        )
                        try {
                            GeneratorLocalAnalysisPrompts.parseAndValidate(retry, chapter.id, excerpt.text, knownIds, chunk)
                        } catch (retryFailure: Exception) {
                            retryFailure.addSuppressed(firstFailure)
                            continue
                        }
                    }
                    repository.saveChapterAnalysis(
                        projectId, chapter.id,
                        GeneratorLocalAnalysisPrompts.attachProvenance(parsed, buildFingerprint).toString(),
                    )
                    rechecked++
                }
            }
                offset += page.size
            }
        }
        return rechecked
    }

    private suspend fun countUnresolvedDialogue(projectId: String, total: Int): Int {
        var offset = 0
        var unresolved = 0
        while (offset < total) {
            val page = repository.getChapterPage(projectId, offset, CHAPTER_PAGE_SIZE)
            require(page.isNotEmpty()) { "Indexed chapter page ended unexpectedly while counting unresolved dialogue." }
            for (chapter in page) {
                val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                val chunks = analysis.optJSONArray("chunks")
                if (chunks != null) {
                    for (chunkIndex in 0 until chunks.length()) {
                        val dialogue = chunks.optJSONObject(chunkIndex)?.optJSONArray("dialogue") ?: continue
                        for (dialogueIndex in 0 until dialogue.length()) {
                            val item = dialogue.optJSONObject(dialogueIndex) ?: continue
                            if (item.optString("resolved_speaker_id").isBlank()) unresolved++
                        }
                    }
                } else {
                    val dialogue = analysis.optJSONArray("dialogue") ?: continue
                    for (dialogueIndex in 0 until dialogue.length()) {
                        val item = dialogue.optJSONObject(dialogueIndex) ?: continue
                        if (item.optString("resolved_speaker_id").isBlank()) unresolved++
                    }
                }
            }
            offset += page.size
        }
        return unresolved
    }

    private suspend fun buildKnownCast(projectId: String): JSONArray = JSONArray().apply {
        repository.getCastMembers(projectId).filter { it.castRole != "narrator" }.forEach { member ->
            put(JSONObject()
                .put("speaker_id", member.id)
                .put("canonical_name", member.displayName)
                .put("identity_kind", member.identityKind)
                .put("gender_presentation", member.genderPresentation)
                .put("aliases", runCatching { JSONArray(member.aliasesJson) }.getOrDefault(JSONArray()))
                .put("notes", member.notes.take(120))
                .put("voice_profile_id", member.voiceProfileId))
        }
    }

    companion object {
        const val MAX_CHARS_PER_CHUNK = 4_000
        private const val SPEAKER_RESOLUTION_PASSES = 2
        private const val CHAPTER_PAGE_SIZE = 10
    }
}
