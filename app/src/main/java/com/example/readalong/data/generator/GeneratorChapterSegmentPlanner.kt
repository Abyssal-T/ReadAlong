package com.example.readalong.data.generator

import org.json.JSONObject

data class GeneratorChapterPlanResult(
    val chapterId: String,
    val createdOrReusedSegments: Int,
    val narratorSegments: Int,
    val dialogueSegments: Int,
    val unresolvedDialogueQuotes: Int,
)

/**
 * Converts a bounded imported-EPUB page at a time into durable speech segments. Voice routing is selected by the project mode: one narrator for all text, or saved per-character
 * profiles for attributed dialogue with a separate narrator for prose. Quote matching preserves
 * source boundaries and reading order.
 */
class GeneratorChapterSegmentPlanner(
    private val repository: GeneratorRepository,
    private val chapterReader: GeneratorChapterReader,
    private val pageSize: Int = 100,
    private val maxSegmentCharacters: Int = 1_800,
    private val audioStore: GeneratorAudioStore? = null,
) {
    init {
        require(pageSize in 1..200)
        require(maxSegmentCharacters in 200..2_000)
    }

    /**
     * Plans every analyzed chapter while emitting each result immediately. Large books can use
     * this API to update progress or persist summaries without retaining 10,000 result objects.
     */
    suspend fun planProjectEach(
        projectId: String,
        onChapterPlanned: suspend (GeneratorChapterPlanResult) -> Unit,
    ): Int {
        val chapterCount = repository.getChapterCount(projectId)
        require(chapterCount > 0) { "This project has no indexed chapters." }
        var plannedCount = 0
        var offset = 0
        while (offset < chapterCount) {
            val page = repository.getChapterPage(projectId, offset)
            require(page.isNotEmpty()) { "Indexed chapter page is unexpectedly empty." }
            for (chapter in page) {
                val complete = chapter.analysisJson?.let { JSONObject(it).optBoolean("complete") } == true
                if (complete) {
                    onChapterPlanned(planChapter(projectId, chapter.id))
                    plannedCount++
                }
            }
            offset += page.size
        }
        require(plannedCount > 0) { "Analyze at least one chapter before planning speech." }
        return plannedCount
    }

    /** Compatibility collector for callers that explicitly need the complete result list. */
    suspend fun planProject(projectId: String): List<GeneratorChapterPlanResult> {
        val results = ArrayList<GeneratorChapterPlanResult>()
        planProjectEach(projectId) { results += it }
        return results
    }


    /**
     * Plans narration from an exact source-EPUB cursor. Used when the source audiobook ends
     * partway through a chapter; all generated text starts strictly after the matched final word.
     * It intentionally does not require chapter analysis because this project uses one narrator.
     */
    suspend fun planChapterFromCursor(
        projectId: String,
        chapterId: String,
        startBlockOffset: Int = 0,
        startCharOffset: Int = 0,
        characterVoices: Boolean = false,
    ): GeneratorChapterPlanResult {
        val chapter = repository.getChapter(chapterId) ?: error("Unknown chapter.")
        require(chapter.projectId == projectId) { "Chapter belongs to another project." }
        val blockCount = chapter.sourceEnd - chapter.sourceStart
        require(startBlockOffset in 0..blockCount && startCharOffset >= 0) {
            "The source-audio continuation cursor is outside this chapter."
        }
        val narrator = repository.getCastMembers(projectId).firstOrNull { it.castRole == "narrator" }
            ?: error("The recovered narrator profile is missing.")
        require(!narrator.voiceProfileId.isNullOrBlank()) { "The recovered narrator voice is not ready." }

        // The original audiobook already contains everything before this cursor. Remove those
        // old planned/generated segments so they cannot be synthesized or appended a second time.
        val cursorBlockOrdinal = chapter.sourceStart + startBlockOffset
        val coveredSegments = repository.getChapterSegments(projectId, chapterId).filter { segment ->
            val suffix = segment.stableKey.removePrefix("$chapterId:")
            if (suffix == segment.stableKey) {
                true
            } else {
                val parts = suffix.split(':')
                val blockOrdinal = parts.getOrNull(0)?.toIntOrNull()
                val charStart = parts.getOrNull(1)?.toIntOrNull()
                val charEnd = parts.getOrNull(2)?.toIntOrNull()
                blockOrdinal == null || charStart == null || charEnd == null ||
                    blockOrdinal < cursorBlockOrdinal ||
                    (blockOrdinal == cursorBlockOrdinal && charStart < startCharOffset)
            }
        }
        if (coveredSegments.isNotEmpty()) {
            coveredSegments.filter { it.audioPath != null }.forEach { segment ->
                check(audioStore != null) {
                    "Cannot safely prune source-covered audio without the local audio store."
                }
                audioStore.deleteSegmentAudio(segment.id)
            }
            repository.deleteSegments(coveredSegments.map { it.id })
        }

        val castMembers = repository.getCastMembers(projectId)
        val castById = castMembers.associateBy { it.id }
        val knownSpeakerIds = castMembers.filter { it.castRole != "narrator" }.map { it.id }.toSet()
        var blockOffset = startBlockOffset
        var ordinal = 0
        var narratorCount = 0
        val pending = ArrayList<GeneratorSegmentDraft>(GeneratorRepository.DEFAULT_PAGE_SIZE)
        suspend fun flush() {
            if (pending.isEmpty()) return
            ensureSegmentsBatch(projectId, chapterId, pending)
            pending.clear()
        }
        while (blockOffset < blockCount) {
            val page = chapterReader.readPage(projectId, chapterId, blockOffset, pageSize)
            if (page.isEmpty()) break
            for (block in page) {
                val localStart = if (blockOffset == startBlockOffset) startCharOffset else 0
                require(localStart <= block.text.length) { "Continuation character offset is outside its EPUB block." }
                val source = block.text.substring(localStart)
                for (piece in splitBounded(source, localStart, maxSegmentCharacters)) {
                    if (piece.text.isBlank()) continue
                    pending += GeneratorSegmentDraft(
                        stableKey = "${chapterId}:${block.ordinal}:${piece.start}:${piece.end}",
                        ordinal = ordinal++,
                        sourceText = piece.text,
                        speakerId = resolveSpeakerForText(chapter.analysisJson, piece.text, knownSpeakerIds),
                        voiceProfileId = if (characterVoices) {
                            val speakerId = resolveSpeakerForText(chapter.analysisJson, piece.text, knownSpeakerIds)
                            speakerId?.let { castById[it]?.voiceProfileId }?.takeIf { !it.isNullOrBlank() }
                                ?: narrator.voiceProfileId
                        } else narrator.voiceProfileId,
                    )
                    narratorCount++
                    if (pending.size >= GeneratorRepository.DEFAULT_PAGE_SIZE) flush()
                }
                blockOffset++
            }
        }
        flush()
        return GeneratorChapterPlanResult(chapterId, ordinal, narratorCount, 0, 0)
    }

    suspend fun planChapter(projectId: String, chapterId: String, characterVoices: Boolean = false): GeneratorChapterPlanResult {
        val chapter = repository.getChapter(chapterId) ?: error("Unknown chapter.")
        require(chapter.projectId == projectId) { "Chapter belongs to another project." }
        val analysis = chapter.analysisJson?.let(::JSONObject)
            ?: error("Analyze this chapter before planning its speaker segments.")
        require(analysis.optBoolean("complete")) {
            "Chapter analysis is not complete yet. Continue analysis before planning speech."
        }
        val cast = repository.getCastMembers(projectId)
        val castById = cast.associateBy { it.id }
        val dialogueRecords = buildList {
            val chunks = analysis.optJSONArray("chunks")
            if (chunks != null) {
                for (chunkIndex in 0 until chunks.length()) {
                    val dialogue = chunks.optJSONObject(chunkIndex)?.optJSONArray("dialogue") ?: continue
                    for (dialogueIndex in 0 until dialogue.length()) {
                        dialogue.optJSONObject(dialogueIndex)?.let(::add)
                    }
                }
            } else {
                val dialogue = analysis.optJSONArray("dialogue")
                if (dialogue != null) {
                    for (index in 0 until dialogue.length()) dialogue.optJSONObject(index)?.let(::add)
                }
            }
        }
        val dialogueEntries = dialogueRecords.mapNotNull { item ->
            val speakerId = item.optString("resolved_speaker_id")
                .ifBlank { item.optString("matched_speaker_id") }
            val quote = item.optString("quote").trim()
            if (quote.isBlank()) null else DialogueQuote(quote, speakerId.takeIf { it in castById })
        }
        // Verify every analyzed quote against the original EPUB before writing any segments.
        // This prevents a stale/mismatched transcript from silently being folded into narration.
        val requiredQuoteCounts = dialogueEntries.groupingBy { normalizeQuote(it.text) }.eachCount()
        val foundQuoteCounts = mutableMapOf<String, Int>()
        var verifyOffset = 0
        val blockCount = chapter.sourceEnd - chapter.sourceStart
        while (verifyOffset < blockCount) {
            val page = chapterReader.readPage(projectId, chapterId, verifyOffset, pageSize)
            if (page.isEmpty()) break
            for (block in page) {
                locateDialogue(block.text, dialogueEntries).forEach { span ->
                    val key = normalizeQuote(span.quoteText)
                    foundQuoteCounts[key] = (foundQuoteCounts[key] ?: 0) + 1
                }
            }
            verifyOffset += page.size
        }
        val unmatchedQuotes = requiredQuoteCounts.filter { (quote, count) ->
            (foundQuoteCounts[quote] ?: 0) < count
        }
        require(unmatchedQuotes.isEmpty()) {
            "${unmatchedQuotes.values.sum()} analyzed dialogue passage(s) could not be matched to the imported EPUB text. Recheck the source alignment before planning."
        }

        val narrator = cast.firstOrNull { it.castRole == "narrator" }
            ?: repository.ensureProvisionalCastMember(projectId, "Narrator", "Narration voice.").also { created ->
                repository.updateCastIdentity(
                    created.id, created.displayName, emptyList(), created.notes,
                    created.identityLocked, "narrator",
                )
            }
        var pageOffset = 0
        var ordinal = 0
        var narratorCount = 0
        var dialogueCount = 0
        val pendingSegments = ArrayList<GeneratorSegmentDraft>(GeneratorRepository.DEFAULT_PAGE_SIZE)
        suspend fun flushPendingSegments() {
            if (pendingSegments.isEmpty()) return
            ensureSegmentsBatch(projectId, chapterId, pendingSegments)
            pendingSegments.clear()
        }
        while (pageOffset < blockCount) {
            val page = chapterReader.readPage(projectId, chapterId, pageOffset, pageSize)
            if (page.isEmpty()) break
            for (block in page) {
                val spans = locateDialogue(block.text, dialogueEntries)
                val planned = buildSpans(block.text, spans, narrator.id)
                for (span in planned) {
                    // Character attribution remains attached to the segment; the selected mode chooses its voice profile.
                    val attributedSpeakerId = span.speakerId?.takeIf { it != narrator.id }
                    val pieces = splitBounded(span.text, span.sourceStart, maxSegmentCharacters)
                    for (piece in pieces) {
                        if (piece.text.isBlank()) continue
                        val stableKey = "${chapterId}:${block.ordinal}:${piece.start}:${piece.end}"
                        pendingSegments += GeneratorSegmentDraft(
                            stableKey = stableKey,
                            ordinal = ordinal++,
                            sourceText = piece.text,
                            speakerId = attributedSpeakerId,
                            voiceProfileId = if (characterVoices && attributedSpeakerId != null) {
                                castById[attributedSpeakerId]?.voiceProfileId?.takeIf { !it.isNullOrBlank() }
                                    ?: narrator.voiceProfileId
                            } else narrator.voiceProfileId,
                        )
                        if (pendingSegments.size >= GeneratorRepository.DEFAULT_PAGE_SIZE) flushPendingSegments()
                        if (attributedSpeakerId == null) narratorCount++ else dialogueCount++
                    }
                }
            }
            pageOffset += page.size
        }
        flushPendingSegments()
        return GeneratorChapterPlanResult(
            chapterId = chapterId,
            createdOrReusedSegments = ordinal,
            narratorSegments = narratorCount,
            dialogueSegments = dialogueCount,
            unresolvedDialogueQuotes = 0,
        )
    }

    private data class DialogueQuote(val text: String, val speakerId: String?)
    private data class Span(val start: Int, val end: Int, val speakerId: String?, val quoteText: String)
    private data class TextSpan(val text: String, val sourceStart: Int, val speakerId: String?)
    private data class Piece(val text: String, val start: Int, val end: Int)

    private suspend fun ensureSegmentsBatch(
        projectId: String,
        chapterId: String,
        drafts: List<GeneratorSegmentDraft>,
    ): List<GeneratorSegmentEntity> {
        val existing = repository.getChapterSegments(projectId, chapterId)
        val existingByStableKey = existing.associateBy { it.stableKey }
        val changedAudio = drafts.mapNotNull { draft ->
            (existingByStableKey[draft.stableKey] ?: existing.firstOrNull { segment ->
                draft.stableKey.startsWith(segment.stableKey) || segment.stableKey.startsWith(draft.stableKey)
            })?.takeIf { segment ->
                segment.audioPath != null &&
                    (segment.speakerId != draft.speakerId || segment.voiceProfileId != draft.voiceProfileId)
            }
        }.distinctBy { it.id }
        changedAudio.forEach { segment ->
            check(audioStore != null) {
                "Cannot safely replace audio after story attribution changes without the local audio store."
            }
            audioStore.deleteSegmentAudio(segment.id)
        }
        return repository.ensureSegmentsBatch(projectId, chapterId, drafts)
    }

    private fun normalizeQuote(value: String): String =
        value.trim().trim('"', '“', '”', '‘', '’', '\'').lowercase()

    /** Resolve only a speaker explicitly attributed by chapter analysis; voice cloning stays single-narrator. */
    private fun resolveSpeakerForText(
        analysisJson: String?,
        segmentText: String,
        knownSpeakerIds: Set<String>,
    ): String? {
        if (analysisJson.isNullOrBlank() || knownSpeakerIds.isEmpty()) return null
        val analysis = runCatching { JSONObject(analysisJson) }.getOrNull() ?: return null
        val records = analysis.optJSONArray("chunks")
        val dialogueRecords = buildList {
            if (records != null) {
                for (index in 0 until records.length()) {
                    val dialogue = records.optJSONObject(index)?.optJSONArray("dialogue") ?: continue
                    for (dialogueIndex in 0 until dialogue.length()) {
                        dialogue.optJSONObject(dialogueIndex)?.let(::add)
                    }
                }
            } else {
                val dialogue = analysis.optJSONArray("dialogue")
                if (dialogue != null) {
                    for (index in 0 until dialogue.length()) dialogue.optJSONObject(index)?.let(::add)
                }
            }
        }
        val normalizedText = normalizeQuote(segmentText)
        val speakers = dialogueRecords.mapNotNull { record ->
            val quote = normalizeQuote(record.optString("quote"))
            if (quote.isBlank() || !normalizedText.contains(quote)) return@mapNotNull null
            record.optString("resolved_speaker_id")
                .ifBlank { record.optString("matched_speaker_id") }
                .takeIf { it in knownSpeakerIds }
        }.distinct()
        return speakers.singleOrNull()
    }

    private fun locateDialogue(text: String, entries: List<DialogueQuote>): List<Span> {
        if (text.isEmpty() || entries.isEmpty()) return emptyList()
        val found = mutableListOf<Span>()
        entries.forEach { entry ->
            val quote = entry.text.trim().trim('"', '“', '”', '‘', '’', '\'')
            if (quote.isBlank()) return@forEach
            var from = 0
            while (from < text.length) {
                val start = text.indexOf(quote, startIndex = from, ignoreCase = true)
                if (start < 0) break
                val end = start + quote.length
                if (found.none { start < it.end && end > it.start }) {
                    // One analysis record represents one utterance occurrence. Assigning every
                    // repeated copy to the first speaker corrupts identity when different
                    // characters use the same wording later in the chapter.
                    found += Span(start, end, entry.speakerId, quote)
                    break
                }
                from = end
            }
        }
        return found.sortedBy { it.start }
    }

    private fun buildSpans(text: String, dialogue: List<Span>, narratorId: String): List<TextSpan> {
        if (dialogue.isEmpty()) return listOf(TextSpan(text, 0, narratorId))
        val result = mutableListOf<TextSpan>()
        var cursor = 0
        dialogue.forEach { span ->
            if (span.start > cursor) {
                result += TextSpan(text.substring(cursor, span.start), cursor, narratorId)
            }
            result += TextSpan(text.substring(span.start, span.end), span.start, span.speakerId)
            cursor = span.end
        }
        if (cursor < text.length) result += TextSpan(text.substring(cursor), cursor, narratorId)
        return result
    }

    private fun splitBounded(text: String, sourceOffset: Int, maximum: Int): List<Piece> {
        val pieces = mutableListOf<Piece>()
        var cursor = 0
        while (cursor < text.length) {
            while (cursor < text.length && text[cursor].isWhitespace()) cursor++
            if (cursor >= text.length) break
            val limit = minOf(cursor + maximum, text.length)
            var cut = if (limit == text.length) limit else {
                val punctuation = text.lastIndexOfAny(charArrayOf('.', '?', '!', ';', ':', '\n'), limit - 1)
                if (punctuation >= cursor + maximum / 2) punctuation + 1
                else {
                    val whitespace = text.lastIndexOf(' ', limit - 1)
                    if (whitespace > cursor) whitespace else limit
                }
            }
            if (cut <= cursor) cut = limit
            var end = cut
            while (end > cursor && text[end - 1].isWhitespace()) end--
            if (end > cursor) {
                pieces += Piece(text.substring(cursor, end), sourceOffset + cursor, sourceOffset + end)
            }
            cursor = cut.coerceAtLeast(cursor + 1)
        }
        return pieces
    }
}
