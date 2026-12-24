package com.example.readalong.data.generator

import android.os.Build
import com.example.readalong.BuildConfig
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.diagnostics.DebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

object GeneratorLocalAnalysisBuildFingerprint {
    fun current(): String = listOf(
        BuildConfig.VERSION_NAME,
        BuildConfig.VERSION_CODE.toString(),
        Build.DEVICE.orEmpty(),
        Build.HARDWARE.orEmpty(),
        Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
        Build.VERSION.SDK_INT.toString(),
        GeneratorAnalysisModelStore.MODEL_SHA256,
        GeneratorLocalAnalysisEngine.RUNTIME_COMMIT,
    ).joinToString(":")
}

data class GeneratorLocalVerificationResult(
    val verifiedChunks: Int,
    val pendingChunks: Int,
    val skippedChunks: Int,
    val discrepancyCount: Int,
    val unresolvedCount: Int,
    val message: String,
)

/** Runs local verification against persisted cloud chunks, including results recovered after process death. */
class GeneratorLocalAnalysisVerifier(private val app: ReadAlongApplication) {
    suspend fun verifyPending(
        projectId: String,
        chapterId: String? = null,
        maxChunks: Int = 1,
    ): GeneratorLocalVerificationResult {
        require(maxChunks in 1..8) { "Local verification batch size must be between 1 and 8." }
        val preferences = app.appPreferences.preferences.first()
        val mode = runCatching { GeneratorAnalysisMode.valueOf(preferences.generatorAnalysisMode) }
            .getOrDefault(GeneratorAnalysisMode.CLOUD_FIRST)
        if (mode !in setOf(GeneratorAnalysisMode.CLOUD_FIRST, GeneratorAnalysisMode.HYBRID)) {
            return GeneratorLocalVerificationResult(0, 0, 0, 0, 0, "Local verification is not enabled in the selected provider mode.")
        }
        val appBuild = GeneratorLocalAnalysisBuildFingerprint.current()
        if (preferences.generatorLocalAnalysisValidatedVersion != appBuild) {
            return GeneratorLocalVerificationResult(0, 0, 0, 0, 0, "Run the local model self-test before local verification.")
        }
        val modelVerified = withContext(Dispatchers.IO) { app.generatorAnalysisModelStore.status().verified }
        if (!modelVerified || !app.generatorLocalAnalysisEngine.isAvailable()) {
            return GeneratorLocalVerificationResult(0, 0, 0, 0, 0, "The local analysis model or required memory is not ready.")
        }

        val singleChapter = chapterId?.let { app.generatorRepository.getChapter(it) }
        if (singleChapter != null) require(singleChapter.projectId == projectId) {
            "Verification chapter does not belong to this project."
        }
        val chapterCount = if (chapterId == null) app.generatorRepository.getChapterCount(projectId)
            else if (singleChapter == null) 0 else 1
        var chapterOffset = 0
        var verified = 0
        var pendingTotal = 0
        var skipped = 0
        val comparisonCountsByChapter = linkedMapOf<String, Pair<Int, Int>>()
        var lastMessage = "No cloud chunks are waiting for local verification."

        try {
            while (chapterOffset < chapterCount) {
                val chapters = if (chapterId == null) {
                    app.generatorRepository.getChapterPage(projectId, chapterOffset)
                } else {
                    listOfNotNull(singleChapter)
                }
                require(chapters.isNotEmpty()) { "Chapter paging ended unexpectedly during local verification." }
                for (chapter in chapters) {
                val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                val chunks = analysis.optJSONArray("chunks") ?: continue
                val comparison = analysis.optJSONObject("provider_comparison")
                val compared = linkedSetOf<Int>()
                val comparedArray = comparison?.optJSONArray("compared_chunk_indices") ?: JSONArray()
                for (index in 0 until comparedArray.length()) {
                    comparedArray.optInt(index, -1).takeIf { it >= 0 }?.let(compared::add)
                }
                if (comparedArray.length() == 0) {
                    val legacyComparedCount = comparison?.optInt("chunks_compared", 0) ?: 0
                    for (index in 0 until minOf(legacyComparedCount, chunks.length())) {
                        chunks.optJSONObject(index)?.optJSONObject("chunk")?.optInt("chunk_index", -1)
                            ?.takeIf { it >= 0 }?.let(compared::add)
                    }
                }
                val discrepancies = comparison?.optJSONArray("discrepancies") ?: JSONArray()
                for (index in 0 until discrepancies.length()) {
                    discrepancies.optJSONObject(index)?.optInt("chunk_index", -1)?.takeIf { it >= 0 }?.let(compared::add)
                }
                val unverifiable = comparison?.optJSONArray("unverifiable_chunks") ?: JSONArray()
                val currentBuild = GeneratorLocalAnalysisBuildFingerprint.current()
                val currentUnverifiable = linkedSetOf<Int>()
                for (index in 0 until unverifiable.length()) {
                    val entry = unverifiable.optJSONObject(index) ?: continue
                    if (entry.optString("app_build") == currentBuild) {
                        entry.optInt("chunk_index", -1).takeIf { it >= 0 }?.let {
                            compared.add(it)
                            currentUnverifiable.add(it)
                        }
                    }
                }
                val storedProviderResults = comparison?.optJSONObject("provider_results_by_chunk")
                compared.toList().forEach { chunkIndex ->
                    if (chunkIndex in currentUnverifiable) return@forEach
                    val localBuild = storedProviderResults
                        ?.optJSONObject(chunkIndex.toString())
                        ?.optJSONObject("local")
                        ?.optJSONObject("provenance")
                        ?.optString("app_build")
                    if (localBuild != currentBuild) compared.remove(chunkIndex)
                }
                val candidates = (0 until chunks.length()).mapNotNull { chunks.optJSONObject(it) }
                    .filter { record ->
                        record.optString("provider", "cloud") == "cloud" &&
                            (record.optJSONObject("chunk")?.optInt("chunk_index", -1) ?: -1) !in compared
                    }
                pendingTotal += candidates.size
                for (record in candidates) {
                    if (verified >= maxChunks) break
                    val chunk = record.optJSONObject("chunk") ?: continue
                    val index = chunk.optInt("chunk_index", -1)
                    if (index < 0) continue
                    val excerpt = app.generatorChapterReader.readTextChunk(
                        projectId = projectId,
                        chapterId = chapter.id,
                        blockOffset = chunk.optInt("block_offset"),
                        charOffset = chunk.optInt("char_offset"),
                        maxChars = LOCAL_CHUNK_LIMIT,
                    )
                    if (excerpt.nextBlockOffset != chunk.optInt("next_block_offset") ||
                        excerpt.nextCharOffset != chunk.optInt("next_char_offset")
                    ) {
                        skipped++
                        lastMessage = "A cloud chunk is larger than the local model's safe context. It was marked unverifiable to avoid repeating the same failed check."
                        app.generatorRepository.markChunkUnverifiable(
                            projectId,
                            chapter.id,
                            index,
                            "Stored cloud chunk exceeds the local model's $LOCAL_CHUNK_LIMIT-character context limit.",
                        )
                        DebugLog.record(app, "local-analysis-skip", "Marked oversized cloud chunk unverifiable; chapter=${chapter.id}; chunk=${index}")
                        continue
                    }
                    require(excerpt.text.isNotBlank()) { "The stored cloud chunk has no matching local source text." }
                    val knownCast = JSONArray().apply {
                        app.generatorRepository.getCastMembers(projectId).take(50).forEach { member ->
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
                    val boundedCast = GeneratorLocalAnalysisPrompts.boundedKnownCast(knownCast, excerpt.text)
                    val localRaw = app.generatorLocalAnalysisEngine.generate(
                        GeneratorLocalAnalysisPrompts.systemPrompt(),
                        GeneratorLocalAnalysisPrompts.userPrompt(
                            chapter.id,
                            chapter.title,
                            excerpt.text,
                            boundedCast,
                        ),
                    )
                    val knownIds = (0 until boundedCast.length()).mapNotNull { castIndex ->
                        boundedCast.optJSONObject(castIndex)?.optString("speaker_id")?.takeIf { it.isNotBlank() }
                    }.toSet()
                    val localResult = GeneratorLocalAnalysisPrompts.attachProvenance(
                        GeneratorLocalAnalysisPrompts.parseAndValidate(
                            localRaw,
                            chapter.id,
                            excerpt.text,
                            knownIds,
                            chunk,
                        ),
                        currentBuild,
                    )
                    val cloudResult = JSONObject()
                        .put("chapter_id", chapter.id)
                        .put("entities", record.optJSONArray("entities") ?: JSONArray())
                        .put("dialogue", record.optJSONArray("dialogue") ?: JSONArray())
                        .put("chunk", chunk)
                    val saved = app.generatorRepository.saveProviderComparison(
                        projectId,
                        chapter.id,
                        cloudResult.toString(),
                        localResult.toString(),
                    )
                    verified++
                    // saveProviderComparison returns the aggregate for the whole chapter.
                    // Replace that chapter's previous aggregate instead of double-counting it
                    // when this verification batch processes multiple chunks from the same chapter.
                    comparisonCountsByChapter[chapter.id] =
                        saved.optInt("discrepancy_count") to saved.optInt("unresolved_count")
                    lastMessage = "Verified cloud chunk ${index + 1}; ${saved.optInt("unresolved_count")} differences remain for review."
                    DebugLog.record(
                        app,
                        "local-analysis-verify",
                        "Verified recovered cloud analysis; chapter=${chapter.id}; chunk=${index}; discrepancies=${saved.optInt("discrepancy_count")}",
                    )
                }
                }
                chapterOffset += chapters.size
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            runCatching { app.generatorLocalAnalysisEngine.unload() }
        }

        val discrepancyCount = comparisonCountsByChapter.values.sumOf { it.first }
        val unresolvedCount = comparisonCountsByChapter.values.sumOf { it.second }
        val stillPending = (pendingTotal - verified - skipped).coerceAtLeast(0)
        return GeneratorLocalVerificationResult(
            verifiedChunks = verified,
            pendingChunks = stillPending,
            skippedChunks = skipped,
            discrepancyCount = discrepancyCount,
            unresolvedCount = unresolvedCount,
            message = if (verified == 0 && skipped > 0) lastMessage else if (verified == 0) lastMessage
            else "Locally verified $verified chunk(s). $stillPending remain pending; $unresolvedCount differences need review.",
        )
    }

    companion object {
        private const val LOCAL_CHUNK_LIMIT = 4_000
    }
}
