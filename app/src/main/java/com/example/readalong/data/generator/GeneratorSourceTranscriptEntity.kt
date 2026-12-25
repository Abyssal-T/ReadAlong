package com.example.readalong.data.generator

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Bounded, resumable local ASR output for the selected source audiobook. */
@Entity(tableName = "generator_source_transcripts", indices = [Index("projectId"), Index(value = ["projectId", "startMs"]), Index(value = ["projectId", "speakerId"]) ])
data class GeneratorSourceTranscriptEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val confidence: Double?,
    val speakerId: String?,
    val wordsJson: String,
    val updatedAt: Long,
)
