package com.example.readalong.data.generator

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "generator_diarization_state")
data class GeneratorDiarizationStateEntity(
    @PrimaryKey val projectId: String,
    val audioUri: String,
    val durationMs: Long,
    val checkpointJson: String? = null,
    val status: String = "ready",
    val updatedAt: Long,
)

@Entity(
    tableName = "generator_source_speaker_turns",
    indices = [Index("projectId"), Index("speakerId"), Index(value = ["projectId", "stableKey"], unique = true)],
)
data class GeneratorSourceSpeakerTurnEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val stableKey: String,
    val speakerId: String,
    val startMs: Long,
    val endMs: Long,
    val confidence: Double,
    val similarity: Double,
    val updatedAt: Long,
)

/** Aggregate duration used to identify the likely narration voice without loading every turn. */
data class GeneratorSpeakerDurationRow(val speakerId: String, val durationMs: Long)
