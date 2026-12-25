package com.example.readalong.data.generator

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

const val GENERATOR_DATABASE_SCHEMA_VERSION = 8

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
        GeneratorExportEntity::class,
        GeneratorSourceBlockEntity::class,
        GeneratorDiarizationStateEntity::class,
        GeneratorSourceSpeakerTurnEntity::class,
        GeneratorSourceTranscriptEntity::class,
    ],
    version = GENERATOR_DATABASE_SCHEMA_VERSION,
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
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                .build().also { instance = it }
        }

        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS generator_source_transcripts (id TEXT NOT NULL, projectId TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, text TEXT NOT NULL, confidence REAL, speakerId TEXT, wordsJson TEXT NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(id))")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_transcripts_projectId ON generator_source_transcripts(projectId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_transcripts_projectId_startMs ON generator_source_transcripts(projectId, startMs)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_transcripts_projectId_speakerId ON generator_source_transcripts(projectId, speakerId)")
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS generator_diarization_state (projectId TEXT NOT NULL, audioUri TEXT NOT NULL, durationMs INTEGER NOT NULL, checkpointJson TEXT, status TEXT NOT NULL DEFAULT 'ready', updatedAt INTEGER NOT NULL, PRIMARY KEY(projectId))")
                database.execSQL("CREATE TABLE IF NOT EXISTS generator_source_speaker_turns (id TEXT NOT NULL, projectId TEXT NOT NULL, stableKey TEXT NOT NULL, speakerId TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, confidence REAL NOT NULL, similarity REAL NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(id))")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_speaker_turns_projectId ON generator_source_speaker_turns(projectId)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_speaker_turns_speakerId ON generator_source_speaker_turns(speakerId)")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_generator_source_speaker_turns_projectId_stableKey ON generator_source_speaker_turns(projectId, stableKey)")
            }
        }

        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE generator_exports ADD COLUMN exportScope TEXT NOT NULL DEFAULT 'FULL'")
                database.execSQL("ALTER TABLE generator_exports ADD COLUMN segmentIdsJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS generator_source_blocks (projectId TEXT NOT NULL, ordinal INTEGER NOT NULL, spine INTEGER NOT NULL, href TEXT NOT NULL, text TEXT NOT NULL, kind TEXT NOT NULL, stylesJson TEXT NOT NULL DEFAULT '[]', centered INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(projectId, ordinal))")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_source_blocks_projectId_spine ON generator_source_blocks(projectId, spine)")
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE generator_cast ADD COLUMN analysisEvidence TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE generator_cast ADD COLUMN analysisConfidence REAL NOT NULL DEFAULT 0.0")
            }
        }

        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE generator_cast ADD COLUMN aliasesJson TEXT NOT NULL DEFAULT '[]'")
                database.execSQL("ALTER TABLE generator_cast ADD COLUMN identityLocked INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE generator_cast ADD COLUMN castRole TEXT NOT NULL DEFAULT 'character'")
            }
        }

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS generator_exports (" +
                        "id TEXT NOT NULL, projectId TEXT NOT NULL, filePath TEXT NOT NULL, " +
                        "sha256 TEXT NOT NULL, bytes INTEGER NOT NULL, durationMs INTEGER NOT NULL, " +
                        "chapterCount INTEGER NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(id))"
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS index_generator_exports_projectId ON generator_exports(projectId)")
                database.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_generator_exports_sha256 ON generator_exports(sha256)")
            }
        }
    }
}
