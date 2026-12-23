package com.example.readalong.data.epub

import com.example.readalong.data.local.ImportedEpubTimedBlockStart
import org.junit.Assert.assertEquals
import org.junit.Test

class EpubChaptersTest {
    @Test
    fun timedChapterIndexHandlesTenThousandChaptersInOrdinalOrder() {
        val count = 10_000
        val navigation = (0 until count).map { index -> (index * 2) to "Chapter ${index + 1}" }
        val timedBlocks = (0 until count).map { index ->
            ImportedEpubTimedBlockStart(index * 2, index * 1_500L)
        }

        val chapters = epubChaptersFromTimedStarts(navigation, timedBlocks)

        assertEquals(count, chapters.size)
        assertEquals("Chapter 1", chapters.first().title)
        assertEquals(0L, chapters.first().startMs)
        assertEquals("Chapter 10000", chapters.last().title)
        assertEquals(14_998_500L, chapters.last().startMs)
    }

    @Test
    fun chapterWithoutTimedBlocksRemainsUnmatched() {
        val chapters = epubChaptersFromTimedStarts(
            listOf(0 to "Front matter", 10 to "Chapter 1"),
            listOf(ImportedEpubTimedBlockStart(12, 5_000L)),
        )

        assertEquals(-1L, chapters[0].startMs)
        assertEquals(5_000L, chapters[1].startMs)
    }
}
