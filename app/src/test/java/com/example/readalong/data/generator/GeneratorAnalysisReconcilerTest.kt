package com.example.readalong.data.generator

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratorAnalysisReconcilerTest {
    @Test fun matchingResultsProduceAgreement() {
        val cloud = """
            {"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai","is_character":true,"aliases":["K"]}],"dialogue":[{"quote":"Hello there","speaker_name":"Kai"}]}
        """.trimIndent()
        val local = """
            {"chapter_id":"chapter-1","entities":[{"canonical_name":"kai","is_character":true,"aliases":["k"]}],"dialogue":[{"quote":" hello   there ","speaker_name":"KAI"}]}
        """.trimIndent()

        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        assertEquals("agreement", result.getString("status"))
        assertEquals(0, result.getInt("discrepancy_count"))
    }

    @Test fun conflictingSpeakerIsFlaggedAndNotSilentlyResolved() {
        val cloud = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Kai"}]}"""
        val local = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Mira"}]}"""

        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        assertEquals("needs_review", result.getString("status"))
        val issue = result.getJSONArray("discrepancies").getJSONObject(0)
        assertEquals("speaker_conflict", issue.getString("type"))
        assertEquals("needs_review", issue.getString("resolution"))
        assertEquals("Kai", issue.getString("cloud_value"))
        assertEquals("Mira", issue.getString("local_value"))
    }

    @Test fun providerOnlyCharactersAndAliasesAreFlagged() {
        val cloud = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai","is_character":true,"aliases":["K"]}]}"""
        val local = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai","is_character":true,"aliases":["Captain"]},{"canonical_name":"Mira","is_character":true}]}"""

        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        val types = (0 until result.getJSONArray("discrepancies").length()).map {
            result.getJSONArray("discrepancies").getJSONObject(it).getString("type")
        }.toSet()
        assertTrue(types.contains("alias_conflict"))
        assertTrue(types.contains("entity_only_local"))
    }

    @Test fun resultsForDifferentChaptersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorAnalysisReconciler.compare(
                """{"chapter_id":"chapter-1"}""",
                """{"chapter_id":"chapter-2"}""",
            )
        }
    }
}
