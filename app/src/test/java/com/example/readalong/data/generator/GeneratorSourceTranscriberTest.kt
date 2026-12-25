package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.json.JSONObject

class GeneratorSourceTranscriberTest {
    @Test fun sourceAudioIsProcessedInSequentialThirtySecondWindows() {
        val duration = 65_123L
        val windows = mutableListOf<Pair<Long, Long>>()
        var cursor = 0L
        while (true) {
            val window = GeneratorSourceTranscriber.nextWindow(cursor, duration) ?: break
            windows += window
            cursor = window.second
        }
        assertEquals(listOf(0L to 30_000L, 30_000L to 60_000L, 60_000L to 65_123L), windows)
    }

    @Test fun exactMultipleHasNoEmptyTrailingWindow() {
        assertEquals(0L to 30_000L, GeneratorSourceTranscriber.nextWindow(0L, 30_000L))
        assertNull(GeneratorSourceTranscriber.nextWindow(30_000L, 30_000L))
    }

    @Test fun resumeStartsAtTheSavedCursorWithoutReprocessingEarlierAudio() {
        val checkpoint = JSONObject().put("transcription_cursor_ms", 90_000L).toString()
        val cursor = GeneratorSourceTranscriber.checkpointCursor(checkpoint, 125_000L)
        assertEquals(90_000L, cursor)
        assertEquals(90_000L to 120_000L, GeneratorSourceTranscriber.nextWindow(cursor, 125_000L))
    }

    @Test fun malformedAndNegativeCheckpointsRestartSafely() {
        assertEquals(0L, GeneratorSourceTranscriber.checkpointCursor("{", 10_000L))
        assertEquals(0L, GeneratorSourceTranscriber.checkpointCursor(
            JSONObject().put("transcription_cursor_ms", -5L).toString(), 10_000L,
        ))
    }

    @Test fun staleCheckpointBeyondDurationClampsToCompleted() {
        assertEquals(10_000L, GeneratorSourceTranscriber.checkpointCursor(
            JSONObject().put("transcription_cursor_ms", 50_000L).toString(), 10_000L,
        ))
        assertNull(GeneratorSourceTranscriber.nextWindow(10_000L, 10_000L))
    }
}
