package com.example.readalong.data.generator

import androidx.annotation.Keep
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Keep
@Entity(
    tableName = "generator_exports",
    indices = [Index(value = ["projectId"]), Index(value = ["sha256"], unique = true)],
)
data class GeneratorExportEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val filePath: String,
    val sha256: String,
    val bytes: Long,
    val durationMs: Long,
    val chapterCount: Int,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "'FULL'") val exportScope: String = "FULL",
    @ColumnInfo(defaultValue = "'[]'") val segmentIdsJson: String = "[]",
)
