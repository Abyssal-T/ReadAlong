package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import com.example.readalong.data.transcription.AudioDecoder
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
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
    private val onWindowCompleted: suspend (List<DetectedSpeakerTurn>) -> Unit = {},
    private val onProgress: suspend (DiarizationProgress) -> Unit = {},
    private val cpuThreads: Int = 2,
) {
    private val app = context.applicationContext

    fun diarize(audioUri: Uri, durationMs: Long, checkpoint: String? = null): Flow<DetectedSpeakerTurn> = flow {
        require(durationMs > 0)
        val saved = checkpoint?.let { runCatching { JSONObject(it) }.getOrNull() }
        val clusterCheckpoint = saved?.optString("clusterer")?.takeIf { it.isNotBlank() }
        // The continuation clones one audiobook narrator, not a cast of character voices.
        // Keep every detected speech turn under one stable identity; otherwise natural
        // delivery variation can create dozens of false speakers and exhaust the cluster cap.
        val clusterer = SpeakerEmbeddingClusterer(
            similarityThreshold = -1.0,
            maximumSpeakers = 1,
            checkpoint = clusterCheckpoint,
        )
        var cursor = saved?.optLong("cursor_ms", 0L) ?: 0L
        cursor = (cursor / WINDOW_HOP_MS) * WINDOW_HOP_MS

        // sherpa-onnx v2.0.1 exposes Kotlin data-class constructors and properties
        // (not the builder/getter API used by its older Java examples).
        val embeddingConfig = SpeakerEmbeddingExtractorConfig(
            model = models.embeddingModel().absolutePath,
            numThreads = cpuThreads.coerceIn(1, 8),
            debug = false,
            provider = "cpu",
        )
        val segmentationConfig = OfflineSpeakerSegmentationModelConfig(
            pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                model = models.segmentationModel().absolutePath,
                windowShiftRatio = 0.1f,
            ),
            numThreads = cpuThreads.coerceIn(1, 8),
            debug = false,
            provider = "cpu",
        )
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = segmentationConfig,
            embedding = embeddingConfig,
            clustering = FastClusteringConfig(
                numClusters = -1,
                threshold = 0.5f,
                computeConfidence = true,
            ),
            minDurationOn = 0.25f,
            minDurationOff = 0.35f,
        )
        val diarizer = OfflineSpeakerDiarization(config = config)
        val extractor = SpeakerEmbeddingExtractor(config = embeddingConfig)
        val pcmFile = File(app.cacheDir, "diarization-${java.util.UUID.randomUUID()}.pcm")
        val decoder = AudioDecoder(app)
        try {
            check(diarizer.sampleRate() == SAMPLE_RATE) {
                "Diarization model expects ${diarizer.sampleRate()} Hz audio."
            }
            while (cursor < durationMs) {
                currentCoroutineContext().ensureActive()
                val windowStartMs = cursor
                val length = minOf(WINDOW_MS, durationMs - windowStartMs)
                if (length < 1_000L) break
                decoder.decode(audioUri, windowStartMs, length, pcmFile)
                val raw = pcmFile.readBytes()
                val samples = FloatArray(raw.size / 4)
                val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                for (i in samples.indices) samples[i] = pcm.float
                val windowTurns = ArrayList<DetectedSpeakerTurn>()
                if (samples.size >= SAMPLE_RATE) {
                    val segments = diarizer.process(samples).sortedBy { it.start }
                    for (segment in segments) {
                        currentCoroutineContext().ensureActive()
                        val start = windowStartMs + (segment.start * 1000.0).toLong()
                        val end = windowStartMs + (segment.end * 1000.0).toLong()
                        val left = if (windowStartMs == 0L) 0L else windowStartMs + WINDOW_OVERLAP_MS
                        val right = minOf(durationMs, windowStartMs + length)
                        // Windows overlap by two seconds, but turns are assigned by their start
                        // timestamp to exactly one window so a boundary utterance is not duplicated.
                        if (start < left || start >= right || end <= start) continue
                        val from = (segment.start * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                        val until = (segment.end * SAMPLE_RATE).toInt().coerceIn(from, samples.size)
                        if (until - from < SAMPLE_RATE / 2) continue

                        val stream = extractor.createStream()
                        val vector = try {
                            stream.acceptWaveform(samples.copyOfRange(from, until), SAMPLE_RATE)
                            stream.inputFinished()
                            if (extractor.isReady(stream)) extractor.compute(stream) else null
                        } finally {
                            stream.release()
                        }
                        if (vector == null || vector.size < 2) continue
                        // sherpa reports confidence in [-1, 1], or -2 when unavailable;
                        // the persistent clusterer deliberately accepts [0, 1].
                        val rawConfidence = segment.confidence
                        val confidence = if (rawConfidence in -1f..1f) {
                            ((rawConfidence + 1f) / 2f).toDouble()
                        } else 0.5
                        val assignment = clusterer.assign(
                            SpeakerEmbeddingClusterer.Turn(start, end, vector, confidence)
                        )
                        val detectedTurn = DetectedSpeakerTurn(
                            assignment.speakerId,
                            start,
                            end,
                            confidence,
                            assignment.similarity,
                        )
                        windowTurns += detectedTurn
                        emit(detectedTurn)
                    }
                }
                cursor = windowStartMs + WINDOW_HOP_MS
                if (windowTurns.isNotEmpty()) onWindowCompleted(windowTurns)
                onCheckpoint(
                    JSONObject()
                        .put("schema_version", 1)
                        .put("cursor_ms", cursor)
                        .put("clusterer", clusterer.checkpoint())
                        .put("transcription_cursor_ms", saved?.optLong("transcription_cursor_ms", 0L) ?: 0L)
                        .put("transcription_schema_version", saved?.optInt("transcription_schema_version", 1) ?: 1)
                        .put("speaker_cast_map", saved?.optJSONObject("speaker_cast_map") ?: JSONObject())
                        .toString()
                )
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
