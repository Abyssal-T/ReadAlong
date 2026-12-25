package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import com.example.readalong.data.transcription.AudioDecoder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class SourceVoiceRecoveryResult(
    val cloned: Int,
    val skipped: List<String>,
    val failures: List<String>,
    val recoveredSpeakerIds: List<String> = emptyList(),
)

/**
 * Recovers exactly one narrator voice from the user's source audiobook. It chooses the
 * dominant diarized speaker and clones only a high-confidence ASR passage dominated by them.
 */
class GeneratorSourceVoiceRecovery(
    context: Context,
    private val repository: GeneratorRepository,
    private val speechGenerator: QwenLocalSpeechGenerator,
) {
    private val app = context.applicationContext

    suspend fun recover(
        projectId: String,
        audioUri: String,
        durationMs: Long,
        checkpoint: String?,
        onProgress: suspend (String) -> Unit = {},
        onModelProgress: (QwenDownloadProgress) -> Unit = {},
        onCheckpoint: suspend (String) -> Unit = {},
    ): SourceVoiceRecoveryResult {
        val root = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val mappings = root.optJSONObject("speaker_cast_map")
            ?: error("Match detected voices to EPUB characters before recovering voices.")
        val castMembers = repository.getCastMembers(projectId)
        val narrator = castMembers.firstOrNull { it.castRole == "narrator" }
        val mappedNames = mappings.names()
        // The audiobook's dominant source voice is the single narrator reference.
        // Character diarization remains useful for diagnostics, but never creates character voices.
        val likelyNarrator = selectLikelyNarrator(
            repository.getSourceSpeakerDurations(projectId), emptySet(),
        )
        require(likelyNarrator != null) {
            "Could not confidently identify one narrator voice in the source audiobook. The speaker durations are too close to distinguish a narrator."
        }
        val narratorMember = narrator ?: repository.ensureProvisionalCastMember(
            projectId, "Narrator", "Single narrator voice cloned from the dominant voice in the source audiobook.",
        )
        if (narratorMember.castRole != "narrator") {
            repository.updateCastIdentity(
                narratorMember.id, narratorMember.displayName, emptyList(), narratorMember.notes,
                narratorMember.identityLocked, "narrator",
            )
        }
        // Discard per-character voice mappings: only the narrator gets a recovered voice profile.
        val narratorMapping = JSONObject()
            .put("cast_member_id", narratorMember.id)
            .put("matched_utterances", 0)
            .put("confidence", 0.95)
            .put("source", "dominant_source_narrator")
        val mappingNames = mappings.names()
        if (mappingNames != null) {
            for (mappingIndex in 0 until mappingNames.length()) mappings.remove(mappingNames.optString(mappingIndex))
        }
        mappings.put(likelyNarrator.speakerId, narratorMapping)
        val recoveryState = root.optJSONObject("voice_recovery") ?: JSONObject()
        val completedSpeakerIds = linkedSetOf<String>().apply {
            val values = recoveryState.optJSONArray("completed_speaker_ids")
            if (values != null) for (index in 0 until values.length()) values.optString(index).takeIf { it.isNotBlank() }?.let { add(it) }
        }
        val completedCastProfiles = recoveryState.optJSONObject("completed_cast_profiles") ?: JSONObject()
        val skipped = mutableListOf<String>()
        val failures = mutableListOf<String>()
        var cloned = 0
        val names = mappings.names()
        val orderedMappings = (0 until (names?.length() ?: 0)).mapNotNull { index ->
            val speakerId = names?.optString(index).orEmpty()
            mappings.optJSONObject(speakerId)?.let { speakerId to it }
        }.sortedByDescending { it.second.optDouble("confidence", 0.0) }
        val processedCastIds = mutableSetOf<String>()
        val recoveredSpeakerIds = mutableListOf<String>()
        // A completed clone is durable only when the exact profile recorded in the checkpoint
        // is still assigned and ready. This makes process-death resume safe without trusting a
        // stale checkpoint after the user changes a character's voice.
        val profileNames = completedCastProfiles.names()
        for (profileIndex in 0 until (profileNames?.length() ?: 0)) {
            val castId = profileNames?.optString(profileIndex).orEmpty()
            val profileId = completedCastProfiles.optString(castId)
            val member = repository.getCastMember(castId)
            val profile = profileId.takeIf { it.isNotBlank() }?.let { repository.getVoiceProfile(it) }
            if (member != null && member.projectId == projectId && member.voiceProfileId == profileId && profile?.status == "ready") {
                processedCastIds += castId
            }
        }
        for ((index, entry) in orderedMappings.withIndex()) {
            val detectedSpeakerId = entry.first
            val mapping = entry.second
            val castMemberId = mapping.optString("cast_member_id")
            val mappingConfidence = mapping.optDouble("confidence", 0.0)
            if (castMemberId.isBlank() || mappingConfidence < 0.75) {
                skipped += detectedSpeakerId
                continue
            }
            val castMember = repository.getCastMember(castMemberId)
            if (castMember == null || castMember.projectId != projectId) {
                skipped += detectedSpeakerId
                continue
            }
            if (detectedSpeakerId in completedSpeakerIds && castMemberId in processedCastIds) {
                recoveredSpeakerIds += detectedSpeakerId
                continue
            }
            if (castMemberId in processedCastIds) {
                recoveredSpeakerIds += detectedSpeakerId
                completedSpeakerIds += detectedSpeakerId
                recoveryState.put("completed_speaker_ids", org.json.JSONArray().apply { completedSpeakerIds.forEach { put(it) } })
                root.put("voice_recovery", recoveryState)
                onCheckpoint(root.toString())
                continue
            }
            val candidates = repository.getBestSourceTranscriptsForSpeaker(projectId, detectedSpeakerId)
            var completed = false
            for ((candidateIndex, transcript) in candidates.withIndex()) {
                val turns = repository.getSourceSpeakerTurnsForRange(projectId, transcript.startMs, transcript.endMs)
                val duration = transcript.endMs - transcript.startMs
                val ownCoverage = turns.filter { it.speakerId == detectedSpeakerId }.sumOf {
                    (minOf(it.endMs, transcript.endMs) - maxOf(it.startMs, transcript.startMs)).coerceAtLeast(0L)
                }.toDouble() / duration
                val otherCoverage = turns.filter { it.speakerId != detectedSpeakerId }.sumOf {
                    (minOf(it.endMs, transcript.endMs) - maxOf(it.startMs, transcript.startMs)).coerceAtLeast(0L)
                }.toDouble() / duration
                if (ownCoverage < MIN_SPEAKER_COVERAGE || otherCoverage > MAX_OTHER_SPEAKER_COVERAGE) continue
                if (transcript.confidence == null || transcript.confidence < MIN_TRANSCRIPT_CONFIDENCE) continue
                val startMs = (transcript.startMs - PADDING_MS).coerceAtLeast(0L)
                val endMs = (transcript.endMs + PADDING_MS).coerceAtMost(durationMs)
                if (endMs - startMs !in MIN_CLIP_MS..MAX_CLIP_MS) continue

                val pcm = File(app.cacheDir, "source-voice-$projectId-$detectedSpeakerId.pcm")
                val wav = File(app.cacheDir, "source-voice-$projectId-$detectedSpeakerId.wav")
                try {
                    onProgress("Extracting a clean voice sample for ${castMember.displayName}…")
                    val decoded = withContext(Dispatchers.IO) { AudioDecoder(app).decode(Uri.parse(audioUri), startMs, endMs - startMs, pcm) }
                    require(decoded >= MIN_CLIP_MS && pcm.isFile && pcm.length() > 0L) {
                        "Could not decode a clean reference clip for ${castMember.displayName}."
                    }
                    withContext(Dispatchers.IO) { writeWav(pcm, wav) }
                    onProgress("Building a reusable local Qwen voice for ${castMember.displayName}…")
                    speechGenerator.createClonedVoiceFromReference(
                        projectId = projectId,
                        castMemberId = castMemberId,
                        referenceWav = wav,
                        referenceTranscript = transcript.text.trim(),
                        onProgress = onModelProgress,
                    )
                    cloned++
                    processedCastIds += castMemberId
                    recoveredSpeakerIds += detectedSpeakerId
                    completedSpeakerIds += detectedSpeakerId
                    val savedCastMember = repository.getCastMember(castMemberId)
                        ?: error("Cloned voice was saved but its cast member disappeared.")
                    val savedProfileId = savedCastMember.voiceProfileId
                        ?: error("Cloned voice was saved but was not assigned to its character.")
                    completedCastProfiles.put(castMemberId, savedProfileId)
                    recoveryState.put("completed_speaker_ids", org.json.JSONArray().apply { completedSpeakerIds.forEach { put(it) } })
                    recoveryState.put("completed_cast_profiles", completedCastProfiles)
                    root.put("voice_recovery", recoveryState)
                    onCheckpoint(root.toString())
                    completed = true
                    break
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failures += "${castMember.displayName}: ${failure.message ?: "voice cloning failed"}"
                    if (candidateIndex == candidates.lastIndex) break
                } finally {
                    pcm.delete()
                    wav.delete()
                }
            }
            if (!completed && failures.none { it.startsWith(castMember.displayName + ":") }) {
                skipped += detectedSpeakerId
            }
            onProgress("Recovered $cloned voices · checked ${index + 1} of ${mappings.length()}")
        }
        return SourceVoiceRecoveryResult(cloned, skipped, failures, recoveredSpeakerIds)
    }

    private fun writeWav(pcm: File, destination: File) {
        val raw = pcm.readBytes()
        require(raw.isNotEmpty() && raw.size % 4 == 0) { "Decoded reference PCM is incomplete." }
        val sampleCount = raw.size / 4
        val dataBytes = Math.multiplyExact(sampleCount, 2)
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
        val input = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) {
            val sample = input.float.coerceIn(-1f, 1f)
            output.putShort((sample * 32767f).toInt().coerceIn(-32768, 32767).toShort())
        }
        destination.writeBytes(output.array())
        require(destination.isFile && destination.length() == 44L + dataBytes) {
            "Could not create a valid reference WAV."
        }
    }

    companion object {
        /** Select one clearly dominant speaker from the source audiobook as the single narrator. */
        internal fun selectLikelyNarrator(
            durations: List<GeneratorSpeakerDurationRow>,
            mappedSpeakerIds: Set<String>,
        ): GeneratorSpeakerDurationRow? {
            val ordered = durations.filter { it.durationMs > 0L }
                .sortedByDescending { it.durationMs }
            val candidate = ordered.firstOrNull() ?: return null
            val total = durations.sumOf { it.durationMs.coerceAtLeast(0L) }
            if (total <= 0L) return null
            val share = candidate.durationMs.toDouble() / total.toDouble()
            val runnerUp = ordered.getOrNull(1)?.durationMs ?: 0L
            val margin = if (runnerUp <= 0L) Double.POSITIVE_INFINITY
                else candidate.durationMs.toDouble() / runnerUp.toDouble()
            return candidate.takeIf { share >= 0.30 && margin >= 1.20 }
        }

        private const val SAMPLE_RATE = 16_000
        private const val PADDING_MS = 100L
        private const val MIN_CLIP_MS = 3_000L
        private const val MAX_CLIP_MS = 15_000L
        private const val MIN_TRANSCRIPT_CONFIDENCE = 0.85
        private const val MIN_SPEAKER_COVERAGE = 0.75
        private const val MAX_OTHER_SPEAKER_COVERAGE = 0.20
    }
}
