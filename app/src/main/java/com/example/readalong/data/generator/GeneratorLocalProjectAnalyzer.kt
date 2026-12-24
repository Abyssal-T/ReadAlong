package com.example.readalong.data.generator

import org.json.JSONArray
import org.json.JSONObject

data class GeneratorLocalProjectAnalysisResult(
    val completedChapters: Int,
    val processedChunks: Int,
    val remainingChapters: Int,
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
) {
    suspend fun analyzeAll(projectId: String): GeneratorLocalProjectAnalysisResult {
        require(buildFingerprint.isNotBlank()) { "Local analysis build fingerprint is missing." }
        val total = repository.getChapterCount(projectId)
        require(total > 0) { "This project has no indexed EPUB chapters." }
        var knownCast = buildKnownCast(projectId)
        var offset = 0
        var completed = 0
        var chunks = 0
        var visited = 0
        try {
            engine.load().also { check(it) { "Local Qwen3 model could not be loaded." } }
            while (offset < total) {
                val page = repository.getChapterPage(projectId, offset, CHAPTER_PAGE_SIZE)
                require(page.isNotEmpty()) { "Indexed chapter page ended unexpectedly." }
                for (listedChapter in page) {
                    var chapter = repository.getChapter(listedChapter.id) ?: continue
                    var analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() }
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
                        require(excerpt.text.isNotBlank()) {
                            "Chapter ${chapter.title} has no readable text at its saved continuation point."
                        }
                        knownCast = buildKnownCast(projectId)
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
                        chapter = repository.getChapter(chapter.id) ?: error("Chapter disappeared during local analysis.")
                        analysis = chapter.analysisJson?.let(::JSONObject)
                    }
                    completed++
                    visited++
                    onProgress("Completed $completed of $total chapters · $chunks local analysis chunks")
                }
                offset += page.size
            }
            return GeneratorLocalProjectAnalysisResult(completed, chunks, total - completed)
        } finally {
            engine.unload()
        }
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
        private const val CHAPTER_PAGE_SIZE = 10
    }
}
