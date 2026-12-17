package com.example.readalong.data.generator

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/** Separate database keeps generator iteration isolated from ReadAlong's established library schema. */
@Database(
    entities = [
        GeneratorProjectEntity::class,
        GeneratorChapterEntity::class,
        GeneratorCastEntity::class,
        GeneratorVoiceProfileEntity::class,
        GeneratorSegmentEntity::class,
        GeneratorJobEntity::class,
        GeneratorEventEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class GeneratorDatabase : RoomDatabase() {
    abstract fun generatorDao(): GeneratorDao

    companion object {
        @Volatile private var instance: GeneratorDatabase? = null

        fun get(context: Context): GeneratorDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                GeneratorDatabase::class.java,
                "audiobook-generator.db",
            ).build().also { instance = it }
        }
    }
}
