package com.example.readalong.data.generator

import androidx.annotation.Keep
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Phone-authoritative records for full-cast audiobook production. Audio bytes live in app-private files. */
@Keep
@Entity(tableName = "generator_projects")
data class GeneratorProjectEntity(
    @PrimaryKey val id: String,
    val title: String,
    val sourceFingerprint: String,
    val sourceEpubPath: String,
    val sourceBookId: String? = null,
    val sourceEditionId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val status: String = "draft",
    val schemaVersion: Int = 1,
)

@Keep
@Entity(tableName = "generator_chapters", indices = [Index(value = ["projectId"]), Index(value = ["projectId", "ordinal"], unique = true)])
data class GeneratorChapterEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val ordinal: Int,
    val title: String,
    val sourceStart: Int,
    val sourceEnd: Int,
    val analysisJson: String? = null,
    val status: String = "pending",
)

@Keep
@Entity(tableName = "generator_cast", indices = [Index(value = ["projectId"])])
data class GeneratorCastEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val displayName: String,
    val identityKind: String,
    val genderPresentation: String = "neutral",
    val voiceProfileId: String? = null,
    val notes: String = "",
    /** AI-observed evidence is separate from user-authored identity notes. */
    @ColumnInfo(defaultValue = "''") val analysisEvidence: String = "",
    @ColumnInfo(defaultValue = "0.0") val analysisConfidence: Double = 0.0,
    /** User-maintained alternate names stay attached to the canonical cast ID. */
    @ColumnInfo(defaultValue = "'[]'") val aliasesJson: String = "[]",
    /** Locked identities are not silently altered by later chapter analysis. */
    @ColumnInfo(defaultValue = "0") val identityLocked: Boolean = false,
    /** character, narrator, or incidental */
    @ColumnInfo(defaultValue = "'character'") val castRole: String = "character",
    val createdAt: Long,
    val updatedAt: Long,
)

@Keep
@Entity(tableName = "generator_voice_profiles", indices = [Index(value = ["projectId"]), Index(value = ["castMemberId"])])
data class GeneratorVoiceProfileEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val castMemberId: String?,
    val designPrompt: String,
    val referenceAudioPath: String? = null,
    val referenceAudioSha256: String? = null,
    val referenceTranscript: String? = null,
    val reusablePromptPath: String? = null,
    val reusablePromptSha256: String? = null,
    val provider: String = "qwen3-tts",
    val modelVersion: String = "",
    val fingerprint: String,
    val status: String = "planned",
    val createdAt: Long,
    val updatedAt: Long,
)

@Keep
@Entity(tableName = "generator_segments", indices = [Index(value = ["projectId"]), Index(value = ["chapterId"]), Index(value = ["voiceProfileId"]), Index(value = ["projectId", "stableKey"], unique = true)])
data class GeneratorSegmentEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val chapterId: String,
    val stableKey: String,
    val ordinal: Int,
    val sourceText: String,
    val speakerId: String?,
    val voiceProfileId: String?,
    val audioPath: String? = null,
    val audioSha256: String? = null,
    val alignmentJson: String? = null,
    val status: String = "pending",
    val attemptCount: Int = 0,
    val updatedAt: Long,
)

@Keep
@Entity(tableName = "generator_jobs", indices = [Index(value = ["projectId"]), Index(value = ["segmentId"]), Index(value = ["status"]), Index(value = ["projectId", "idempotencyKey"], unique = true)])
data class GeneratorJobEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val segmentId: String?,
    val operation: String,
    val idempotencyKey: String,
    val remoteRunId: Long? = null,
    val status: String = "queued",
    val lastError: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Keep
@Entity(tableName = "generator_events", indices = [Index(value = ["projectId"]), Index(value = ["createdAt"])])
data class GeneratorEventEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val jobId: String?,
    val segmentId: String?,
    val level: String,
    val eventType: String,
    val message: String,
    val detailsJson: String? = null,
    val createdAt: Long,
)


/** Source EPUB text blocks retained for portable projects restored without a library book entry. */
@Entity(tableName = "generator_source_blocks", primaryKeys = ["projectId", "ordinal"], indices = [Index(value = ["projectId", "spine"])])
data class GeneratorSourceBlockEntity(
    val projectId: String,
    val ordinal: Int,
    val spine: Int,
    val href: String,
    val text: String,
    val kind: String,
    @ColumnInfo(defaultValue = "'[]'") val stylesJson: String = "[]",
    @ColumnInfo(defaultValue = "0") val centered: Boolean = false,
)
