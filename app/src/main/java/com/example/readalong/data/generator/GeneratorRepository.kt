package com.example.readalong.data.generator

import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import kotlinx.coroutines.flow.Flow

data class GeneratorChapterDraft(val title: String, val sourceStart: Int, val sourceEnd: Int)

data class GeneratorSegmentDraft(
    val stableKey: String,
    val ordinal: Int,
    val sourceText: String,
    val speakerId: String?,
    val voiceProfileId: String?,
)

/**
 * Small domain boundary for the phone-owned production state. Stable source keys make parsing
 * and retries idempotent; existing completed audio is never replaced by a newly planned segment.
 */
class GeneratorRepository(private val database: GeneratorDatabase) {
    private val dao get() = database.generatorDao()

    fun observeProjects(): Flow<List<GeneratorProjectEntity>> = dao.observeProjects()
    fun observeChapters(projectId: String) = dao.observeChapters(projectId)
    suspend fun getChapters(projectId: String) = dao.chapters(projectId)

    /** Large-book APIs: prefer bounded pages over materializing the complete project. */
    suspend fun getChapterCount(projectId: String): Int = dao.chapterCount(projectId)
    suspend fun getChapterPage(projectId: String, offset: Int, limit: Int = DEFAULT_PAGE_SIZE): List<GeneratorChapterEntity> {
        require(offset >= 0 && limit in 1..MAX_PAGE_SIZE) { "Invalid chapter page window." }
        return dao.chapterPage(projectId, offset, limit)
    }
    suspend fun getChapterSegmentCount(projectId: String, chapterId: String): Int =
        dao.chapterSegmentCount(projectId, chapterId)
    suspend fun getChapterSegmentPage(projectId: String, chapterId: String, offset: Int, limit: Int = DEFAULT_PAGE_SIZE): List<GeneratorSegmentEntity> {
        require(offset >= 0 && limit in 1..MAX_PAGE_SIZE) { "Invalid segment page window." }
        return dao.chapterSegmentPage(projectId, chapterId, offset, limit)
    }
    suspend fun getProjectSegmentCount(projectId: String): Int = dao.projectSegmentCount(projectId)
    suspend fun getProjectExportReadySegmentCount(projectId: String): Int = dao.projectExportReadySegmentCount(projectId)
    suspend fun getProjectCompletedExportChapterCount(projectId: String): Int = dao.projectCompletedExportChapterCount(projectId)
    suspend fun getProjectCurrentProgressReadyCount(projectId: String): Int = dao.projectCurrentProgressReadyCount(projectId)
    suspend fun getProjectFullyExportReadyChapterCount(projectId: String): Int = dao.projectFullyExportReadyChapterCount(projectId)
    suspend fun getProjectSegmentPage(projectId: String, offset: Int, limit: Int = DEFAULT_PAGE_SIZE): List<GeneratorSegmentEntity> {
        require(offset >= 0 && limit in 1..MAX_PAGE_SIZE) { "Invalid project segment page window." }
        return dao.projectSegmentPage(projectId, offset, limit)
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 200
        const val MAX_PAGE_SIZE = 1_000
    }
    suspend fun getChapter(chapterId: String) = dao.chapter(chapterId)
    suspend fun getProject(projectId: String) = dao.project(projectId)
    suspend fun getGeneratingSegmentCount(projectId: String) = dao.generatingSegmentCount(projectId)
    suspend fun getFailedSegmentCount(projectId: String) = dao.failedSegmentCount(projectId)
    suspend fun getPendingSegmentCount(projectId: String) = dao.pendingSegmentCount(projectId)
    suspend fun getAnalyzedChapterCount(projectId: String) = dao.analyzedChapterCount(projectId)
    fun observeGeneratingSegmentCount(projectId: String) = dao.observeGeneratingSegmentCount(projectId)
    fun observeFailedSegmentCount(projectId: String) = dao.observeFailedSegmentCount(projectId)
    fun observePendingSegmentCount(projectId: String) = dao.observePendingSegmentCount(projectId)
    fun observeAnalyzedChapterCount(projectId: String) = dao.observeAnalyzedChapterCount(projectId)
    fun observeChapterCount(projectId: String) = dao.observeChapterCount(projectId)

    suspend fun getDiarizationState(projectId: String) = dao.diarizationState(projectId)
    suspend fun getSourceSpeakerTurns(projectId: String) = dao.sourceSpeakerTurns(projectId)
    suspend fun getSourceSpeakerTurnsForRange(projectId: String, startMs: Long, endMs: Long) = dao.sourceSpeakerTurnsForRange(projectId, startMs, endMs)
    suspend fun clearDiarizationTurns(projectId: String) = dao.clearSourceSpeakerTurns(projectId)
    suspend fun clearSourceTranscripts(projectId: String) = dao.clearSourceTranscripts(projectId)
    suspend fun getSourceTranscriptCount(projectId: String) = dao.sourceTranscriptCount(projectId)
    suspend fun getSourceTranscriptMaxEnd(projectId: String) = dao.sourceTranscriptMaxEnd(projectId)
    suspend fun getSourceTranscriptPage(projectId: String, offset: Int, limit: Int = 200) = dao.sourceTranscriptPage(projectId, offset, limit)
    suspend fun getBestSourceTranscriptsForSpeaker(projectId: String, speakerId: String, minimumConfidence: Double = 0.85, limit: Int = 5) =
        dao.bestSourceTranscriptsForSpeaker(projectId, speakerId, minimumConfidence, limit)
    suspend fun getSourceSpeakerDurations(projectId: String) = dao.sourceSpeakerDurations(projectId)
    suspend fun getSourceSpeakerTurnCount(projectId: String) = dao.sourceSpeakerTurnCount(projectId)
    suspend fun getSourceSpeakerIds(projectId: String) = dao.sourceSpeakerIds(projectId)
    suspend fun saveSourceTranscripts(projectId: String, segments: List<com.example.readalong.domain.model.TranscriptSegment>, turns: List<GeneratorSourceSpeakerTurnEntity>) {
        if (segments.isEmpty()) return
        val now = System.currentTimeMillis()
        val mapped = segments.map { segment ->
            val speaker = turns.asSequence()
                .filter { it.startMs < segment.endMs && it.endMs > segment.startMs }
                .map { turn -> turn to (minOf(turn.endMs, segment.endMs) - maxOf(turn.startMs, segment.startMs)).coerceAtLeast(0L) }
                .filter { it.second > 0L }.maxByOrNull { it.second }?.first?.speakerId
            val words = org.json.JSONArray().apply {
                segment.words.forEach { word ->
                    put(org.json.JSONObject().put("word", word.word).put("start_ms", word.startMs)
                        .put("end_ms", word.endMs).put("confidence", word.confidence))
                }
            }
            GeneratorSourceTranscriptEntity(segment.id, projectId, segment.startMs, segment.endMs,
                segment.text, segment.confidence?.toDouble(), speaker, words.toString(), now)
        }
        dao.putSourceTranscripts(mapped)
    }

    suspend fun saveDiarizationState(projectId: String, audioUri: String, durationMs: Long, checkpointJson: String?, status: String) {
        require(projectId.isNotBlank() && audioUri.isNotBlank() && durationMs > 0)
        require(status in setOf("ready", "running", "paused", "completed", "failed", "needs_audio"))
        dao.putDiarizationState(GeneratorDiarizationStateEntity(projectId, audioUri, durationMs, checkpointJson, status, System.currentTimeMillis()))
    }

    suspend fun saveDiarizationTurns(projectId: String, turns: List<DetectedSpeakerTurn>) {
        if (turns.isEmpty()) return
        val now = System.currentTimeMillis()
        dao.putSourceSpeakerTurns(turns.map { turn ->
            val stable = "${turn.speakerId}:${turn.startMs}:${turn.endMs}"
            GeneratorSourceSpeakerTurnEntity(
                id = UUID.nameUUIDFromBytes("$projectId|$stable".toByteArray()).toString(),
                projectId = projectId, stableKey = stable, speakerId = turn.speakerId,
                startMs = turn.startMs, endMs = turn.endMs, confidence = turn.confidence,
                similarity = turn.similarity, updatedAt = now,
            )
        })
    }
    suspend fun getSegment(segmentId: String) = dao.segment(segmentId)
    suspend fun getSegments(projectId: String) = dao.segments(projectId)
    suspend fun getChapterSegments(projectId: String, chapterId: String) = dao.segmentsForChapter(projectId, chapterId)

    suspend fun deleteSegments(segmentIds: List<String>) = database.withTransaction {
        var deleted = 0
        segmentIds.distinct().chunked(500).forEach { batch ->
            deleted += dao.deleteSegments(batch)
        }
        deleted
    }

    suspend fun saveSegmentAlignment(segmentId: String, alignmentJson: String) = database.withTransaction {
        val segment = dao.segment(segmentId) ?: error("Unknown generator segment.")
        require(segment.audioPath != null && segment.audioSha256 != null) {
            "Cannot save alignment before audio is stored."
        }
        val alignment = JSONObject(alignmentJson)
        require(alignment.optString("audio_sha256").equals(segment.audioSha256, ignoreCase = true)) {
            "Alignment belongs to a different audio file."
        }
        require(alignment.optJSONArray("words")?.length()?.let { it > 0 } == true) {
            "Alignment contains no word timestamps."
        }
        check(dao.saveSegmentAlignment(segmentId, alignmentJson, System.currentTimeMillis()) == 1) {
            "Could not persist segment alignment."
        }
        event(segment.projectId, "segment_aligned", "Saved verified word-level alignment.", segmentId = segmentId)
    }

    suspend fun beginSegmentGeneration(segmentId: String) = database.withTransaction {
        val segment = dao.segment(segmentId) ?: error("Unknown generator segment.")
        check(dao.beginSegmentGeneration(segmentId, System.currentTimeMillis()) == 1) {
            "Segment audio is already committed or the generation checkpoint could not be started."
        }
        event(segment.projectId, "segment_generation_started", "Started speech generation attempt ${segment.attemptCount + 1}.", segmentId = segmentId)
    }

    suspend fun failSegmentGeneration(segmentId: String) = database.withTransaction {
        val segment = dao.segment(segmentId) ?: return@withTransaction
        val updated = dao.failSegmentGeneration(segmentId, System.currentTimeMillis())
        if (updated > 0) {
            event(segment.projectId, "segment_generation_failed", "Speech generation attempt failed; the segment remains eligible for retry.", segmentId = segmentId)
        }
    }

    suspend fun recoverInterruptedSegmentGeneration(projectId: String): Int = database.withTransaction {
        require(dao.project(projectId) != null) { "Unknown generator project." }
        val recovered = dao.recoverInterruptedSegmentGeneration(projectId, System.currentTimeMillis())
        if (recovered > 0) event(projectId, "segment_generation_recovered", "Recovered $recovered interrupted speech generation checkpoint(s); completed audio was preserved.")
        recovered
    }

    suspend fun saveChapterAnalysis(projectId: String, chapterId: String, analysisJson: String) = database.withTransaction {
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter")
        require(chapter.projectId == projectId) { "Analysis chapter does not belong to this project." }
        val incoming = JSONObject(analysisJson)
        require(incoming.optString("chapter_id") == chapterId) { "Gemini result chapter ID does not match the local chapter." }
        val chunk = incoming.optJSONObject("chunk") ?: error("Gemini result is missing its resumable chunk cursor.")
        val now = System.currentTimeMillis()
        // Build one project-scoped index before processing entities so renamed characters
        // are found through their reviewed aliases instead of becoming duplicate cast records.
        val aliasCandidates = mutableMapOf<String, MutableList<GeneratorCastEntity>>()
        dao.castMembers(projectId).forEach { member ->
            val names = mutableListOf(member.displayName)
            runCatching {
                val aliases = JSONArray(member.aliasesJson)
                for (aliasIndex in 0 until aliases.length()) names += aliases.optString(aliasIndex)
            }
            names.map(::normalizeCastName).filter { it.isNotBlank() }.distinct().forEach { normalizedName ->
                aliasCandidates.getOrPut(normalizedName) { mutableListOf() }.add(member)
            }
        }
        // A shared alias is ambiguous: leave it unresolved instead of guessing.
        val ambiguousCastNames = aliasCandidates
            .filterValues { candidates -> candidates.distinctBy { it.id }.size > 1 }
            .keys
        val castByName = aliasCandidates
            .filterValues { it.distinctBy { member -> member.id }.size == 1 }
            .mapValues { (_, candidates) -> candidates.first() }
            .toMutableMap()
        val entityArray = incoming.optJSONArray("entities") ?: JSONArray()
        for (index in 0 until entityArray.length()) {
            val entity = entityArray.optJSONObject(index) ?: continue
            if (!entity.optBoolean("is_character") && !entity.optBoolean("is_possible_speaker")) continue
            val canonicalName = entity.optString("canonical_name").trim()
            if (canonicalName.isBlank()) continue
            val normalizedName = normalizeCastName(canonicalName)
            if (normalizedName in ambiguousCastNames) {
                entity.remove("speaker_id")
                continue
            }
            val evidence = listOf(entity.optString("description_evidence"), entity.optString("voice_notes"))
                .filter { it.isNotBlank() }.joinToString(" | ").take(2_000)
            val member = castByName[normalizedName]
                ?: ensureProvisionalCastMemberInternal(projectId, canonicalName, evidence)
            castByName[normalizedName] = member
            val rawGender = entity.optString("gender_presentation").lowercase()
            val gender = rawGender.takeIf { it in setOf("feminine", "masculine", "androgynous", "neutral") } ?: "neutral"
            entity.put("speaker_id", member.id)
            entity.put("gender_presentation", gender)
            dao.updateCastAnalysis(
                member.id, gender, evidence,
                entity.optDouble("confidence", 0.0).coerceIn(0.0, 1.0), now,
            )
        }
        val dialogueArray = incoming.optJSONArray("dialogue") ?: JSONArray()
        for (index in 0 until dialogueArray.length()) {
            val dialogue = dialogueArray.optJSONObject(index) ?: continue
            val matchedId = dialogue.optString("resolved_speaker_id")
                .ifBlank { dialogue.optString("matched_speaker_id") }
            val matchedMember = matchedId.takeIf { it.isNotBlank() }?.let { dao.castMember(it) }
            val confidence = dialogue.optDouble("confidence", 0.0)
            val manuallyReviewed = dialogue.optBoolean("manual_reviewed")
            val narratorFallback = dialogue.optString("speaker_resolution") == "narrator_fallback" &&
                matchedMember?.castRole == "narrator"
            if (matchedMember != null && matchedMember.projectId == projectId &&
                (confidence >= 0.75 || manuallyReviewed || narratorFallback)
            ) {
                dialogue.put("resolved_speaker_id", matchedMember.id)
                continue
            }
            // A low-confidence model suggestion is reviewable, not an accepted assignment.
            dialogue.remove("resolved_speaker_id")
            val speakerName = dialogue.optString("speaker_name").trim()
            if (speakerName.isBlank() || confidence < 0.75) continue
            val normalized = normalizeCastName(speakerName)
            // Shared aliases must remain unresolved for manual review; never invent a third identity.
            if (normalized in ambiguousCastNames) {
                dialogue.remove("resolved_speaker_id")
                continue
            }
            val member = castByName[normalized] ?: ensureProvisionalCastMemberInternal(
                projectId,
                speakerName,
                dialogue.optString("attribution_evidence"),
            )
            castByName[normalized] = member
            dialogue.put("resolved_speaker_id", member.id)
        }
        val existing = chapter.analysisJson?.let { JSONObject(it) }
        val chunks = existing?.optJSONArray("chunks") ?: JSONArray()
        val chunkIndex = chunk.optInt("chunk_index", -1)
        require(chunkIndex >= 0) { "Invalid analysis chunk index." }
        preserveManualSpeakerReviews(dialogueArray, existing?.optJSONArray("dialogue"), chunkIndex)
        val chunkRecord = JSONObject()
            .put("chunk", chunk)
            .put("provider", incoming.optString("provider", "cloud"))
            .put("entities", incoming.optJSONArray("entities") ?: JSONArray())
            .put("dialogue", dialogueArray)
            .put("performance", incoming.optJSONObject("performance") ?: JSONObject())
            .put("unresolved_references", incoming.optJSONArray("unresolved_references") ?: JSONArray())
        val mergedChunks = (0 until chunks.length()).mapNotNull { chunks.optJSONObject(it) }
            .filter { it.optJSONObject("chunk")?.optInt("chunk_index", -1) != chunkIndex }
            .plus(chunkRecord)
            .sortedBy { it.optJSONObject("chunk")?.optInt("chunk_index", Int.MAX_VALUE) ?: Int.MAX_VALUE }
        val mergedEntities = mergeAnalysisArray(existing?.optJSONArray("entities"), incoming.optJSONArray("entities")) {
            it.optString("canonical_name", it.optString("name")).trim().lowercase()
        }
        // Dialogue is occurrence data, not a set: identical words may be spoken repeatedly.
        // Rebuild from de-duplicated chunk checkpoints so retries replace a chunk without
        // collapsing distinct utterances.
        val mergedDialogue = dialogueFromChunks(mergedChunks)
        val mergedReferences = mergeAnalysisStrings(
            existing?.optJSONArray("unresolved_references"),
            incoming.optJSONArray("unresolved_references"),
        )
        val latestChunk = mergedChunks.lastOrNull()?.optJSONObject("chunk") ?: chunk
        val merged = JSONObject()
            .put("schema_version", 1)
            .put("chapter_id", chapterId)
            .put("entities", mergedEntities)
            .put("dialogue", mergedDialogue)
            .put("unresolved_references", mergedReferences)
            .put("chunks", JSONArray().apply { mergedChunks.forEach { put(it) } })
            .put("last_chunk_index", latestChunk.optInt("chunk_index"))
            .put("next_block_offset", latestChunk.optInt("next_block_offset"))
            .put("next_char_offset", latestChunk.optInt("next_char_offset"))
            .put("complete", latestChunk.optBoolean("end_reached"))
        existing?.optJSONObject("provider_comparison")?.let { merged.put("provider_comparison", it) }
        val encoded = merged.toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024) { "Merged chapter analysis exceeds the local storage limit." }
        val status = if (latestChunk.optBoolean("end_reached")) "analyzed" else "analysis_partial"
        check(dao.saveChapterAnalysis(chapterId, encoded, status) == 1) {
            "Could not persist chapter analysis."
        }
        event(projectId, "chapter_analysis_saved", "Persisted Gemini chapter analysis chunk on the phone.", chapterId)
    }

    /**
     * Stores a side-by-side provider comparison without replacing the existing chunk checkpoints.
     * Cloud/local results remain evidence; this method never mutates canonical cast identities.
     */
    suspend fun saveProviderComparison(
        projectId: String,
        chapterId: String,
        cloudResultJson: String,
        localResultJson: String,
    ): JSONObject = database.withTransaction {
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Comparison chapter does not belong to this project." }
        val comparison = GeneratorAnalysisReconciler.compare(cloudResultJson, localResultJson)
        val cloudResult = JSONObject(cloudResultJson)
        val localResult = JSONObject(localResultJson)
        val cloudChunk = cloudResult.optJSONObject("chunk")
        val chunkIndex = cloudChunk?.optInt("chunk_index", -1) ?: -1
        require(chunkIndex >= 0) { "Provider comparison is missing its source chunk index." }
        val sourceFingerprint = dao.project(projectId)?.sourceFingerprint
            ?: error("Provider comparison project has no source EPUB fingerprint.")
        val analysis = chapter.analysisJson?.let { JSONObject(it) } ?: JSONObject()
        val previous = analysis.optJSONObject("provider_comparison")
        val providerResults = previous?.optJSONObject("provider_results_by_chunk")
            ?.let { JSONObject(it.toString()) } ?: JSONObject()
        providerResults.put(
            chunkIndex.toString(),
            JSONObject()
                .put("source_fingerprint", sourceFingerprint)
                .put("saved_at", System.currentTimeMillis())
                .put("cloud", cloudResult)
                .put("local", localResult),
        )
        val combined = JSONArray()
        val previousRows = previous?.optJSONArray("discrepancies") ?: JSONArray()
        val priorCurrentChunk = mutableMapOf<String, JSONObject>()
        for (index in 0 until previousRows.length()) {
            val item = previousRows.optJSONObject(index) ?: continue
            if (item.optInt("chunk_index", -1) != chunkIndex) {
                combined.put(item)
            } else {
                priorCurrentChunk[item.optString("id")] = item
            }
        }
        val incomingRows = comparison.optJSONArray("discrepancies") ?: JSONArray()
        for (index in 0 until incomingRows.length()) {
            val item = incomingRows.optJSONObject(index) ?: continue
            item.put("chunk_index", chunkIndex)
            val stableId = "$chunkIndex-" + item.optString("id")
            item.put("id", stableId)
            priorCurrentChunk[stableId]?.let { prior ->
                item.put("resolution", prior.optString("resolution", "needs_review"))
                if (!prior.isNull("user_note")) item.put("user_note", prior.optString("user_note"))
                if (!prior.isNull("resolved_at")) item.put("resolved_at", prior.optLong("resolved_at"))
            }
            combined.put(item)
        }
        val comparedIndices = linkedSetOf<Int>()
        val previousIndices = previous?.optJSONArray("compared_chunk_indices") ?: JSONArray()
        for (index in 0 until previousIndices.length()) {
            previousIndices.optInt(index, -1).takeIf { it >= 0 }?.let(comparedIndices::add)
        }
        for (index in 0 until previousRows.length()) {
            previousRows.optJSONObject(index)?.optInt("chunk_index", -1)?.takeIf { it >= 0 }?.let(comparedIndices::add)
        }
        comparedIndices += chunkIndex
        val unresolved = (0 until combined.length()).count { index ->
            combined.optJSONObject(index)?.optString("resolution") == "needs_review"
        }
        comparison.put("chunk_index", chunkIndex)
        comparison.put("discrepancies", combined)
        comparison.put("discrepancy_count", combined.length())
        comparison.put("unresolved_count", unresolved)
        comparison.put("compared_chunk_indices", JSONArray().apply { comparedIndices.forEach { put(it) } })
        comparison.put("unverifiable_chunks", previous?.optJSONArray("unverifiable_chunks") ?: JSONArray())
        comparison.put("provider_results_by_chunk", providerResults)
        comparison.put("chunks_compared", comparedIndices.size)
        comparison.put("status", if (unresolved == 0) "reviewed" else "needs_review")
        analysis.put("provider_comparison", comparison)
        val encoded = analysis.toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024) {
            "Provider comparison exceeds the local chapter analysis storage limit."
        }
        check(dao.saveChapterAnalysis(chapterId, encoded, chapter.status) == 1) {
            "Could not persist provider comparison."
        }
        val count = comparison.optInt("discrepancy_count")
        event(
            projectId,
            if (count == 0) "provider_analysis_agreement" else "provider_analysis_discrepancy",
            if (count == 0) "Cloud and local analysis agree after normalization."
            else "Cloud and local analysis produced $count differences requiring review.",
        )
        comparison
    }

    suspend fun markChunkUnverifiable(
        projectId: String,
        chapterId: String,
        chunkIndex: Int,
        reason: String,
    ) = database.withTransaction {
        require(chunkIndex >= 0) { "Chunk index must be non-negative." }
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Verification chapter does not belong to this project." }
        val analysis = chapter.analysisJson?.let { JSONObject(it) } ?: error("Chapter has no analysis to review.")
        val comparison = analysis.optJSONObject("provider_comparison") ?: JSONObject()
        val entries = comparison.optJSONArray("unverifiable_chunks") ?: JSONArray()
        var existingIndex = -1
        for (index in 0 until entries.length()) {
            if (entries.optJSONObject(index)?.optInt("chunk_index", -1) == chunkIndex) {
                existingIndex = index
                break
            }
        }
        val currentBuild = GeneratorLocalAnalysisBuildFingerprint.current()
        val existingBuild = entries.optJSONObject(existingIndex)?.optString("app_build")
        if (existingIndex < 0 || existingBuild != currentBuild) {
            val entry = JSONObject()
                .put("chunk_index", chunkIndex)
                .put("reason", reason.take(500))
                .put("app_build", currentBuild)
                .put("recorded_at", System.currentTimeMillis())
            if (existingIndex < 0) entries.put(entry) else entries.put(existingIndex, entry)
        }
        comparison.put("unverifiable_chunks", entries)
        val encoded = analysis.put("provider_comparison", comparison).toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024) {
            "Chapter analysis exceeds the local storage limit."
        }
        check(dao.saveChapterAnalysis(chapterId, encoded, chapter.status) == 1) {
            "Could not save the local verification limitation."
        }
        event(projectId, "local_analysis_unverifiable", "Local verification skipped chunk $chunkIndex: ${reason.take(300)}.")
    }

    suspend fun getProviderComparison(chapterId: String): JSONObject? =
        dao.chapter(chapterId)?.analysisJson?.let { encoded ->
            runCatching { JSONObject(encoded).optJSONObject("provider_comparison") }.getOrNull()
        }

    /** A user decision is durable and never changes the underlying provider evidence. */
    suspend fun resolveProviderDiscrepancy(
        projectId: String,
        chapterId: String,
        discrepancyId: String,
        resolution: String,
        userNote: String = "",
    ) = database.withTransaction {
        require(resolution in setOf("accepted", "rejected")) { "Resolution must be accepted or rejected." }
        require(userNote.length <= 2_000) { "Review note is too long." }
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Discrepancy chapter does not belong to this project." }
        val analysis = chapter.analysisJson?.let { JSONObject(it) } ?: error("Chapter has no analysis to review.")
        val comparison = analysis.optJSONObject("provider_comparison") ?: error("Chapter has no provider comparison.")
        val discrepancies = comparison.optJSONArray("discrepancies") ?: error("Comparison has no discrepancy list.")
        var found = false
        for (index in 0 until discrepancies.length()) {
            val item = discrepancies.optJSONObject(index) ?: continue
            if (item.optString("id") == discrepancyId) {
                item.put("resolution", resolution)
                item.put("user_note", userNote.trim())
                item.put("resolved_at", System.currentTimeMillis())
                found = true
                break
            }
        }
        require(found) { "The discrepancy no longer exists. Refresh the chapter and review the latest comparison." }
        comparison.put("discrepancies", discrepancies)
        val remaining = (0 until discrepancies.length()).count { index ->
            discrepancies.optJSONObject(index)?.optString("resolution") == "needs_review"
        }
        comparison.put("unresolved_count", remaining)
        comparison.put("status", if (remaining == 0) "reviewed" else "needs_review")
        val encoded = analysis.put("provider_comparison", comparison).toString()
        require(encoded.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024) {
            "Reviewed chapter analysis exceeds the local storage limit."
        }
        check(dao.saveChapterAnalysis(chapterId, encoded, chapter.status) == 1) {
            "Could not save the discrepancy review."
        }
        event(projectId, "provider_discrepancy_$resolution", "User marked a cloud/local analysis discrepancy as $resolution.")
    }

    /** Rewrites cast IDs throughout flattened analysis, chunk checkpoints, and provider evidence. */
    private fun rewriteCastReferences(value: Any?, sourceId: String, targetId: String): Boolean {
        var changed = false
        when (value) {
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if (key in setOf("speaker_id", "resolved_speaker_id", "matched_speaker_id") && child == sourceId) {
                        value.put(key, targetId)
                        changed = true
                    } else if (rewriteCastReferences(child, sourceId, targetId)) {
                        changed = true
                    }
                }
            }
            is JSONArray -> for (index in 0 until value.length()) {
                if (rewriteCastReferences(value.opt(index), sourceId, targetId)) changed = true
            }
        }
        return changed
    }

    /** Keeps user-reviewed speaker choices when a provider retries the same source chunk. */
    private fun preserveManualSpeakerReviews(incoming: JSONArray, existing: JSONArray?, chunkIndex: Int) {
        if (existing == null) return
        // Quote plus occurrence order is stable even when a retry changes the model's speaker label.
        fun key(item: JSONObject): String =
            item.optString("quote").trim().replace(Regex("\\s+"), " ").lowercase()
        val prior = mutableMapOf<String, JSONObject>()
        val priorOccurrences = mutableMapOf<String, Int>()
        for (index in 0 until existing.length()) {
            val item = existing.optJSONObject(index) ?: continue
            val sourceChunk = item.optInt("source_chunk_index", -1)
            if (sourceChunk != -1 && sourceChunk != chunkIndex) continue
            val base = key(item)
            val occurrence = (priorOccurrences[base] ?: 0) + 1
            priorOccurrences[base] = occurrence
            if (item.optBoolean("manual_reviewed") && item.optString("resolved_speaker_id").isNotBlank()) {
                prior["$sourceChunk|$base|$occurrence"] = item
            }
        }
        val incomingOccurrences = mutableMapOf<String, Int>()
        for (index in 0 until incoming.length()) {
            val item = incoming.optJSONObject(index) ?: continue
            val base = key(item)
            val occurrence = (incomingOccurrences[base] ?: 0) + 1
            incomingOccurrences[base] = occurrence
            val reviewed = prior["$chunkIndex|$base|$occurrence"] ?: prior["-1|$base|$occurrence"] ?: continue
            item.put("resolved_speaker_id", reviewed.optString("resolved_speaker_id"))
            item.put("manual_reviewed", true)
        }
    }

    private fun dialogueFromChunks(chunks: List<JSONObject>): JSONArray {
        val result = JSONArray()
        chunks.forEach { record ->
            val chunkIndex = record.optJSONObject("chunk")?.optInt("chunk_index", -1) ?: -1
            val dialogue = record.optJSONArray("dialogue") ?: return@forEach
            for (index in 0 until dialogue.length()) {
                val item = dialogue.optJSONObject(index) ?: continue
                result.put(JSONObject(item.toString()).put("source_chunk_index", chunkIndex))
            }
        }
        return result
    }

    private fun mergeAnalysisStrings(existing: JSONArray?, incoming: JSONArray?): JSONArray {
        val merged = JSONArray()
        val seen = mutableSetOf<String>()
        listOfNotNull(existing, incoming).forEach { array ->
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotBlank() && seen.add(value.lowercase())) merged.put(value)
            }
        }
        return merged
    }

    private fun mergeAnalysisArray(
        existing: JSONArray?,
        incoming: JSONArray?,
        key: (JSONObject) -> String,
    ): JSONArray {
        val merged = JSONArray()
        val seen = mutableSetOf<String>()
        listOfNotNull(existing, incoming).forEach { array ->
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val identity = key(item).ifBlank { item.toString() }
                if (seen.add(identity)) merged.put(item)
            }
        }
        return merged
    }
    fun observeCast(projectId: String) = dao.observeCast(projectId)
    suspend fun getCastMembers(projectId: String) = dao.castMembers(projectId)
    suspend fun getCastMember(castMemberId: String) = dao.castMember(castMemberId)
    suspend fun getVoiceProfile(profileId: String) = dao.voiceProfile(profileId)
    fun observeVoices(projectId: String) = dao.observeVoiceProfiles(projectId)
    fun observeSegments(projectId: String) = dao.observeSegments(projectId)
    fun observeJobs(projectId: String) = dao.observeJobs(projectId)
    suspend fun getJob(jobId: String) = dao.job(jobId)
    suspend fun getJobs(projectId: String) = dao.jobs(projectId)
    fun observeEvents(projectId: String) = dao.observeEvents(projectId)

    suspend fun createProject(
        id: String,
        title: String,
        sourceFingerprint: String,
        sourceEpubPath: String,
        sourceBookId: String? = null,
        sourceEditionId: String? = null,
    ): GeneratorProjectEntity = database.withTransaction {
        require(id.isNotBlank() && title.isNotBlank())
        require(sourceFingerprint.matches(Regex("[a-fA-F0-9]{64}"))) { "EPUB fingerprint must be SHA-256" }
        val existing = dao.project(id)
        if (existing != null) {
            require(existing.sourceFingerprint.equals(sourceFingerprint, ignoreCase = true)) {
                "Project ID already belongs to a different EPUB"
            }
            if (existing.sourceEpubPath != sourceEpubPath ||
                existing.sourceBookId != sourceBookId ||
                existing.sourceEditionId != sourceEditionId
            ) {
                val now = System.currentTimeMillis()
                dao.updateProjectSource(id, sourceEpubPath, sourceBookId, sourceEditionId, now)
                event(id, "source_path_refreshed", "Updated the local EPUB reference without resetting project progress.")
                return@withTransaction existing.copy(
                    sourceEpubPath = sourceEpubPath,
                    sourceBookId = sourceBookId,
                    sourceEditionId = sourceEditionId,
                    updatedAt = now,
                )
            }
            return@withTransaction existing
        }
        val now = System.currentTimeMillis()
        GeneratorProjectEntity(
            id = id,
            title = title.trim(),
            sourceFingerprint = sourceFingerprint.lowercase(),
            sourceEpubPath = sourceEpubPath,
            sourceBookId = sourceBookId,
            sourceEditionId = sourceEditionId,
            createdAt = now,
            updatedAt = now,
        ).also {
            dao.putProject(it)
            event(it.id, "project_created", "Project created on this device.")
        }
    }

    suspend fun ensureChapter(
        projectId: String,
        ordinal: Int,
        title: String,
        sourceStart: Int,
        sourceEnd: Int,
    ): GeneratorChapterEntity = database.withTransaction {
        require(dao.project(projectId) != null) { "Unknown project" }
        require(ordinal >= 0 && sourceStart >= 0 && sourceEnd > sourceStart)
        val existing = dao.chapterByOrdinal(projectId, ordinal)
        if (existing != null) return@withTransaction existing
        val planned = GeneratorChapterEntity(
            id = stableId("$projectId:chapter:$ordinal"),
            projectId = projectId,
            ordinal = ordinal,
            title = title.take(500),
            sourceStart = sourceStart,
            sourceEnd = sourceEnd,
        )
        dao.insertChapterIfAbsent(planned)
        dao.chapterByOrdinal(projectId, ordinal) ?: error("Could not persist chapter checkpoint")
    }

    /** Inserts or reuses a bounded chapter batch in one Room transaction. */
    suspend fun ensureChapterBatch(
        projectId: String,
        firstOrdinal: Int,
        drafts: List<GeneratorChapterDraft>,
    ): List<GeneratorChapterEntity> = database.withTransaction {
        require(firstOrdinal >= 0 && drafts.isNotEmpty() && drafts.size <= DEFAULT_PAGE_SIZE) {
            "Invalid chapter batch."
        }
        require(dao.project(projectId) != null) { "Unknown project" }
        drafts.forEach { require(it.sourceStart >= 0 && it.sourceEnd > it.sourceStart) }
        val endOrdinal = Math.addExact(firstOrdinal, drafts.size)
        val existing = dao.chapterRange(projectId, firstOrdinal, endOrdinal).associateBy { it.ordinal }
        val missing = drafts.mapIndexedNotNull { index, draft ->
            val ordinal = firstOrdinal + index
            if (ordinal in existing) null else GeneratorChapterEntity(
                id = stableId("$projectId:chapter:$ordinal"),
                projectId = projectId,
                ordinal = ordinal,
                title = draft.title.take(500),
                sourceStart = draft.sourceStart,
                sourceEnd = draft.sourceEnd,
            )
        }
        if (missing.isNotEmpty()) dao.insertChaptersIfAbsent(missing)
        val persisted = dao.chapterRange(projectId, firstOrdinal, endOrdinal)
        require(persisted.size == drafts.size && persisted.map { it.ordinal } == (firstOrdinal until endOrdinal).toList()) {
            "Could not persist the complete chapter batch."
        }
        persisted
    }

    suspend fun saveChapter(chapter: GeneratorChapterEntity) = database.withTransaction {
        require(dao.project(chapter.projectId) != null) { "Unknown project" }
        dao.putChapter(chapter)
    }

    suspend fun updateCastIdentity(
        castMemberId: String,
        displayName: String,
        aliases: List<String>,
        notes: String,
        locked: Boolean,
        role: String,
    ) = database.withTransaction {
        val member = dao.castMember(castMemberId) ?: error("Unknown cast member.")
        val cleanName = displayName.trim().take(200)
        require(cleanName.isNotBlank()) { "Character name cannot be blank." }
        val normalizedCleanName = normalizeCastName(cleanName)
        val canonicalCollision = dao.castMembers(member.projectId).any { other ->
            if (other.id == member.id) false else {
                val otherNames = mutableListOf(other.displayName)
                runCatching {
                    val aliases = JSONArray(other.aliasesJson)
                    for (index in 0 until aliases.length()) otherNames += aliases.optString(index)
                }
                otherNames.any { normalizeCastName(it) == normalizedCleanName }
            }
        }
        require(!canonicalCollision) { "Another character already uses that canonical name." }
        require(role in setOf("character", "narrator", "incidental")) { "Invalid cast role." }
        if (role == "narrator") {
            require(dao.castMembers(member.projectId).none { it.id != member.id && it.castRole == "narrator" }) {
                "This project already has a narrator. Merge or change that narrator before adding another."
            }
        }
        // Preserve the previous canonical name as an alias when a user renames a character.
        // It can be removed in a later alias-only edit once old references are no longer needed.
        val aliasInputs = if (normalizeCastName(member.displayName) != normalizedCleanName) {
            listOf(member.displayName) + aliases
        } else aliases
        val cleanAliases = aliasInputs.map { it.trim().take(200) }
            .filter { it.isNotBlank() && !it.equals(cleanName, ignoreCase = true) }
            .distinctBy { normalizeCastName(it) }
            .take(100)
        val aliasesJson = JSONArray().apply { cleanAliases.forEach { put(it) } }.toString()
        check(dao.updateCastIdentity(
            castMemberId, cleanName, aliasesJson, notes.take(4_000), locked, role,
            System.currentTimeMillis(),
        ) == 1) { "Could not update character identity." }
        event(member.projectId, "cast_identity_updated", "Updated the saved identity for $cleanName.")
    }

    /** Consolidates two reviewed identities while preserving only audio made with the resulting voice. */
    suspend fun mergeCastMembers(projectId: String, sourceCastMemberId: String, targetCastMemberId: String) =
        database.withTransaction {
            require(sourceCastMemberId != targetCastMemberId) { "Choose two different characters to merge." }
            val source = dao.castMember(sourceCastMemberId) ?: error("Source character no longer exists.")
            val target = dao.castMember(targetCastMemberId) ?: error("Target character no longer exists.")
            require(source.projectId == projectId && target.projectId == projectId) { "Both characters must belong to this project." }
            require(source.castRole != "narrator" || target.castRole == "narrator") { "A narrator identity can only be merged into another narrator." }
            require(target.castRole != "narrator" || source.castRole == "narrator") { "A character cannot be merged into the narrator identity." }
            val sourceProfile = source.voiceProfileId?.let { dao.voiceProfile(it) }
            val targetProfile = target.voiceProfileId?.let { dao.voiceProfile(it) }
            require(source.voiceProfileId == null || sourceProfile != null) { "The source character references a missing voice profile; repair it before merging." }
            require(target.voiceProfileId == null || targetProfile != null) { "The target character references a missing voice profile; repair it before merging." }
            require(sourceProfile == null || sourceProfile.castMemberId == sourceCastMemberId) {
                "The source voice profile is owned by a different character; repair it before merging."
            }
            require(targetProfile == null || targetProfile.castMemberId == targetCastMemberId) {
                "The target voice profile is owned by a different character; repair it before merging."
            }
            val resultingProfileId = targetProfile?.id ?: sourceProfile?.id
            val now = System.currentTimeMillis()
            val sourceAliases = runCatching { JSONArray(source.aliasesJson) }.getOrDefault(JSONArray())
            val targetAliases = runCatching { JSONArray(target.aliasesJson) }.getOrDefault(JSONArray())
            val mergedAliases = linkedMapOf<String, String>()
            fun addAlias(value: String) {
                val clean = value.trim().take(200)
                val key = normalizeCastName(clean)
                if (clean.isNotBlank() && key.isNotBlank() && key != normalizeCastName(target.displayName)) mergedAliases.putIfAbsent(key, clean)
            }
            addAlias(source.displayName)
            for (i in 0 until sourceAliases.length()) addAlias(sourceAliases.optString(i))
            for (i in 0 until targetAliases.length()) addAlias(targetAliases.optString(i))
            val movedSegments = dao.reassignSegmentsForCastMerge(sourceCastMemberId, targetCastMemberId, resultingProfileId, now)
            if (targetProfile == null && sourceProfile != null) {
                check(dao.reassignVoiceProfileOwner(sourceProfile.id, targetCastMemberId, now) == 1) { "Could not transfer the source voice profile." }
            }
            if (targetProfile != null && sourceProfile != null && sourceProfile.id != targetProfile.id) {
                check(dao.releaseVoiceProfileOwner(sourceProfile.id, sourceCastMemberId, now) == 1) {
                    "Could not detach the unused source voice profile."
                }
            }
            val combinedNotes = listOf(target.notes, source.notes).map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString("\n\n").take(4_000)
            dao.putCastMember(target.copy(
                identityKind = if (source.identityKind == "confirmed" || target.identityKind == "confirmed") "confirmed" else target.identityKind,
                genderPresentation = if (target.genderPresentation == "neutral") source.genderPresentation else target.genderPresentation,
                voiceProfileId = resultingProfileId,
                aliasesJson = JSONArray().apply { mergedAliases.values.forEach { put(it) } }.toString(),
                notes = combinedNotes,
                identityLocked = target.identityLocked || source.identityLocked,
                analysisEvidence = listOf(target.analysisEvidence, source.analysisEvidence).filter { it.isNotBlank() }.distinct().joinToString(" | ").take(2_000),
                analysisConfidence = maxOf(target.analysisConfidence, source.analysisConfidence),
                updatedAt = now,
            ))
            for (chapter in dao.chapters(projectId)) {
                val json = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: continue
                val changed = rewriteCastReferences(json, sourceCastMemberId, targetCastMemberId)
                if (changed) check(dao.saveChapterAnalysis(chapter.id, json.toString(), chapter.status) == 1) {
                    "Could not update saved chapter analysis during cast merge."
                }
            }
            check(dao.deleteCastMember(sourceCastMemberId) == 1) { "Could not remove the duplicate identity after merging." }
            event(projectId, "cast_members_merged", "Merged ${source.displayName} into ${target.displayName}; reassigned $movedSegments segments. Audio requiring a voice change was invalidated.")
        }

    suspend fun reviewDialogueSpeaker(
        projectId: String,
        chapterId: String,
        dialogueIndex: Int,
        castMemberId: String,
    ) = database.withTransaction {
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Chapter belongs to another project." }
        require(dao.countSegmentsForChapter(chapterId) == 0) {
            "Review speakers before planning speech for this chapter. Existing planned segments must be cleared first."
        }
        val member = dao.castMember(castMemberId) ?: error("Unknown character.")
        require(member.projectId == projectId) { "Character belongs to another project." }
        require(member.castRole != "narrator") { "Choose a character identity for dialogue, not the narrator entry." }
        if (member.identityKind != "confirmed") dao.putCastMember(member.copy(identityKind = "confirmed"))
        val analysis = chapter.analysisJson?.let(::JSONObject) ?: error("Chapter has no saved analysis.")
        require(analysis.optBoolean("complete")) {
            "Finish chapter analysis before reviewing speakers so later chunks cannot overwrite your decision."
        }
        val dialogue = analysis.optJSONArray("dialogue") ?: error("Chapter has no dialogue entries.")
        val entry = dialogue.optJSONObject(dialogueIndex) ?: error("Dialogue entry no longer exists.")
        require(entry.optString("quote").isNotBlank()) { "Dialogue entry has no quote to assign." }
        entry.put("resolved_speaker_id", member.id)
        entry.put("manual_reviewed", true)
        check(dao.saveChapterAnalysis(chapterId, analysis.toString(), chapter.status) == 1) {
            "Could not save the reviewed speaker assignment."
        }
        event(projectId, "dialogue_speaker_reviewed", "Assigned dialogue to ${member.displayName}.")
    }

    suspend fun createConfirmedCastMember(
        projectId: String,
        displayName: String,
        notes: String = "",
    ): GeneratorCastEntity = database.withTransaction {
        require(dao.project(projectId) != null) { "Unknown project." }
        val cleanName = displayName.trim().take(200)
        require(cleanName.isNotBlank()) { "Character name cannot be blank." }
        val normalized = normalizeCastName(cleanName)
        val matches = dao.castMembers(projectId).filter { member ->
            val names = mutableListOf(member.displayName)
            runCatching {
                val aliases = JSONArray(member.aliasesJson)
                for (index in 0 until aliases.length()) names += aliases.optString(index)
            }
            names.any { normalizeCastName(it) == normalized }
        }
        require(matches.size <= 1) { "That name matches more than one character alias. Resolve the ambiguous identities first." }
        val member = matches.singleOrNull()
            ?: ensureProvisionalCastMemberInternal(projectId, cleanName)
        val confirmed = member.copy(
            identityKind = "confirmed",
            notes = notes.takeIf { it.isNotBlank() }?.take(4_000) ?: member.notes,
        )
        dao.putCastMember(confirmed)
        event(projectId, "cast_character_added", "Added or confirmed character ${confirmed.displayName}.")
        confirmed
    }

    suspend fun saveCastMember(member: GeneratorCastEntity) = database.withTransaction {
        require(dao.project(member.projectId) != null) { "Unknown project" }
        dao.putCastMember(member)
    }

    suspend fun ensureProvisionalCastMember(
        projectId: String,
        canonicalName: String,
        evidence: String = "",
    ): GeneratorCastEntity = database.withTransaction {
        ensureProvisionalCastMemberInternal(projectId, canonicalName, evidence)
    }

    private suspend fun ensureProvisionalCastMemberInternal(
        projectId: String,
        canonicalName: String,
        evidence: String = "",
    ): GeneratorCastEntity {
        require(dao.project(projectId) != null) { "Unknown project" }
        val displayName = canonicalName.trim().take(200)
        require(displayName.isNotBlank()) { "A provisional speaker needs a name." }
        val normalized = normalizeCastName(displayName)
        require(normalized.isNotBlank()) { "The provisional speaker name has no usable characters." }
        val id = stableId("$projectId:provisional:$normalized")
        dao.castMember(id)?.let { return it }
        val now = System.currentTimeMillis()
        val member = GeneratorCastEntity(
            id = id,
            projectId = projectId,
            displayName = displayName,
            identityKind = "provisional",
            genderPresentation = "neutral",
            voiceProfileId = null,
            notes = "",
            analysisEvidence = evidence.take(2_000),
            createdAt = now,
            updatedAt = now,
        )
        dao.putCastMember(member)
        event(projectId, "provisional_speaker_created", "Added provisional speaker $displayName.")
        return dao.castMember(id) ?: error("Could not persist provisional speaker.")
    }

    private fun normalizeCastName(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    suspend fun saveExport(export: GeneratorExportEntity) = database.withTransaction {
        require(dao.project(export.projectId) != null) { "Unknown project" }
        require(export.bytes > 0 && export.durationMs > 0 && export.chapterCount > 0) { "Invalid M4B export metadata." }
        dao.putExport(export)
        event(export.projectId, "m4b_export_saved", "Saved a verified M4B export on this phone.", export.id)
    }

    fun observeExports(projectId: String) = dao.observeExports(projectId)
    suspend fun getExport(exportId: String) = dao.export(exportId)
    suspend fun getExports(projectId: String) = dao.exports(projectId)

    suspend fun deleteExport(exportId: String) = database.withTransaction {
        val export = dao.export(exportId) ?: return@withTransaction false
        dao.deleteExport(exportId)
        event(export.projectId, "m4b_export_deleted", "Deleted a phone-local M4B export.", exportId)
        true
    }

    suspend fun saveVoiceProfile(profile: GeneratorVoiceProfileEntity) = database.withTransaction {
        require(dao.project(profile.projectId) != null) { "Unknown project" }
        dao.putVoiceProfile(profile)
    }

    suspend fun assignVoiceProfile(castMemberId: String, profileId: String) = database.withTransaction {
        val castMember = dao.castMember(castMemberId) ?: error("Unknown cast member")
        val profile = dao.voiceProfile(profileId) ?: error("Unknown voice profile")
        require(castMember.projectId == profile.projectId) { "Voice profile belongs to a different project." }
        require(profile.castMemberId == null || profile.castMemberId == castMemberId) {
            "Voice profile is already assigned to a different cast member."
        }
        require(
            profile.status == "ready" && (
                profile.provider == "android-system-tts" ||
                    (!profile.referenceAudioPath.isNullOrBlank() &&
                        !profile.referenceAudioSha256.isNullOrBlank() &&
                        !profile.reusablePromptPath.isNullOrBlank() &&
                        !profile.reusablePromptSha256.isNullOrBlank())
            )
        ) {
            "Voice profile must be ready and contain either a supported system TTS provider or a verified reusable neural voice prompt."
        }
        val now = System.currentTimeMillis()
        if (castMember.voiceProfileId != profileId) {
            dao.invalidateSegmentsForVoiceChange(castMemberId, profileId, now)
            castMember.voiceProfileId?.takeIf { it != profileId }?.let { previousId ->
                val previous = dao.voiceProfile(previousId)
                if (previous?.castMemberId == castMemberId) {
                    check(dao.releaseVoiceProfileOwner(previousId, castMemberId, now) == 1) {
                        "Could not release the previous voice profile."
                    }
                }
            }
        }
        check(dao.assignVoiceProfile(castMemberId, profileId, now) == 1)
        event(castMember.projectId, "voice_profile_assigned", "Assigned a voice profile to ${castMember.displayName}; prior audio and timings for this character were invalidated only when the voice changed.", profileId)
    }

    suspend fun commitVoiceProfileReferenceOnly(
        profileId: String,
        referenceAudio: StoredVoiceAsset,
        assetStore: GeneratorVoiceAssetStore,
    ): GeneratorVoiceProfileEntity {
        require(assetStore.verify(referenceAudio.relativePath, referenceAudio.sha256)) {
            "Synthetic reference audio is not verified in local storage."
        }
        return database.withTransaction {
            val profile = dao.voiceProfile(profileId) ?: error("Unknown voice profile")
            check(dao.updateVoiceProfileReferenceOnly(
                profileId = profileId,
                referencePath = referenceAudio.relativePath,
                referenceSha = referenceAudio.sha256,
                updatedAt = System.currentTimeMillis(),
            ) == 1) { "Could not persist the local reference voice." }
            event(profile.projectId, "voice_profile_reference_ready",
                "Stored verified on-device synthetic reference audio; generation will reuse this reference clip.", profileId)
            dao.voiceProfile(profileId) ?: error("Could not persist reference voice profile")
        }
    }

    suspend fun updateVoiceProfileStatus(profileId: String, status: String) = database.withTransaction {
        require(status in setOf("planned", "designing", "ready", "failed"))
        check(dao.updateVoiceProfileStatus(profileId, status, System.currentTimeMillis()) == 1)
    }

    suspend fun commitVoiceProfileAssets(
        profileId: String,
        referenceAudio: StoredVoiceAsset,
        reusablePrompt: StoredVoiceAsset,
        assetStore: GeneratorVoiceAssetStore,
    ): GeneratorVoiceProfileEntity {
        require(assetStore.verify(referenceAudio.relativePath, referenceAudio.sha256)) { "Synthetic reference audio is not verified in local storage." }
        require(assetStore.verify(reusablePrompt.relativePath, reusablePrompt.sha256)) { "Reusable voice prompt is not verified in local storage." }
        return database.withTransaction {
        val profile = dao.voiceProfile(profileId) ?: error("Unknown voice profile")
        dao.updateVoiceProfileAssets(
            profileId = profileId,
            referencePath = referenceAudio.relativePath,
            referenceSha = referenceAudio.sha256,
            promptPath = reusablePrompt.relativePath,
            promptSha = reusablePrompt.sha256,
            status = "ready",
            updatedAt = System.currentTimeMillis(),
        )
        event(profile.projectId, "voice_profile_ready", "Stored verified synthetic reference and reusable voice prompt.", profileId)
        dao.voiceProfile(profileId) ?: error("Could not persist voice profile assets")
        }
    }

    suspend fun ensureSegment(
        projectId: String,
        chapterId: String,
        stableKey: String,
        ordinal: Int,
        sourceText: String,
        speakerId: String?,
        voiceProfileId: String?,
    ): GeneratorSegmentEntity = database.withTransaction {
        require(stableKey.isNotBlank() && sourceText.isNotBlank())
        require(dao.project(projectId) != null) { "Unknown project" }
        val exact = dao.segmentByStableKey(projectId, stableKey)
        val existing = exact ?: dao.segmentByLegacyStableKeyPrefix(projectId, stableKey)?.also { legacy ->
            check(dao.updateSegmentStableKey(legacy.id, stableKey, System.currentTimeMillis()) == 1) {
                "Could not upgrade the legacy segment checkpoint key."
            }
        }
        if (existing != null) {
            if (existing.audioPath == null &&
                (existing.speakerId != speakerId || existing.voiceProfileId != voiceProfileId)
            ) {
                check(dao.updateSegmentVoiceAssignment(
                    existing.id, speakerId, voiceProfileId, System.currentTimeMillis()
                ) == 1) { "Could not update the planned segment voice assignment." }
                return@withTransaction dao.segment(existing.id) ?: existing
            }
            return@withTransaction existing
        }
        val id = stableId("$projectId:$stableKey")
        val now = System.currentTimeMillis()
        val planned = GeneratorSegmentEntity(
            id = id,
            projectId = projectId,
            chapterId = chapterId,
            stableKey = stableKey,
            ordinal = ordinal,
            sourceText = sourceText,
            speakerId = speakerId,
            voiceProfileId = voiceProfileId,
            updatedAt = now,
        )
        dao.insertSegmentIfAbsent(planned)
        dao.segmentByStableKey(projectId, stableKey) ?: error("Could not create segment checkpoint")
    }

    /** Persists up to 200 planned speech segments in one transaction without replacing completed audio. */
    suspend fun ensureSegmentsBatch(
        projectId: String,
        chapterId: String,
        drafts: List<GeneratorSegmentDraft>,
    ): List<GeneratorSegmentEntity> = database.withTransaction {
        require(drafts.isNotEmpty() && drafts.size <= DEFAULT_PAGE_SIZE) { "Invalid speech segment batch." }
        require(dao.project(projectId) != null) { "Unknown project" }
        require(dao.chapter(chapterId)?.projectId == projectId) { "Chapter belongs to another project." }
        require(drafts.map { it.stableKey }.distinct().size == drafts.size) { "Speech segment batch contains duplicate source identities." }
        require(drafts.all { it.stableKey.isNotBlank() && it.sourceText.isNotBlank() && it.ordinal >= 0 }) {
            "Speech segment batch contains invalid source text or coordinates."
        }
        val now = System.currentTimeMillis()
        val resolved = LinkedHashMap<String, GeneratorSegmentEntity>()
        val missing = ArrayList<GeneratorSegmentEntity>()
        drafts.forEach { draft ->
            val exact = dao.segmentByStableKey(projectId, draft.stableKey)
            val existing = exact ?: dao.segmentByLegacyStableKeyPrefix(projectId, draft.stableKey)?.also { legacy ->
                check(dao.updateSegmentStableKey(legacy.id, draft.stableKey, now) == 1) {
                    "Could not upgrade the legacy segment checkpoint key."
                }
            }
            if (existing == null) {
                missing += GeneratorSegmentEntity(
                    id = stableId(projectId + ":" + draft.stableKey),
                    projectId = projectId,
                    chapterId = chapterId,
                    stableKey = draft.stableKey,
                    ordinal = draft.ordinal,
                    sourceText = draft.sourceText,
                    speakerId = draft.speakerId,
                    voiceProfileId = draft.voiceProfileId,
                    updatedAt = now,
                )
            } else {
                var value = if (existing.stableKey == draft.stableKey) existing else existing.copy(stableKey = draft.stableKey, updatedAt = now)
                if (value.audioPath == null &&
                    (value.speakerId != draft.speakerId || value.voiceProfileId != draft.voiceProfileId)
                ) {
                    check(dao.updateSegmentVoiceAssignment(value.id, draft.speakerId, draft.voiceProfileId, now) == 1) {
                        "Could not update the planned segment voice assignment."
                    }
                    value = value.copy(speakerId = draft.speakerId, voiceProfileId = draft.voiceProfileId, updatedAt = now)
                }
                resolved[draft.stableKey] = value
            }
        }
        if (missing.isNotEmpty()) dao.insertSegmentsIfAbsent(missing)
        drafts.forEach { draft ->
            if (draft.stableKey !in resolved) {
                resolved[draft.stableKey] = dao.segmentByStableKey(projectId, draft.stableKey)
                    ?: error("Could not persist speech segment checkpoint.")
            }
        }
        drafts.map { resolved.getValue(it.stableKey) }
    }

    /** Routes every existing planned segment through the one narrator profile. Audio made with a different profile is invalidated for safe regeneration. */
    suspend fun enforceSingleNarratorVoice(
        projectId: String,
        narratorId: String,
        profileId: String,
    ): Int = database.withTransaction {
        val narrator = dao.castMember(narratorId) ?: error("Unknown narrator.")
        require(narrator.projectId == projectId && narrator.castRole == "narrator") {
            "The selected voice owner is not this project's narrator."
        }
        val profile = dao.voiceProfile(profileId) ?: error("Narrator voice profile is missing.")
        require(profile.projectId == projectId && profile.status == "ready") {
            "The narrator voice profile is not ready for this project."
        }
        val changed = dao.enforceProjectNarratorVoice(
            projectId, narratorId, profileId, System.currentTimeMillis(),
        )
        if (changed > 0) {
            event(projectId, "single_narrator_enforced", "Routed $changed existing segment(s) through the single narrator voice; incompatible audio was marked for regeneration.")
        }
        changed
    }

    suspend fun enqueueJob(job: GeneratorJobEntity): GeneratorJobEntity = database.withTransaction {
        require(dao.project(job.projectId) != null) { "Unknown project" }
        val existing = dao.jobByIdempotencyKey(job.projectId, job.idempotencyKey)
        if (existing != null) return@withTransaction existing
        dao.insertJobIfAbsent(job)
        val persisted = dao.jobByIdempotencyKey(job.projectId, job.idempotencyKey)
            ?: error("Could not persist job checkpoint")
        if (persisted.id == job.id) event(job.projectId, "job_queued", "Queued ${job.operation}.", job.id)
        persisted
    }

    suspend fun recordJobResult(jobId: String, status: String, remoteRunId: Long? = null, error: String? = null) {
        require(status in setOf("queued", "running", "succeeded", "failed", "cancelled", "awaiting_result", "result_saved"))
        database.withTransaction {
            val job = dao.job(jobId) ?: kotlin.error("Unknown job")
            val safeError = error?.let { com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(it).take(2_000) }
            dao.updateJob(jobId, status, remoteRunId, safeError, System.currentTimeMillis())
            event(job.projectId, "job_$status", safeError ?: "Job status changed to $status.", jobId, job.segmentId)
        }
    }

    suspend fun appendEvent(projectId: String, type: String, message: String, jobId: String? = null, segmentId: String? = null) {
        require(dao.project(projectId) != null) { "Unknown project" }
        event(projectId, type, message, jobId, segmentId)
    }

    private suspend fun event(
        projectId: String,
        type: String,
        message: String,
        jobId: String? = null,
        segmentId: String? = null,
    ) {
        dao.appendEvent(
            GeneratorEventEntity(
                id = UUID.randomUUID().toString(),
                projectId = projectId,
                jobId = jobId,
                segmentId = segmentId,
                level = "info",
                eventType = type,
                message = com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(message).take(2_000),
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    private fun stableId(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
