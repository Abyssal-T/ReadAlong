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
        assertEquals("Kai", result.getJSONObject("cloud_result").getJSONArray("entities").getJSONObject(0).getString("canonical_name"))
        assertEquals("kai", result.getJSONObject("local_result").getJSONArray("entities").getJSONObject(0).getString("canonical_name"))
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

    @Test fun duplicateCharacterIdentitiesAreReported() {
        val cloud = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai"},{"canonical_name":"kai"}]}"""
        val local = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Mira"}]}"""
        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        val types = (0 until result.getJSONArray("discrepancies").length()).map {
            result.getJSONArray("discrepancies").getJSONObject(it).getString("type")
        }
        assertTrue(types.contains("duplicate_entity_cloud"))
    }

    @Test fun repeatedIdenticalUtterancesAreNotMistakenForDuplicateRecords() {
        val cloud = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Kai"},{"quote":"Stop!","speaker_name":"Mira"}]}"""
        val local = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Kai"},{"quote":"Stop!","speaker_name":"Mira"}]}"""
        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        assertEquals("agreement", result.getString("status"))
        assertEquals(0, result.getInt("discrepancy_count"))
    }

    @Test fun repeatedIdenticalUtterancesAreComparedByOccurrenceOrder() {
        val cloud = """{"chapter_id":"chapter-1","dialogue":[{"quote":"I know.","speaker_name":"Mira"},{"quote":"I know.","speaker_name":"Kai"}]}"""
        val local = """{"chapter_id":"chapter-1","dialogue":[{"quote":"I know.","speaker_name":"Kai"},{"quote":"I know.","speaker_name":"Mira"}]}"""
        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        val rows = result.getJSONArray("discrepancies")
        val conflicts = (0 until rows.length()).map { rows.getJSONObject(it) }
            .filter { it.getString("type") == "speaker_conflict" }
        assertEquals(2, conflicts.size)
        assertTrue(conflicts.any { it.getString("cloud_value") == "Mira" && it.getString("local_value") == "Kai" })
        assertTrue(conflicts.any { it.getString("cloud_value") == "Kai" && it.getString("local_value") == "Mira" })
    }

    @Test fun largeProviderConfidenceDifferencesAreFlagged() {
        val cloud = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai","confidence":0.95}],"dialogue":[{"quote":"Wait","speaker_name":"Kai","confidence":0.92}]}"""
        val local = """{"chapter_id":"chapter-1","entities":[{"canonical_name":"Kai","confidence":0.40}],"dialogue":[{"quote":"Wait","speaker_name":"Kai","confidence":0.45}]}"""
        val result = GeneratorAnalysisReconciler.compare(cloud, local)
        val types = (0 until result.getJSONArray("discrepancies").length()).map {
            result.getJSONArray("discrepancies").getJSONObject(it).getString("type")
        }.toSet()
        assertTrue(types.contains("entity_confidence_conflict"))
        assertTrue(types.contains("dialogue_confidence_conflict"))
    }

    @Test fun discrepancyIdsRemainStableAcrossRetries() {
        val cloud = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Kai"}]}"""
        val local = """{"chapter_id":"chapter-1","dialogue":[{"quote":"Stop!","speaker_name":"Mira"}]}"""
        val first = GeneratorAnalysisReconciler.compare(cloud, local)
        val second = GeneratorAnalysisReconciler.compare(cloud, local)
        val firstId = first.getJSONArray("discrepancies").getJSONObject(0).getString("id")
        val secondId = second.getJSONArray("discrepancies").getJSONObject(0).getString("id")
        assertEquals(firstId, secondId)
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
