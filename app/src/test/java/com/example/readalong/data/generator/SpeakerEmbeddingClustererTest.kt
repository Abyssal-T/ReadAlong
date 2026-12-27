package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerEmbeddingClustererTest {
    @Test fun similarTurnsKeepTheSameIdentityAcrossWindows() {
        val clusterer = SpeakerEmbeddingClusterer(similarityThreshold = 0.8)
        val first = clusterer.assign(SpeakerEmbeddingClusterer.Turn(0, 2_000, floatArrayOf(1f, 0f)))
        val second = clusterer.assign(SpeakerEmbeddingClusterer.Turn(2_500, 4_000, floatArrayOf(0.99f, 0.01f)))
        assertEquals(first.speakerId, second.speakerId)
        assertTrue(first.createdSpeaker)
        assertFalse(second.createdSpeaker)
        assertEquals(1, clusterer.speakerCount())
    }

    @Test fun distinctTurnsReceiveStableSeparateIdentities() {
        val clusterer = SpeakerEmbeddingClusterer(similarityThreshold = 0.8)
        val first = clusterer.assign(SpeakerEmbeddingClusterer.Turn(0, 1_000, floatArrayOf(1f, 0f)))
        val second = clusterer.assign(SpeakerEmbeddingClusterer.Turn(1_000, 2_000, floatArrayOf(0f, 1f)))
        assertEquals("speaker-0001", first.speakerId)
        assertEquals("speaker-0002", second.speakerId)
        assertEquals(2, clusterer.speakerCount())
    }

    @Test fun checkpointRestorePreservesCentroidsSequenceAndCursor() {
        val original = SpeakerEmbeddingClusterer(similarityThreshold = 0.8)
        val first = original.assign(SpeakerEmbeddingClusterer.Turn(0, 1_000, floatArrayOf(1f, 0f)))
        val restored = SpeakerEmbeddingClusterer(similarityThreshold = 0.8, checkpoint = original.checkpoint())
        val next = restored.assign(SpeakerEmbeddingClusterer.Turn(1_000, 2_000, floatArrayOf(0.98f, 0.02f)))
        assertEquals(first.speakerId, next.speakerId)
        assertEquals(2_000L, restored.processedThroughMs())
        assertEquals(original.speakerCount(), restored.speakerCount())
    }

    @Test fun overlappingSpeechTurnsAreAllowedButOutOfOrderTurnsAreRejected() {
        val clusterer = SpeakerEmbeddingClusterer()
        clusterer.assign(SpeakerEmbeddingClusterer.Turn(1_000, 3_000, floatArrayOf(1f, 0f)))
        clusterer.assign(SpeakerEmbeddingClusterer.Turn(1_500, 2_500, floatArrayOf(0f, 1f)))
        assertEquals(3_000L, clusterer.processedThroughMs())
        assertThrows(IllegalArgumentException::class.java) {
            clusterer.assign(SpeakerEmbeddingClusterer.Turn(1_250, 3_500, floatArrayOf(1f, 0f)))
        }
    }

    @Test fun malformedEmbeddingsAndCheckpointAreRejected() {
        val clusterer = SpeakerEmbeddingClusterer()
        assertThrows(IllegalArgumentException::class.java) {
            clusterer.assign(SpeakerEmbeddingClusterer.Turn(0, 1_000, floatArrayOf(0f, 0f)))
        }
        assertThrows(Exception::class.java) {
            SpeakerEmbeddingClusterer(checkpoint = """{"schema_version":99}""")
        }
    }

    @Test fun speakerLimitMergesAdditionalTurnsInsteadOfAbortingPreparation() {
        val clusterer = SpeakerEmbeddingClusterer(similarityThreshold = 0.9, maximumSpeakers = 1)
        val first = clusterer.assign(SpeakerEmbeddingClusterer.Turn(0, 1_000, floatArrayOf(1f, 0f)))
        val second = clusterer.assign(SpeakerEmbeddingClusterer.Turn(1_000, 2_000, floatArrayOf(0f, 1f)))
        assertEquals(first.speakerId, second.speakerId)
        assertEquals(1, clusterer.speakerCount())
    }

    @Test fun oldMultiSpeakerCheckpointMigratesToOneNarrator() {
        val old = SpeakerEmbeddingClusterer(similarityThreshold = 0.9, maximumSpeakers = 4)
        old.assign(SpeakerEmbeddingClusterer.Turn(0, 1_000, floatArrayOf(1f, 0f)))
        old.assign(SpeakerEmbeddingClusterer.Turn(1_000, 2_000, floatArrayOf(0f, 1f)))
        val migrated = SpeakerEmbeddingClusterer(
            similarityThreshold = -1.0,
            maximumSpeakers = 1,
            checkpoint = old.checkpoint(),
        )
        assertEquals(1, migrated.speakerCount())
        val next = migrated.assign(SpeakerEmbeddingClusterer.Turn(2_000, 3_000, floatArrayOf(-1f, 0f)))
        assertEquals("speaker-0001", next.speakerId)
        assertEquals(1, migrated.speakerCount())
    }
}
