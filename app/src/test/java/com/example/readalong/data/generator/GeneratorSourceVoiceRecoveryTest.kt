package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeneratorSourceVoiceRecoveryTest {
    @Test fun clearlyDominantSpeakerCanBecomeTheSingleNarratorEvenIfPreviouslyMatchedToACharacter() {
        val result = GeneratorSourceVoiceRecovery.selectLikelyNarrator(
            listOf(
                GeneratorSpeakerDurationRow("speaker-0001", 700_000L),
                GeneratorSpeakerDurationRow("speaker-0002", 200_000L),
                GeneratorSpeakerDurationRow("speaker-0003", 100_000L),
            ),
            mappedSpeakerIds = setOf("speaker-0001", "speaker-0003"),
        )
        assertEquals("speaker-0001", result?.speakerId)
    }

    @Test fun ambiguousSourceSpeakersAreNotGuessedAsNarrator() {
        val result = GeneratorSourceVoiceRecovery.selectLikelyNarrator(
            listOf(
                GeneratorSpeakerDurationRow("speaker-0001", 400_000L),
                GeneratorSpeakerDurationRow("speaker-0002", 350_000L),
                GeneratorSpeakerDurationRow("speaker-0003", 250_000L),
            ),
            mappedSpeakerIds = emptySet(),
        )
        assertNull(result)
    }

    @Test fun dominantSpeakerIsSelectedEvenIfItWasMatchedToACharacter() {
        val result = GeneratorSourceVoiceRecovery.selectLikelyNarrator(
            listOf(
                GeneratorSpeakerDurationRow("speaker-0001", 200_000L),
                GeneratorSpeakerDurationRow("speaker-0002", 800_000L),
            ),
            mappedSpeakerIds = setOf("speaker-0002"),
        )
        assertEquals("speaker-0002", result?.speakerId)
    }

    @Test fun dominantSpeakerCanBeNarratorEvenWhenCharacterMatcherAlsoMatchedIt() {
        val result = GeneratorSourceVoiceRecovery.selectLikelyNarrator(
            listOf(
                GeneratorSpeakerDurationRow("speaker-0001", 900_000L),
                GeneratorSpeakerDurationRow("speaker-0002", 100_000L),
            ),
            mappedSpeakerIds = setOf("speaker-0001"),
        )
        assertEquals("speaker-0001", result?.speakerId)
    }
}
