package com.example.readalong.domain.alignment

import com.example.readalong.domain.epub.EpubBlock
import com.example.readalong.domain.model.TranscriptSegment
import com.example.readalong.domain.model.TranscriptWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubAlignerWordTimingTest {
    @Test fun preservesActualRecognizerWordTimesInsteadOfSpreadingSegmentDuration() {
        val text = "The quick brown fox jumps."
        val words = listOf(
            TranscriptWord("The", 0L, 170L, 0.99f),
            TranscriptWord("quick", 190L, 360L, 0.98f),
            TranscriptWord("brown", 390L, 610L, 0.97f),
            TranscriptWord("fox", 640L, 790L, 0.96f),
            TranscriptWord("jumps", 830L, 1_120L, 0.95f),
        )
        val result = EpubAligner().align(
            blocks = listOf(EpubBlock(ordinal = 0, spine = 0, href = "chapter.xhtml", text = text)),
            segments = listOf(
                TranscriptSegment(
                    id = "generated-segment-1",
                    bookId = "generated-book",
                    chapterId = "generated-chapter",
                    text = text,
                    startMs = 0L,
                    endMs = 1_500L,
                    words = words,
                    confidence = 0.97f,
                )
            ),
        )

        val aligned = result.blocks.single().words
        assertEquals(5, aligned.size)
        assertEquals(listOf(0L, 190L, 390L, 640L, 830L), aligned.map { it.startMs })
        assertEquals(listOf(170L, 360L, 610L, 790L, 1_120L), aligned.map { it.endMs })
        assertEquals(text, aligned.joinToString(" ") { it.word } + ".")
        assertTrue(aligned.all { it.endMs > it.startMs && it.confidence > 0f })
    }
}
