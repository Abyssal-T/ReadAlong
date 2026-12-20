package com.example.readalong.data.generator

import android.content.Context
import androidx.room.Room
import com.example.readalong.data.local.ReadAlongDatabase
import com.example.readalong.domain.epub.EpubParser
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.ZipInputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeneratorProjectArchiveTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val databases = mutableListOf<GeneratorDatabase>()
    private val libraryDatabases = mutableListOf<ReadAlongDatabase>()
    private val createdFiles = mutableListOf<File>()

    @After fun cleanup() {
        databases.forEach { it.close() }
        libraryDatabases.forEach { it.close() }
        createdFiles.asReversed().forEach { it.delete() }
    }

    @Test fun roundTripRestoresSourceChapterAndVerifiedAudioWithoutOverwriting() = runBlocking {
        val source = File(context.cacheDir, "archive-test-${System.nanoTime()}.epub").apply {
            createdFiles += this
        }
        writeMinimalEpub(source)
        var parsedBlockCount = 0
        EpubParser().parseStreaming(source, { }) { batch -> parsedBlockCount += batch.size }
        assertTrue(parsedBlockCount > 0)
        val sourceSha = sha256(source.readBytes())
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
            listOf(GeneratorChapterEntity(chapterId, projectId, 0, "Chapter 1", 0, parsedBlockCount))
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

        // A damaged audio asset must be rejected before any project row or asset is installed.
        val corruptedArchive = File(context.cacheDir, "corrupt-archive-test-${System.nanoTime()}.zip")
        createdFiles += corruptedArchive
        var corruptedAsset = false
        ZipInputStream(archive.inputStream()).use { input ->
            ZipOutputStream(FileOutputStream(corruptedArchive)).use { output ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val bytes = input.readBytes()
                    output.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "assets/audio/$audioRelative" && bytes.isNotEmpty()) {
                        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
                        corruptedAsset = true
                    }
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
        assertTrue("Test archive must contain the target audio asset", corruptedAsset)
        val rejectedDb = newDatabase()
        val rejectedService = GeneratorProjectArchive(
            context,
            rejectedDb,
            GeneratorAudioStore(context, rejectedDb),
            GeneratorVoiceAssetStore(context),
        )
        assertTrue("Corrupt asset checksum must reject the import", runCatching {
            rejectedService.import(corruptedArchive)
        }.isFailure)
        assertEquals(null, rejectedDb.generatorDao().project(projectId))
        assertTrue("Rejected imports must not leave the source EPUB installed", !File(
            context.filesDir,
            "generator_imports/$projectId.epub",
        ).exists())

        val destinationDb = newDatabase()
        val destinationArchiveService = GeneratorProjectArchive(
            context,
            destinationDb,
            GeneratorAudioStore(context, destinationDb),
            GeneratorVoiceAssetStore(context),
        )
        val concurrentImports = coroutineScope {
            listOf(
                async { runCatching { destinationArchiveService.import(archive) } },
                async { runCatching { destinationArchiveService.import(archive) } },
            ).map { it.await() }
        }
        assertEquals("Only one concurrent import may publish a project", 1, concurrentImports.count { it.isSuccess })
        val imported = concurrentImports.single { it.isSuccess }.getOrThrow()
        assertEquals(projectId, imported.projectId)
        assertEquals("Archive test", destinationDb.generatorDao().project(projectId)?.title)
        assertEquals(chapterId, destinationDb.generatorDao().chapters(projectId).single().id)
        val restoredSegment = destinationDb.generatorDao().segments(projectId).single()
        assertEquals(audioSha, restoredSegment.audioSha256)
        assertTrue(GeneratorAudioStore(context, destinationDb).verifySegment(segmentId))
        assertEquals(voiceSha, destinationDb.generatorDao().voiceProfiles(projectId).single().referenceAudioSha256)
        assertEquals(exportSha, destinationDb.generatorDao().exports(projectId).single().sha256)
        val restoredProject = destinationDb.generatorDao().project(projectId)!!
        assertEquals(null, restoredProject.sourceBookId)
        assertEquals(null, restoredProject.sourceEditionId)
        assertEquals(sourceSha, sha256(File(restoredProject.sourceEpubPath).readBytes()))
        assertEquals(parsedBlockCount, destinationDb.generatorDao().sourceBlockCount(projectId))
        assertEquals("A rejected concurrent import must not clear the successful source index", parsedBlockCount, destinationDb.generatorDao().sourceBlockCount(projectId))
        val libraryDb = Room.inMemoryDatabaseBuilder(context, ReadAlongDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also { libraryDatabases += it }
        val reader = GeneratorChapterReader(libraryDb, destinationDb)
        val textChunk = reader.readTextChunk(projectId, chapterId, 0, maxChars = 4_000)
        assertTrue(textChunk.text.contains("A short line."))
        assertTrue(reader.readPage(projectId, chapterId, 0).isNotEmpty())
        val duplicateImport = runCatching { destinationArchiveService.import(archive) }
        assertTrue("Duplicate import must be refused", duplicateImport.isFailure)
        assertEquals("Archive test", destinationDb.generatorDao().project(projectId)?.title)
    }

    @Test fun rejectsZipPathTraversalBeforeWritingOutsidePrivateStorage() = runBlocking {
        val database = newDatabase()
        val archive = File(context.cacheDir, "path-traversal-${System.nanoTime()}.zip")
        createdFiles += archive
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("../outside-readalong-project.txt"))
            zip.write("must not be extracted".toByteArray())
            zip.closeEntry()
        }
        val service = GeneratorProjectArchive(
            context,
            database,
            GeneratorAudioStore(context, database),
            GeneratorVoiceAssetStore(context),
        )

        assertTrue("Traversal entry must be rejected", runCatching { service.import(archive) }.isFailure)
        assertTrue(!File(context.cacheDir.parentFile, "outside-readalong-project.txt").exists())
        assertEquals(null, database.generatorDao().project("path-traversal"))
    }

    private fun writeMinimalEpub(file: File) {
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            val mimetype = "application/epub+zip".toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(mimetype) }
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mimetype.size.toLong()
                compressedSize = mimetype.size.toLong()
                this.crc = crc.value
            })
            zip.write(mimetype)
            zip.closeEntry()
            fun entry(name: String, value: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>""".trimIndent(),
            )
            entry(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="bookid">urn:uuid:archive-test</dc:identifier>
                    <dc:title>Archive Test</dc:title><dc:language>en</dc:language>
                  </metadata>
                  <manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
                  <spine><itemref idref="chapter"/></spine>
                </package>""".trimIndent(),
            )
            entry(
                "OEBPS/chapter.xhtml",
                """<?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter 1</title></head>
                <body><h1>Chapter 1</h1><p>A short line.</p></body></html>""".trimIndent(),
            )
        }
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
