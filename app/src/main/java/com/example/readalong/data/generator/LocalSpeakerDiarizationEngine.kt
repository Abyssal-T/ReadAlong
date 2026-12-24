package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import com.example.readalong.data.transcription.AudioDecoder
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject

data class DetectedSpeakerTurn(val speakerId: String, val startMs: Long, val endMs: Long, val confidence: Double, val similarity: Double)
data class DiarizationProgress(val processedMs: Long, val totalMs: Long)

/** Local, bounded-memory diarization for long recordings. Pyannote finds speech turns;
 * 3D-Speaker embeds each turn; persistent cosine clustering assigns book-wide identities. */
class LocalSpeakerDiarizationEngine(
    context: Context,
    private val models: SpeakerDiarizationModelStore,
    private val onCheckpoint: suspend (String) -> Unit = {},
    private val onProgress: suspend (DiarizationProgress) -> Unit = {},
) {
    private val app = context.applicationContext

    fun diarize(audioUri: Uri, durationMs: Long, checkpoint: String? = null): Flow<DetectedSpeakerTurn> = flow {
        require(durationMs > 0)
        val saved = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() }
        val clusterCheckpoint = saved?.optString("clusterer")?.takeIf { it.isNotBlank() }
        val clusterer = SpeakerEmbeddingClusterer(checkpoint = clusterCheckpoint)
        var cursor = saved?.optLong("cursor_ms", 0L) ?: 0L
        cursor = (cursor / WINDOW_HOP_MS) * WINDOW_HOP_MS
        val segmentation = OfflineSpeakerSegmentationPyannoteModelConfig.builder()
            .setModel(models.segmentationModel().absolutePath).setWindowShiftRatio(0.1f).build()
        val segmentationConfig = OfflineSpeakerSegmentationModelConfig.builder().setPyannote(segmentation).setDebug(false).build()
        val embeddingConfig = SpeakerEmbeddingExtractorConfig.builder().setModel(models.embeddingModel().absolutePath)
            .setNumThreads(2).setDebug(false).setProvider("cpu").build()
        val clustering = FastClusteringConfig.builder().setNumClusters(-1).setThreshold(0.5f).setComputeConfidence(true).build()
        val config = OfflineSpeakerDiarizationConfig.builder().setSegmentation(segmentationConfig)
            .setEmbedding(embeddingConfig).setClustering(clustering).setMinDurationOn(0.25f).setMinDurationOff(0.35f).build()
        val diarizer = OfflineSpeakerDiarization(config)
        val extractor = SpeakerEmbeddingExtractor(embeddingConfig)
        val pcmFile = File(app.cacheDir, "diarization-${java.util.UUID.randomUUID()}.pcm")
        val decoder = AudioDecoder(app)
        try {
            check(diarizer.sampleRate == SAMPLE_RATE) { "Diarization model expects ${diarizer.sampleRate} Hz audio." }
            while (cursor < durationMs) {
                currentCoroutineContext().ensureActive()
                val length = minOf(WINDOW_MS, durationMs - cursor)
                if (length < 1_000L) break
                decoder.decode(audioUri, cursor, length, pcmFile)
                val raw = pcmFile.readBytes()
                val samples = FloatArray(raw.size / 4)
                val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                for (i in samples.indices) samples[i] = pcm.float
                if (samples.size >= SAMPLE_RATE) {
                    val segments = diarizer.process(samples).sortedBy { it.getStart() }
                    for (segment in segments) {
                        currentCoroutineContext().ensureActive()
                        val start = cursor + (segment.getStart() * 1000.0).toLong()
                        val end = cursor + (segment.getEnd() * 1000.0).toLong()
                        val left = if (cursor == 0L) 0L else cursor + WINDOW_OVERLAP_MS
                        val right = minOf(durationMs, cursor + length)
                        // Windows overlap by two seconds, but turns are assigned by their start
                        // timestamp to exactly one window so a boundary utterance is not duplicated.
                        if (start < left || start >= right || end <= start) continue
                        val from = (segment.getStart() * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                        val until = (segment.getEnd() * SAMPLE_RATE).toInt().coerceIn(from, samples.size)
                        if (until - from < SAMPLE_RATE / 2) continue
                        val stream = extractor.createStream()
                        val vector = try {
                            stream.acceptWaveform(samples.copyOfRange(from, until), SAMPLE_RATE)
                            stream.inputFinished()
                            check(extractor.isReady(stream)) { "Speaker embedding model could not embed a detected speech turn." }
                            extractor.compute(stream)
                        } finally { stream.close() }
                        if (vector.size < 2) continue
                        val confidence = segment.getConfidence().toDouble().coerceIn(0.0, 1.0)
                        val assignment = clusterer.assign(SpeakerEmbeddingClusterer.Turn(start, end, vector, confidence))
                        emit(DetectedSpeakerTurn(assignment.speakerId, start, end, confidence, assignment.similarity))
                    }
                }
                cursor += WINDOW_HOP_MS
                onCheckpoint(JSONObject().put("schema_version", 1).put("cursor_ms", cursor)
                    .put("clusterer", clusterer.checkpoint()).toString())
                onProgress(DiarizationProgress(minOf(cursor, durationMs), durationMs))
            }
        } finally {
            pcmFile.delete()
            diarizer.release()
            extractor.release()
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        private const val SAMPLE_RATE = 16_000
        const val WINDOW_MS = 30_000L
        const val WINDOW_HOP_MS = 28_000L
        const val WINDOW_OVERLAP_MS = 2_000L
    }
}
