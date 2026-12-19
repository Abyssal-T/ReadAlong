package com.example.readalong.data.generator

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeneratorProjectArchiveTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val databases = mutableListOf<GeneratorDatabase>()
    private val createdFiles = mutableListOf<File>()

    @After fun cleanup() {
        databases.forEach { it.close() }
        createdFiles.asReversed().forEach { it.delete() }
    }

    @Test fun roundTripRestoresSourceChapterAndVerifiedAudioWithoutOverwriting() = runBlocking {
        val sourceBytes = "test epub payload".toByteArray()
        val source = File(context.cacheDir, "archive-test-${System.nanoTime()}.epub").apply {
            writeBytes(sourceBytes)
            createdFiles += this
        }
        val sourceSha = sha256(sourceBytes)
        val projectId = "archive-test-${System.nanoTime()}"
        val now = System.currentTimeMillis()
        val segmentId = "segment-${System.nanoTime()}"
        val audioBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val audioSha = sha256(audioBytes)
        val audioRelative = "segments/$segmentId-$audioSha.audio"
        val castId = "cast-$projectId"
        val voiceId = "voice-$projectId"
        val voiceBytes = byteArrayOf(9, 8, 7, 6)
        val voiceSha = sha256(voiceBytes)
        val voiceRelative = "$voiceId/reference-$voiceSha.wav"
        val exportId = "export-$projectId"
        val exportBytes = byteArrayOf(11, 12, 13, 14, 15)
        val exportSha = sha256(exportBytes)

        val sourceDb = newDatabase()
        val sourceDao = sourceDb.generatorDao()
        sourceDao.importProject(
            GeneratorProjectEntity(
                id = projectId,
                title = "Archive test",
                sourceFingerprint = sourceSha,
                sourceEpubPath = source.absolutePath,
                createdAt = now,
                updatedAt = now,
            )
        )
        val chapterId = "chapter-$projectId"
        sourceDao.importChapters(
            listOf(GeneratorChapterEntity(chapterId, projectId, 0, "Chapter 1", 0, 100))
        )
        sourceDao.importSegments(
            listOf(
                GeneratorSegmentEntity(
                    id = segmentId,
                    projectId = projectId,
                    chapterId = chapterId,
                    stableKey = "stable-$segmentId",
                    ordinal = 0,
                    sourceText = "A short line.",
                    speakerId = castId,
                    voiceProfileId = voiceId,
                    audioPath = audioRelative,
                    audioSha256 = audioSha,
                    status = "audio_ready",
                    updatedAt = now,
                )
            )
        )
        sourceDao.importCast(
            listOf(
                GeneratorCastEntity(
                    id = castId,
                    projectId = projectId,
                    displayName = "Mira",
                    identityKind = "character",
                    voiceProfileId = voiceId,
                    createdAt = now,
                    updatedAt = now,
                )
            )
        )
        sourceDao.importVoiceProfiles(
            listOf(
                GeneratorVoiceProfileEntity(
                    id = voiceId,
                    projectId = projectId,
                    castMemberId = castId,
                    designPrompt = "Warm, measured voice",
                    referenceAudioPath = voiceRelative,
                    referenceAudioSha256 = voiceSha,
                    fingerprint = "fingerprint-$voiceId",
                    status = "ready",
                    createdAt = now,
                    updatedAt = now,
                )
            )
        )
        sourceDao.importExports(
            listOf(
                GeneratorExportEntity(
                    id = exportId,
                    projectId = projectId,
                    filePath = File(context.filesDir, "generator_exports/$exportId.m4b").absolutePath,
                    sha256 = exportSha,
                    bytes = exportBytes.size.toLong(),
                    durationMs = 10_000,
                    chapterCount = 1,
                    createdAt = now,
                )
            )
        )
        val audioFile = File(context.filesDir, "audiobook-generator/$audioRelative").apply {
            parentFile?.mkdirs()
            writeBytes(audioBytes)
            createdFiles += this
        }
        val voiceFile = File(context.filesDir, "audiobook-generator/voice-profiles/$voiceRelative").apply {
            parentFile?.mkdirs()
            writeBytes(voiceBytes)
            createdFiles += this
        }
        val exportFile = File(context.filesDir, "generator_exports/$exportId.m4b").apply {
            parentFile?.mkdirs()
            writeBytes(exportBytes)
            createdFiles += this
        }
        val archive = File(context.cacheDir, "archive-test-${System.nanoTime()}.zip")
        createdFiles += archive
        val sourceArchiveService = GeneratorProjectArchive(
            context,
            sourceDb,
            GeneratorAudioStore(context, sourceDb),
            GeneratorVoiceAssetStore(context),
        )
        val exported = sourceArchiveService.export(projectId, archive)
        assertTrue(exported.bytes > 0)
        assertTrue(archive.isFile)

        val destinationDb = newDatabase()
        val destinationArchiveService = GeneratorProjectArchive(
            context,
            destinationDb,
            GeneratorAudioStore(context, destinationDb),
            GeneratorVoiceAssetStore(context),
        )
        val imported = destinationArchiveService.import(archive)
        assertEquals(projectId, imported.projectId)
        assertEquals("Archive test", destinationDb.generatorDao().project(projectId)?.title)
        assertEquals(chapterId, destinationDb.generatorDao().chapters(projectId).single().id)
        val restoredSegment = destinationDb.generatorDao().segments(projectId).single()
        assertEquals(audioSha, restoredSegment.audioSha256)
        assertTrue(GeneratorAudioStore(context, destinationDb).verifySegment(segmentId))
        assertEquals(voiceSha, destinationDb.generatorDao().voiceProfiles(projectId).single().referenceAudioSha256)
        assertEquals(exportSha, destinationDb.generatorDao().exports(projectId).single().sha256)
        assertEquals(sourceSha, sha256(File(destinationDb.generatorDao().project(projectId)!!.sourceEpubPath).readBytes()))
        val duplicateImport = runCatching { destinationArchiveService.import(archive) }
        assertTrue("Duplicate import must be refused", duplicateImport.isFailure)
        assertEquals("Archive test", destinationDb.generatorDao().project(projectId)?.title)
    }

    private fun newDatabase(): GeneratorDatabase =
        Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { databases += it }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
