package com.example.readalong.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadAlongDatabaseMigrationTest {
    private val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ReadAlongDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun versionTwoPhoneLibraryMigratesToCurrentSchemaWithoutLosingProgress() {
        verifyLegacyLibraryMigration(2)
    }

    @Test
    fun versionThreePhoneLibraryMigratesToCurrentSchemaWithoutLosingProgress() {
        verifyLegacyLibraryMigration(3)
    }

    private fun verifyLegacyLibraryMigration(version: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "readalong-migration-v$version-${System.nanoTime()}.db"
        val bookId = "legacy-book-v$version"

        helper.createDatabase(databaseName, version).apply {
            execSQL(
                "INSERT INTO books (id, title, author, coverUri, description, durationMs, addedAt, isDemo, coverStyle, mediaState) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf(bookId, "Legacy library book", "Legacy author", null, null, 987654L, 123456789L, 0, 0, "NONE"),
            )
            execSQL(
                "INSERT INTO book_progress (bookId, audioPositionMs, isFinished, lastPlayedAt) VALUES (?, ?, ?, ?)",
                arrayOf(bookId, 54321L, 0, 123456790L),
            )
            close()
        }

        val migrated = Room.databaseBuilder(context, ReadAlongDatabase::class.java, databaseName).build()
        try {
            val database = migrated.openHelper.writableDatabase
            assertEquals(READALONG_DATABASE_SCHEMA_VERSION, database.version)
            database.query(
                "SELECT title, durationMs FROM books WHERE id=?",
                arrayOf(bookId),
            ).use { cursor ->
                assertTrue("Legacy book row must survive the migration", cursor.moveToFirst())
                assertEquals("Legacy library book", cursor.getString(0))
                assertEquals(987654L, cursor.getLong(1))
            }
            database.query(
                "SELECT audioPositionMs, isFinished, lastPlayedAt FROM book_progress WHERE bookId=?",
                arrayOf(bookId),
            ).use { cursor ->
                assertTrue("Legacy playback progress must survive the migration", cursor.moveToFirst())
                assertEquals(54321L, cursor.getLong(0))
                assertEquals(0, cursor.getInt(1))
                assertEquals(123456790L, cursor.getLong(2))
            }
        } finally {
            migrated.close()
            context.deleteDatabase(databaseName)
        }
    }
}
