package com.example.readalong.data.generator

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class GeneratorLocalAnalysisPromptsTest {
    private val chunk = JSONObject()
        .put("chunk_index", 0)
        .put("block_offset", 0)
        .put("char_offset", 0)
        .put("next_block_offset", 1)
        .put("next_char_offset", 0)
        .put("end_reached", true)

    @Test fun acceptsSchemaValidAnalysisWithVerbatimDialogue() {
        val raw = JSONObject()
            .put("chapter_id", "chapter-1")
            .put("entities", JSONArray().put(
                JSONObject()
                    .put("mention_text", "Mira")
                    .put("canonical_name", "Mira")
                    .put("is_character", true)
                    .put("is_possible_speaker", true)
                    .put("gender_presentation", "unknown")
                    .put("description_evidence", "Mira enters the room.")
                    .put("voice_notes", "Calm")
                    .put("confidence", 0.9)
            ))
            .put("dialogue", JSONArray().put(
                JSONObject()
                    .put("quote", "Stop right there.")
                    .put("speaker_name", "Mira")
                    .put("matched_speaker_id", "cast-mira")
                    .put("attribution_evidence", "The narration identifies Mira.")
                    .put("confidence", 0.9)
            ))
            .put("unresolved_references", JSONArray())
        val result = GeneratorLocalAnalysisPrompts.attachProvenance(
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(),
                "chapter-1",
                "Mira stepped forward. Stop right there. The room fell silent.",
                setOf("cast-mira"),
                chunk,
            ),
            "test-device-build",
        )
        assertEquals("chapter-1", result.getString("chapter_id"))
        assertEquals(1, result.getJSONArray("dialogue").length())
        assertEquals(0, result.getJSONObject("chunk").getInt("chunk_index"))
        assertEquals("local", result.getString("provider"))
        assertEquals("Local Qwen3", result.getJSONObject("provenance").getString("provider"))
        assertEquals(GeneratorLocalAnalysisEngine.CONTEXT_TOKENS, result.getJSONObject("provenance").getInt("context_tokens"))
        assertEquals(GeneratorLocalAnalysisEngine.RUNTIME_COMMIT, result.getJSONObject("provenance").getString("runtime_version"))
    }

    @Test fun defaultsMissingPerformanceToNeutralSafeDelivery() {
        val result = GeneratorLocalAnalysisPrompts.parseAndValidate(
            validResult().put("performance", JSONObject().put("scene_mood", "invented-mood")).toString(),
            "chapter-1",
            "Mira entered quietly.",
            emptySet(),
            chunk,
        )
        val performance = result.getJSONObject("performance")
        assertEquals("neutral", performance.getString("scene_mood"))
        assertEquals("natural", performance.getString("narration_pacing"))
        assertEquals("subtle", performance.getString("emotional_intensity"))
    }

    @Test fun rejectsCharacterMentionNotPresentInSource() {
        val raw = validResult().put("entities", JSONArray().put(
            JSONObject()
                .put("mention_text", "Zorath")
                .put("canonical_name", "Zorath")
                .put("is_character", true)
                .put("is_possible_speaker", true)
                .put("gender_presentation", "unknown")
                .put("description_evidence", "A claim")
                .put("voice_notes", "")
                .put("confidence", 0.5)
        ))
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(), "chapter-1", "Mira entered quietly.", emptySet(), chunk,
            )
        }
    }

    @Test fun acceptsDialogueWhenOnlyPunctuationDiffers() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "Stop right there!")
                .put("speaker_name", "Mira")
                .put("matched_speaker_id", "")
                .put("attribution_evidence", "Uncertain")
                .put("confidence", 0.5)
        ))
        val result = GeneratorLocalAnalysisPrompts.parseAndValidate(
            raw.toString(), "chapter-1", "Mira said, “Stop right there,” then left.",
            emptySet(), chunk,
        )
        assertEquals(1, result.getJSONArray("dialogue").length())
    }

    @Test fun stillRejectsDialogueWithInventedWordsAfterPunctuationNormalization() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "Stop right there forever!")
                .put("speaker_name", "Mira")
                .put("matched_speaker_id", "")
                .put("attribution_evidence", "Uncertain")
                .put("confidence", 0.5)
        ))
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(), "chapter-1", "Mira said, “Stop right there,” then left.",
                emptySet(), chunk,
            )
        }
    }

    @Test fun rejectsInventedDialogueQuotes() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "I will destroy the world.")
                .put("speaker_name", "Mira")
                .put("matched_speaker_id", "")
                .put("attribution_evidence", "No evidence")
                .put("confidence", 0.5)
        ))
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(), "chapter-1", "Mira entered quietly.", emptySet(), chunk,
            )
        }
    }

    @Test fun rejectsRepeatedDialogueWhenSourceContainsOnlyOneOccurrence() {
        val raw = validResult().put("dialogue", JSONArray().apply {
            repeat(2) {
                put(JSONObject()
                    .put("quote", "Stop right there.")
                    .put("speaker_name", "Mira")
                    .put("matched_speaker_id", "")
                    .put("attribution_evidence", "Uncertain")
                    .put("confidence", 0.5))
            }
        })
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(), "chapter-1", "Mira said, Stop right there.", emptySet(), chunk,
            )
        }
    }

    @Test fun acceptsRepeatedDialogueWhenEachOccurrenceExistsInSourceOrder() {
        val raw = validResult().put("dialogue", JSONArray().apply {
            repeat(2) {
                put(JSONObject()
                    .put("quote", "Stop right there.")
                    .put("speaker_name", "Mira")
                    .put("matched_speaker_id", "")
                    .put("attribution_evidence", "Uncertain")
                    .put("confidence", 0.5))
            }
        })
        val result = GeneratorLocalAnalysisPrompts.parseAndValidate(
            raw.toString(), "chapter-1",
            "Mira said, Stop right there. Later Mira repeated, Stop right there.",
            emptySet(), chunk,
        )
        assertEquals(2, result.getJSONArray("dialogue").length())
    }

    @Test fun leavesLowConfidenceDialogueUnassignedForSpeakerReview() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "Stop right there.")
                .put("speaker_name", "Mira")
                .put("matched_speaker_id", "cast-mira")
                .put("attribution_evidence", "The excerpt does not identify who is speaking.")
                .put("confidence", 0.42)
        ))
        val result = GeneratorLocalAnalysisPrompts.parseAndValidate(
            raw.toString(), "chapter-1", "Mira entered. Stop right there.",
            setOf("cast-mira"), chunk,
        )
        val dialogue = result.getJSONArray("dialogue").getJSONObject(0)
        assertEquals("cast-mira", dialogue.getString("matched_speaker_id"))
        org.junit.Assert.assertFalse(dialogue.has("resolved_speaker_id"))
        assertEquals(0.42, dialogue.getDouble("confidence"), 0.0)
    }

    @Test fun leavesUnknownSpeakerDialogueUnassignedInsteadOfNarratingIt() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "Stop right there.")
                .put("speaker_name", "")
                .put("matched_speaker_id", "")
                .put("attribution_evidence", "")
                .put("confidence", 0.0)
        ))
        val result = GeneratorLocalAnalysisPrompts.parseAndValidate(
            raw.toString(), "chapter-1", "Stop right there.", emptySet(), chunk,
        )
        val dialogue = result.getJSONArray("dialogue").getJSONObject(0)
        org.junit.Assert.assertFalse(dialogue.has("resolved_speaker_id"))
        assertEquals("", dialogue.getString("matched_speaker_id"))
    }

    @Test fun rejectsUnknownCastIds() {
        val raw = validResult().put("dialogue", JSONArray().put(
            JSONObject()
                .put("quote", "Stop right there.")
                .put("speaker_name", "Mira")
                .put("matched_speaker_id", "invented-id")
                .put("attribution_evidence", "A guess")
                .put("confidence", 0.8)
        ))
        assertThrows(IllegalArgumentException::class.java) {
            GeneratorLocalAnalysisPrompts.parseAndValidate(
                raw.toString(), "chapter-1", "Stop right there.", emptySet(), chunk,
            )
        }
    }

    private fun validResult() = JSONObject()
        .put("chapter_id", "chapter-1")
        .put("entities", JSONArray())
        .put("dialogue", JSONArray())
        .put("performance", JSONObject()
            .put("scene_mood", "suspenseful")
            .put("narration_pacing", "measured")
            .put("emotional_intensity", "moderate")
            .put("scene_summary", "Mira enters a dangerous room."))
        .put("unresolved_references", JSONArray())
}
