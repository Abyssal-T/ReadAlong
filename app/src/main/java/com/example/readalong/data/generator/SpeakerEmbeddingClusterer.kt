package com.example.readalong.data.generator

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

/**
 * Incremental, project-independent speaker identity clustering.
 *
 * Audio is fed as ordered speech turns, not as a whole-book waveform. Cluster IDs are
 * allocated once and survive checkpoint/restore, so callers can persist segment assignments
 * after every decoded window without relabelling earlier chapters.
 *
 * This class deliberately does not pretend to perform diarization or embedding inference:
 * a local model adapter must supply one normalized speaker embedding per speech turn.
 */
class SpeakerEmbeddingClusterer(
    private val similarityThreshold: Double = DEFAULT_SIMILARITY_THRESHOLD,
    private val maximumSpeakers: Int = DEFAULT_MAXIMUM_SPEAKERS,
    checkpoint: String? = null,
) {
    private data class Cluster(
        val id: String,
        var observations: Int,
        var centroid: FloatArray,
    )

    data class Turn(
        val startMs: Long,
        val endMs: Long,
        val embedding: FloatArray,
        val confidence: Double = 1.0,
    )

    data class Assignment(
        val speakerId: String,
        val startMs: Long,
        val endMs: Long,
        val similarity: Double,
        val createdSpeaker: Boolean,
    )

    private val clusters = linkedMapOf<String, Cluster>()
    private var nextSpeakerNumber = 1
    private var processedThroughMs = 0L
    private var lastTurnStartMs = 0L
    private var hasProcessedTurn = false
    private var embeddingDimensions: Int? = null

    init {
        require(similarityThreshold in -1.0..1.0)
        require(maximumSpeakers in 1..MAXIMUM_SPEAKERS_HARD_LIMIT)
        if (checkpoint != null) restore(checkpoint)
    }

    @Synchronized
    fun assign(turn: Turn): Assignment {
        require(turn.startMs >= 0 && turn.endMs > turn.startMs) { "Speaker turn has invalid timestamps." }
        require(!hasProcessedTurn || turn.startMs >= lastTurnStartMs) {
            "Speaker turns must be supplied in chronological start-time order."
        }
        require(turn.confidence.isFinite() && turn.confidence in 0.0..1.0) { "Invalid diarization confidence." }
        val vector = normalized(turn.embedding)
        val dimensions = embeddingDimensions
        require(dimensions == null || dimensions == vector.size) { "Speaker embedding dimensions changed." }
        embeddingDimensions = vector.size

        var best: Cluster? = null
        var bestSimilarity = -1.0
        clusters.values.forEach { cluster ->
            val score = cosine(vector, cluster.centroid)
            if (score > bestSimilarity) {
                bestSimilarity = score
                best = cluster
            }
        }

        val selected: Cluster
        val created: Boolean
        if (best != null && bestSimilarity >= similarityThreshold) {
            selected = best!!
            updateCentroid(selected, vector)
            created = false
        } else {
            if (clusters.size >= maximumSpeakers) {
                // A hard cap is a safety bound, not a reason to abort an otherwise valid
                // audiobook. When all slots are occupied, fold the turn into its nearest
                // existing identity instead of failing the entire source-audio preparation.
                selected = best ?: clusters.values.firstOrNull()
                    ?: error("Speaker clustering has no available identity.")
                updateCentroid(selected, vector)
                bestSimilarity = maxOf(bestSimilarity, -1.0)
                created = false
            } else {
                selected = Cluster("speaker-%04d".format(nextSpeakerNumber++), 1, vector)
                clusters[selected.id] = selected
                bestSimilarity = 1.0
                created = true
            }
        }
        lastTurnStartMs = turn.startMs
        hasProcessedTurn = true
        processedThroughMs = maxOf(processedThroughMs, turn.endMs)
        return Assignment(selected.id, turn.startMs, turn.endMs, bestSimilarity, created)
    }

    @Synchronized
    fun checkpoint(): String {
        val clusterArray = JSONArray()
        clusters.values.forEach { cluster ->
            val centroid = JSONArray()
            cluster.centroid.forEach { centroid.put(it.toDouble()) }
            clusterArray.put(
                JSONObject()
                    .put("id", cluster.id)
                    .put("observations", cluster.observations)
                    .put("centroid", centroid),
            )
        }
        return JSONObject()
            .put("schema_version", CHECKPOINT_SCHEMA_VERSION)
            .put("next_speaker_number", nextSpeakerNumber)
            .put("processed_through_ms", processedThroughMs)
            .put("last_turn_start_ms", if (hasProcessedTurn) lastTurnStartMs else JSONObject.NULL)
            .put("embedding_dimensions", embeddingDimensions ?: JSONObject.NULL)
            .put("clusters", clusterArray)
            .toString()
    }

    @Synchronized
    fun speakerCount(): Int = clusters.size

    @Synchronized
    fun processedThroughMs(): Long = processedThroughMs

    private fun restore(serialized: String) {
        val root = JSONObject(serialized)
        require(root.getInt("schema_version") == CHECKPOINT_SCHEMA_VERSION) {
            "Unsupported speaker-clustering checkpoint version."
        }
        val cursor = root.getLong("processed_through_ms")
        val next = root.getInt("next_speaker_number")
        val lastStartValue = root.opt("last_turn_start_ms")
        val restoredLastStart = if (lastStartValue == null || lastStartValue == JSONObject.NULL) null else root.getLong("last_turn_start_ms")
        require(cursor >= 0 && next > 0 && (restoredLastStart == null || restoredLastStart >= 0 && restoredLastStart <= cursor)) { "Invalid speaker-clustering checkpoint cursor." }
        val array = root.getJSONArray("clusters")
        require(array.length() <= MAXIMUM_SPEAKERS_HARD_LIMIT) { "Checkpoint exceeds the supported speaker limit." }
        val restored = linkedMapOf<String, Cluster>()
        var dimensions: Int? = null
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val id = item.getString("id")
            require(id.matches(Regex("speaker-[0-9]{4,}")) && id !in restored) {
                "Invalid or duplicate speaker identity in checkpoint."
            }
            val observations = item.getInt("observations")
            require(observations > 0) { "Invalid speaker observation count." }
            val values = item.getJSONArray("centroid")
            require(values.length() in 2..MAX_EMBEDDING_DIMENSIONS) { "Invalid speaker centroid dimensions." }
            require(dimensions == null || dimensions == values.length()) { "Checkpoint has inconsistent embedding dimensions." }
            dimensions = values.length()
            val vector = FloatArray(values.length()) { values.getDouble(it).toFloat() }
            val normalized = normalized(vector)
            for (i in vector.indices) require(kotlin.math.abs(normalized[i] - vector[i]) < 0.002f) {
                "Checkpoint centroid is not normalized."
            }
            restored[id] = Cluster(id, observations, vector)
        }
        require(next > (restored.keys.maxOfOrNull { it.substringAfter('-').toInt() } ?: 0)) {
            "Checkpoint speaker sequence would reuse an existing identity."
        }
        if (maximumSpeakers == 1 && restored.size > 1) {
            // Migrate older multi-speaker checkpoints into the single narrator identity.
            // Weighted centroid merging preserves the learned voice direction and lets a
            // resumed job continue without reprocessing the entire source audiobook.
            val first = restored.values.first()
            val combined = DoubleArray(first.centroid.size)
            var observations = 0
            restored.values.forEach { cluster ->
                require(cluster.centroid.size == combined.size) { "Checkpoint has inconsistent embedding dimensions." }
                cluster.centroid.forEachIndexed { index, value ->
                    combined[index] += value.toDouble() * cluster.observations
                }
                observations = Math.addExact(observations, cluster.observations)
            }
            val merged = normalized(FloatArray(combined.size) { combined[it].toFloat() })
            clusters["speaker-0001"] = Cluster("speaker-0001", observations, merged)
            nextSpeakerNumber = 2
            embeddingDimensions = merged.size
        } else {
            require(restored.size <= maximumSpeakers) { "Checkpoint exceeds configured speaker limit." }
            clusters.putAll(restored)
            nextSpeakerNumber = next
            embeddingDimensions = dimensions
        }
        processedThroughMs = cursor
        lastTurnStartMs = restoredLastStart ?: 0L
        hasProcessedTurn = restoredLastStart != null
    }

    private fun updateCentroid(cluster: Cluster, incoming: FloatArray) {
        val count = cluster.observations.toDouble()
        val updated = FloatArray(incoming.size) { index ->
            ((cluster.centroid[index] * count + incoming[index]) / (count + 1.0)).toFloat()
        }
        cluster.centroid = normalized(updated)
        cluster.observations++
    }

    private fun normalized(input: FloatArray): FloatArray {
        require(input.size in 2..MAX_EMBEDDING_DIMENSIONS) { "Speaker embedding dimensions are invalid." }
        require(input.all { it.isFinite() }) { "Speaker embedding contains a non-finite value." }
        val norm = sqrt(input.sumOf { it.toDouble() * it.toDouble() })
        require(norm > 1e-8 && norm.isFinite()) { "Speaker embedding has zero magnitude." }
        return FloatArray(input.size) { (input[it] / norm).toFloat() }
    }

    private fun cosine(left: FloatArray, right: FloatArray): Double {
        require(left.size == right.size) { "Speaker embedding dimensions changed." }
        return left.indices.sumOf { left[it].toDouble() * right[it].toDouble() }.coerceIn(-1.0, 1.0)
    }

    companion object {
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.72
        const val DEFAULT_MAXIMUM_SPEAKERS = 64
        private const val MAXIMUM_SPEAKERS_HARD_LIMIT = 256
        private const val MAX_EMBEDDING_DIMENSIONS = 4096
        private const val CHECKPOINT_SCHEMA_VERSION = 1
    }
}
