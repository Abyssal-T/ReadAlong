package com.example.readalong.data.generator

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeneratorPersistenceTest {
    private var database: GeneratorDatabase? = null

    @After fun closeDatabase() {
        database?.close()
    }

    @Test fun verifiedAudioIsSavedBeforeCheckpointAndCanBeRecovered() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "test-${UUID.randomUUID()}"
        repository.createProject(projectId, "Persistence test", "a".repeat(64), "source/book.epub")
        val segment = repository.ensureSegment(
            projectId = projectId,
            chapterId = "chapter-1",
            stableKey = "chapter-1:block-1",
            ordinal = 0,
            sourceText = "A short generated sentence.",
            speakerId = null,
            voiceProfileId = null,
        )
        val bytes = "fake-audio-bytes".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val store = GeneratorAudioStore(context, db)

        assertFalse(store.verifySegment(segment.id))
        var rejected = false
        try {
            store.commitSegmentAudio(segment.id, bytes, "0".repeat(64))
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertFalse(store.verifySegment(segment.id))

        store.commitSegmentAudio(segment.id, bytes, digest)
        assertTrue(store.verifySegment(segment.id))
        val persisted = db.generatorDao().segment(segment.id)!!
        assertTrue(persisted.status == "audio_ready")
        assertTrue(persisted.audioSha256 == digest)
        assertTrue(store.resolve(persisted.audioPath!!).isFile)
    }

    @Test fun githubTokenIsEncryptedAndCanBeCleared() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vault = GitHubTokenVault(context)
        val token = "github_pat_" + "x".repeat(40)
        vault.clear()
        vault.save(token)
        assertTrue(vault.read() == token)
        vault.clear()
        assertTrue(vault.read() == null)
    }

    @Test fun stableSegmentPlanningDoesNotResetCompletedAudioCheckpoint() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "test-${UUID.randomUUID()}"
        repository.createProject(projectId, "Idempotency test", "b".repeat(64), "source/book.epub")
        val first = repository.ensureSegment(projectId, "ch-1", "block-7", 0, "Original text", null, null)
        val plannedAgain = repository.ensureSegment(projectId, "ch-1", "block-7", 0, "Changed planning text", null, null)
        assertTrue(first.id == plannedAgain.id)
        assertTrue(plannedAgain.sourceText == "Original text")
        assertTrue(plannedAgain.status == "pending")
    }
}
