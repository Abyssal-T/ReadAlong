package com.example.readalong.data.generator

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeneratorSourceNarratorQuickRecoveryTest {
    @Test fun quietNarratorReferenceIsRaisedToAConsistentLevelWithoutClipping() {
        val source = FloatArray(16_000) { index ->
            (0.03 * kotlin.math.sin(index * 2.0 * Math.PI * 220.0 / 16_000.0)).toFloat()
        }
        val raw = ByteBuffer.allocate(source.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            source.forEach(::putFloat)
        }.array()

        val normalized = NarratorReferenceAudio.toPcm16(raw)
        val peak = normalized.maxOf { kotlin.math.abs(it.toInt()) } / 32767.0
        val rms = sqrt(normalized.sumOf { (it.toDouble() / 32767.0) * (it.toDouble() / 32767.0) } / normalized.size)

        assertTrue("Normalized reference should be clearly audible.", rms in 0.11..0.13)
        assertTrue("Normalization must preserve headroom.", peak <= 0.981)
        assertEquals(source.size, normalized.size)
    }

    @Test fun silentNarratorReferenceIsRejectedInsteadOfCreatingAnEmptyVoiceProfile() {
        val raw = ByteArray(16_000 * 4)
        val result = runCatching { NarratorReferenceAudio.toPcm16(raw) }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("effectively silent"))
    }

    @Test fun loudNarratorReferenceIsAttenuatedToTheSameTargetLevelWithoutClipping() {
        val source = FloatArray(8_000) { index ->
            (0.95 * kotlin.math.sin(index * 2.0 * Math.PI * 440.0 / 16_000.0)).toFloat()
        }
        val raw = ByteBuffer.allocate(source.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            source.forEach(::putFloat)
        }.array()

        val normalized = NarratorReferenceAudio.toPcm16(raw)
        val peak = normalized.maxOf { kotlin.math.abs(it.toInt()) } / 32767.0
        val rms = sqrt(normalized.sumOf { (it.toDouble() / 32767.0) * (it.toDouble() / 32767.0) } / normalized.size)
        assertTrue("Loud reference should normalize to the target RMS.", rms in 0.11..0.13)
        assertTrue("Loud reference must retain clipping headroom.", peak <= 0.981)
    }
}
