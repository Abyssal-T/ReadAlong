package com.example.readalong.data.generator

import java.text.Normalizer

data class GeneratorSourceContinuationCursor(
    val chapterOrdinal: Int,
    val startBlockOffset: Int,
    val startCharOffset: Int,
    val matchedWords: Int,
    val continuesInsideChapter: Boolean,
)

/**
 * Finds the final spoken words of the source audiobook in the EPUB using bounded transcript
 * and chapter pages. Ambiguous or weak matches fail closed: the app never guesses and duplicates
 * previously narrated text.
 */
class GeneratorSourceEndpointMatcher(
    private val repository: GeneratorRepository,
    private val chapterReader: GeneratorChapterReader,
    private val chapterPageSize: Int = 100,
    private val blockPageSize: Int = 100,
) {
    private data class Token(val value: String, val blockOffset: Int, val charEnd: Int)
    private data class Match(val chapterOrdinal: Int, val blockOffset: Int, val charEnd: Int)

    suspend fun find(projectId: String): GeneratorSourceContinuationCursor {
        val transcriptCount = repository.getSourceTranscriptCount(projectId)
        require(transcriptCount > 0) {
            "I couldn't transcribe the end of your original audiobook, so I won't risk repeating chapters."
        }
        val transcriptStart = (transcriptCount - 12).coerceAtLeast(0)
        val transcriptRows = repository.getSourceTranscriptPage(
            projectId, transcriptStart, transcriptCount - transcriptStart,
        )
        val transcriptWords = transcriptRows.flatMap { tokenize(it.text).map { token -> token.value } }
        require(transcriptWords.size >= 8) {
            "There isn't enough clear speech at the end of the original audiobook to match it safely to the EPUB."
        }
        val phrase = transcriptWords.takeLast(12)
        val chapterCount = repository.getChapterCount(projectId)
        require(chapterCount > 0) { "This EPUB has no indexed chapters." }
        var matches = 0
        var lastMatch: Match? = null
        var chapterOffset = 0
        while (chapterOffset < chapterCount) {
            val chapters = repository.getChapterPage(projectId, chapterOffset, chapterPageSize)
            require(chapters.isNotEmpty()) { "Chapter paging ended unexpectedly while locating the audiobook ending." }
            for (chapter in chapters) {
                val window = ArrayDeque<Token>()
                var blockOffset = 0
                val blockCount = chapter.sourceEnd - chapter.sourceStart
                while (blockOffset < blockCount) {
                    val blocks = chapterReader.readPage(projectId, chapter.id, blockOffset, blockPageSize)
                    require(blocks.isNotEmpty()) { "EPUB text is missing while locating the audiobook ending." }
                    for (block in blocks) {
                        for (token in tokenize(block.text)) {
                            window.addLast(Token(token.value, blockOffset, token.charEnd))
                            while (window.size > phrase.size) window.removeFirst()
                            if (window.size == phrase.size && window.map { it.value } == phrase) {
                                matches++
                                lastMatch = Match(chapter.ordinal, window.last().blockOffset, window.last().charEnd)
                                if (matches > 1) {
                                    error("The audiobook's final spoken phrase appears more than once in this EPUB. I stopped rather than risk continuing from the wrong place.")
                                }
                            }
                        }
                        blockOffset++
                    }
                }
            }
            chapterOffset += chapters.size
        }
        val match = lastMatch ?: error(
            "I couldn't confidently match the final words of your original audiobook to this EPUB. Nothing was generated, to avoid repeating existing narration."
        )
        val chapter = repository.getChapterPage(projectId, match.chapterOrdinal, 1).singleOrNull()
            ?: error("The matched EPUB chapter could not be reopened.")
        val hasRemainder = hasNonWhitespaceAfter(
            projectId, chapter.id, match.blockOffset, match.charEnd,
            chapter.sourceEnd - chapter.sourceStart,
        )
        return if (hasRemainder) {
            GeneratorSourceContinuationCursor(
                chapter.ordinal, match.blockOffset, match.charEnd, phrase.size, true,
            )
        } else {
            val next = chapter.ordinal + 1
            GeneratorSourceContinuationCursor(next, 0, 0, phrase.size, false)
        }
    }

    private suspend fun hasNonWhitespaceAfter(
        projectId: String,
        chapterId: String,
        startBlockOffset: Int,
        startCharOffset: Int,
        blockCount: Int,
    ): Boolean {
        var offset = startBlockOffset
        while (offset < blockCount) {
            val page = chapterReader.readPage(projectId, chapterId, offset, blockPageSize)
            if (page.isEmpty()) break
            for (block in page) {
                val start = if (offset == startBlockOffset) startCharOffset else 0
                if (block.text.drop(start).any { !it.isWhitespace() }) return true
                offset++
            }
        }
        return false
    }

    private data class Word(val value: String, val charEnd: Int)

    private fun tokenize(text: String): List<Word> {
        val regex = Regex("[\\p{L}\\p{N}]+")
        return regex.findAll(text).map { match ->
            val normalized = Normalizer.normalize(match.value, Normalizer.Form.NFKC)
                .lowercase()
            Word(normalized, match.range.last + 1)
        }.toList()
    }
}
