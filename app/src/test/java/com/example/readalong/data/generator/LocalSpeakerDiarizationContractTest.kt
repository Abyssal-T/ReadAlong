package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSpeakerDiarizationContractTest {
    @Test fun diarizationUsesBoundedOverlappingWindows() {
        assertEquals(30_000L, LocalSpeakerDiarizationEngine.WINDOW_MS)
        assertEquals(28_000L, LocalSpeakerDiarizationEngine.WINDOW_HOP_MS)
        assertEquals(2_000L, LocalSpeakerDiarizationEngine.WINDOW_OVERLAP_MS)
        assertTrue(SpeakerDiarizationModelStore.REQUIRED_FREE_BYTES >= 200L * 1024 * 1024)
    }
}
