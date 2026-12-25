package com.example.readalong.data.generator

import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class GeneratorSpeakerCharacterMatch(
    val detectedSpeakerId: String,
    val castMemberId: String,
    val matchedUtterances: Int,
    val confidence: Double,
)

data class GeneratorCharacterMatchResult(
    val matches: List<GeneratorSpeakerCharacterMatch>,
    val unresolvedSpeakerIds: List<String>,
    val checkedDialogue: Int,
)

/**
 * Aligns diarized ASR sentences to the already-validated, ordered EPUB dialogue occurrences.
 * It uses a monotonic audio cursor and bounded pages/windows; narration and uncertain matches are
 * skipped rather than forcing a character identity.
 */
class GeneratorSourceCharacterMatcher(
    private val repository: GeneratorRepository,
    private val onProgress: suspend (String) -> Unit = {},
) {
    suspend fun match(projectId: String): GeneratorCharacterMatchResult =
        withContext(Dispatchers.Default) { matchInternal(projectId) }

    private suspend fun matchInternal(projectId: String): GeneratorCharacterMatchResult {
        val transcriptCount = repository.getSourceTranscriptCount(projectId)
        require(transcriptCount > 0) { "Transcribe the source audiobook before matching characters." }
        val cast = repository.getCastMembers(projectId).associateBy { it.id }
        require(cast.isNotEmpty()) { "Analyze the EPUB chapters first so character identities exist." }
        val chapterCount = repository.getChapterCount(projectId)
        val emptyChapterSkip = (transcriptCount / chapterCount.coerceAtLeast(1) / 2).coerceIn(1, 500)
        val votes = linkedMapOf<String, MutableMap<String, Int>>()
        var audioCursor = 0
        var checked = 0
        val transcriptPages = linkedMapOf<Int, List<GeneratorSourceTranscriptEntity>>()

        suspend fun transcriptAt(index: Int): GeneratorSourceTranscriptEntity? {
            if (index !in 0 until transcriptCount) return null
            val pageIndex = index / PAGE_SIZE
            val page = transcriptPages[pageIndex] ?: repository.getSourceTranscriptPage(
                projectId, pageIndex * PAGE_SIZE, PAGE_SIZE,
            ).also {
                transcriptPages[pageIndex] = it
                while (transcriptPages.size > 3) transcriptPages.remove(transcriptPages.keys.first())
            }
            return page.getOrNull(index - pageIndex * PAGE_SIZE)
        }

        var chapterOffset = 0
        while (chapterOffset < chapterCount) {
            val chapters = repository.getChapterPage(projectId, chapterOffset, CHAPTER_PAGE_SIZE)
            if (chapters.isEmpty()) break
            for (chapter in chapters) {
                val chapterCursorStart = audioCursor
                var matchedInChapter = false
                val analysis = chapter.analysisJson?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (analysis == null || !analysis.optBoolean("complete")) {
                    audioCursor = minOf(transcriptCount, audioCursor + emptyChapterSkip)
                    continue
                }
                val dialogue = analysis.optJSONArray("dialogue") ?: JSONArray()
                for (dialogueIndex in 0 until dialogue.length()) {
                    val row = dialogue.optJSONObject(dialogueIndex) ?: continue
                    val castId = row.optString("resolved_speaker_id")
                        .ifBlank { row.optString("matched_speaker_id") }
                    if (castId !in cast || cast[castId]?.castRole == "narrator") continue
                    val quoteTokens = tokens(row.optString("quote"))
                    if (quoteTokens.size < MIN_QUOTE_WORDS) continue
                    checked++

                    var bestScore = 0.0
                    var bestIndex = -1
                    var bestLength = 0
                    val searchEnd = minOf(transcriptCount, audioCursor + SEARCH_AHEAD)
                    for (candidateStart in audioCursor until searchEnd) {
                        val joined = StringBuilder()
                        var candidateSpeaker: String? = null
                        for (length in 1..MAX_JOINED_TRANSCRIPTS) {
                            val item = transcriptAt(candidateStart + length - 1) ?: break
                            if (item.speakerId.isNullOrBlank()) break
                            if (candidateSpeaker == null) candidateSpeaker = item.speakerId
                            else if (candidateSpeaker != item.speakerId) break
                            if (joined.isNotEmpty()) joined.append(' ')
                            joined.append(item.text)
                            val score = similarity(quoteTokens, tokens(joined.toString()))
                            if (score > bestScore) {
                                bestScore = score
                                bestIndex = candidateStart
                                bestLength = length
                            }
                        }
                    }
                    if (bestIndex >= 0 && bestScore >= MIN_MATCH_SCORE) {
                        val matched = transcriptAt(bestIndex)
                        val sourceSpeaker = matched?.speakerId
                        if (!sourceSpeaker.isNullOrBlank()) {
                            val perSpeaker = votes.getOrPut(sourceSpeaker) { linkedMapOf() }
                            perSpeaker[castId] = (perSpeaker[castId] ?: 0) + 1
                        }
                        audioCursor = bestIndex + bestLength
                        matchedInChapter = true
                    }
                }
                if (!matchedInChapter && audioCursor == chapterCursorStart) {
                    audioCursor = minOf(transcriptCount, audioCursor + emptyChapterSkip)
                }
            }
            chapterOffset += chapters.size
            onProgress("Checked $checked dialogue lines · chapter $chapterOffset of $chapterCount")
        }

        val allSpeakerIds = buildSet {
            var offset = 0
            while (offset < transcriptCount) {
                val page = repository.getSourceTranscriptPage(projectId, offset, PAGE_SIZE)
                page.mapNotNullTo(this) { it.speakerId }
                offset += page.size
                if (page.isEmpty()) break
            }
        }
        val matches = votes.mapNotNull { (speakerId, counts) ->
            val ranked = counts.entries.sortedByDescending { it.value }
            val winner = ranked.firstOrNull() ?: return@mapNotNull null
            val total = ranked.sumOf { it.value }
            val confidence = winner.value.toDouble() / total.coerceAtLeast(1)
            if (winner.value < MIN_REPEATED_MATCHES || confidence < MIN_WIN_RATIO) null
            else GeneratorSpeakerCharacterMatch(speakerId, winner.key, winner.value, confidence)
        }
        val resolved = matches.map { it.detectedSpeakerId }.toSet()
        return GeneratorCharacterMatchResult(
            matches = matches,
            unresolvedSpeakerIds = allSpeakerIds.filterNot { it in resolved }.sorted(),
            checkedDialogue = checked,
        )
    }

    fun checkpointMap(result: GeneratorCharacterMatchResult): JSONObject = JSONObject().apply {
        result.matches.forEach { match ->
            put(match.detectedSpeakerId, JSONObject()
                .put("cast_member_id", match.castMemberId)
                .put("matched_utterances", match.matchedUtterances)
                .put("confidence", match.confidence))
        }
    }

    private fun tokens(value: String): List<String> =
        value.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }

    private fun similarity(left: List<String>, right: List<String>): Double {
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val a = left.toSet()
        val b = right.toSet()
        val overlap = a.intersect(b).size
        val dice = 2.0 * overlap / (a.size + b.size)
        val length = minOf(a.size, b.size).toDouble() / maxOf(a.size, b.size)
        return dice * (0.75 + 0.25 * length)
    }

    companion object {
        private const val PAGE_SIZE = 200
        private const val CHAPTER_PAGE_SIZE = 10
        private const val SEARCH_AHEAD = 128
        private const val MAX_JOINED_TRANSCRIPTS = 3
        private const val MIN_QUOTE_WORDS = 4
        private const val MIN_MATCH_SCORE = 0.70
        private const val MIN_REPEATED_MATCHES = 2
        private const val MIN_WIN_RATIO = 0.75
    }
}
