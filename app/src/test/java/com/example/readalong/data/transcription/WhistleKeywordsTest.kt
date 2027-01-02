package com.example.readalong.data.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhistleKeywordsTest {
    @Test fun extractsDistinctiveNamesFromChapterHeadings() {
        val result = WhistleKeywords.fromHeadings(listOf(
            "Chapter 1",
            "The Forgotten Shore",
            "A Meeting with Cassia Blackthorn",
            "The Forgotten Shore"
        ))
        assertTrue(result.contains("Forgotten Shore"))
        assertTrue(result.contains("Cassia Blackthorn"))
        assertTrue(result.contains("Cassia"))
        assertEquals(result.lineSequence().toList().distinct(), result.lineSequence().toList())
    }

    @Test fun emptyOrGenericHeadingsDoNotCreateBias() {
        assertEquals("", WhistleKeywords.fromHeadings(listOf("Chapter 1", "Part 2", "123", "")))
    }

    @Test fun keywordListIsBoundedAndNewlineSeparated() {
        val headings = (1..200).map { "The Ancient Kingdom $it" }
        val result = WhistleKeywords.fromHeadings(headings, limit = 12)
        assertTrue(result.lineSequence().count() <= 12)
        assertTrue(result.length <= 12 * 48 + 12)
        assertTrue(!result.contains("\\n"))
    }
}
