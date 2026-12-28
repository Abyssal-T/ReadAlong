package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import com.example.readalong.data.transcription.AudioDecoder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Recovers one narrator from a short tail sample. The continuation only needs the source
 * audiobook's ending for text matching and one clean narrator clip; full-book diarization is
 * intentionally avoided.
 */
class GeneratorSourceNarratorQuickRecovery(
    context: Context,
    private val repository: GeneratorRepository,
    private val speechGenerator: QwenLocalSpeechGenerator,
) {
    private val app = context.applicationContext

    suspend fun recover(
        projectId: String,
        audioUri: String,
        durationMs: Long,
        onProgress: suspend (String) -> Unit = {},
        onModelProgress: (QwenDownloadProgress) -> Unit = {},
    ) {
        val transcriptCount = repository.getSourceTranscriptCount(projectId)
        require(transcriptCount > 0) { "The end of the source audiobook could not be transcribed." }
        // Scan in bounded pages so a clean sample can be found anywhere in the analyzed
        // source tail without loading a long audiobook's transcript into memory.
        var transcriptOffset = 0
        var candidate: GeneratorSourceTranscriptEntity? = null
        var candidateScore = Double.NEGATIVE_INFINITY
        while (transcriptOffset < transcriptCount) {
            val page = repository.getSourceTranscriptPage(
                projectId, transcriptOffset, MAX_CANDIDATE_TRANSCRIPTS,
            )
            require(page.isNotEmpty()) { "Source transcript paging ended unexpectedly during narrator recovery." }
            for (row in page) {
                val text = row.text.trim()
                val duration = row.endMs - row.startMs
                if (row.confidence == null || row.confidence < MIN_CONFIDENCE ||
                    text.length !in 1..MAX_REFERENCE_TEXT_CHARS ||
                    text.split(Regex("\\s+")).size < MIN_WORDS ||
                    duration !in MIN_CLIP_MS..MAX_CLIP_MS
                ) continue
                val score = row.confidence * (1.0 - kotlin.math.abs(duration - 8_000L).toDouble() / 8_000L)
                if (score > candidateScore) {
                    candidate = row
                    candidateScore = score
                }
            }
            transcriptOffset += page.size
        }
        val selectedCandidate = candidate
            ?: error("There was no clear 3–15 second narrator sample near the end of the audiobook. Try a cleaner source recording.")
        val narrator = repository.getCastMembers(projectId).firstOrNull { it.castRole == "narrator" }
            ?: repository.ensureProvisionalCastMember(
                projectId, "Narrator", "Single narrator voice cloned from the source audiobook.",
            ).also {
                repository.updateCastIdentity(
                    it.id, it.displayName, emptyList(), it.notes, it.identityLocked, "narrator",
                )
            }
        val startMs = selectedCandidate.startMs.coerceAtLeast(0L)
        val endMs = selectedCandidate.endMs.coerceAtMost(durationMs)
        require(endMs - startMs in MIN_CLIP_MS..MAX_CLIP_MS) { "The selected narrator sample is outside the supported duration." }
        val pcm = File(app.cacheDir, "source-narrator-$projectId.pcm")
        val wav = File(app.cacheDir, "source-narrator-$projectId.wav")
        try {
            onProgress("Extracting a short narrator sample")
            val decoded = withContext(Dispatchers.IO) {
                AudioDecoder(app).decode(Uri.parse(audioUri), startMs, endMs - startMs, pcm)
            }
            require(decoded >= MIN_CLIP_MS && pcm.isFile && pcm.length() > 0L) {
                "Could not extract a clean narrator sample from the source audiobook."
            }
            withContext(Dispatchers.IO) { writeWav(pcm, wav) }
            onProgress("Cloning the original narrator voice")
            speechGenerator.createClonedVoiceFromReference(
                projectId = projectId,
                castMemberId = narrator.id,
                referenceWav = wav,
                referenceTranscript = selectedCandidate.text.trim(),
                onProgress = onModelProgress,
            )
        } finally {
            pcm.delete()
            wav.delete()
        }
    }

    private fun writeWav(pcm: File, destination: File) {
        val samples = NarratorReferenceAudio.toPcm16(pcm.readBytes())
        val dataBytes = Math.multiplyExact(samples.size, 2)
        val output = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray(Charsets.US_ASCII))
        output.putInt(dataBytes + 36)
        output.put("WAVE".toByteArray(Charsets.US_ASCII))
        output.put("fmt ".toByteArray(Charsets.US_ASCII))
        output.putInt(16)
        output.putShort(1)
        output.putShort(1)
        output.putInt(SAMPLE_RATE)
        output.putInt(SAMPLE_RATE * 2)
        output.putShort(2)
        output.putShort(16)
        output.put("data".toByteArray(Charsets.US_ASCII))
        output.putInt(dataBytes)
        samples.forEach(output::putShort)
        destination.writeBytes(output.array())
        require(destination.isFile && destination.length() == 44L + dataBytes) {
            "Could not create a valid narrator reference WAV."
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val MIN_CLIP_MS = 3_000L
        private const val MAX_CLIP_MS = 15_000L
        private const val MIN_CONFIDENCE = 0.75
        private const val MIN_WORDS = 5
        private const val MAX_CANDIDATE_TRANSCRIPTS = 500
        private const val MAX_REFERENCE_TEXT_CHARS = 500
    }
}


/**
 * Converts decoded float32 narrator audio to a consistently audible PCM16 reference without
 * flattening its dynamics. Quiet source clips receive conservative gain; loud clips are attenuated
 * to leave headroom. Silent/corrupt samples are rejected instead of producing a misleading voice
 * profile from silence.
 */
internal object NarratorReferenceAudio {
    fun toPcm16(raw: ByteArray): ShortArray {
        require(raw.isNotEmpty() && raw.size % 4 == 0) {
            "Decoded narrator PCM is incomplete."
        }
        val input = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val sampleCount = raw.size / 4
        var peak = 0.0
        var sumSquares = 0.0
        repeat(sampleCount) {
            val sample = input.float
            require(sample.isFinite()) { "Decoded narrator PCM contains invalid samples." }
            val magnitude = kotlin.math.abs(sample.toDouble())
            peak = maxOf(peak, magnitude)
            sumSquares += sample.toDouble() * sample.toDouble()
        }
        val rms = kotlin.math.sqrt(sumSquares / sampleCount)
        require(rms >= MIN_REFERENCE_RMS && peak > 0.0) {
            "The selected narrator sample is effectively silent. Choose a clearer source audiobook."
        }
        val gain = minOf(TARGET_REFERENCE_RMS / rms, MAX_REFERENCE_GAIN, MAX_REFERENCE_PEAK / peak)
        val normalized = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(sampleCount) {
            (normalized.float.toDouble() * gain * 32767.0)
                .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private const val TARGET_REFERENCE_RMS = 0.12
    private const val MIN_REFERENCE_RMS = 0.0005
    private const val MAX_REFERENCE_GAIN = 6.0
    private const val MAX_REFERENCE_PEAK = 0.98
}
