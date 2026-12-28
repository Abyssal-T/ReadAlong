package com.example.readalong.data.generator

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.readalong.data.local.BookEntity
import com.example.readalong.data.local.ImportedEpubBlockEntity
import com.example.readalong.data.local.ImportedEpubEntity
import com.example.readalong.data.local.ReadAlongDatabase
import com.example.readalong.domain.model.TranscriptSegment
import com.example.readalong.domain.model.TranscriptWord
import com.example.readalong.domain.transcription.TranscriptionEngine
import com.example.readalong.domain.transcription.TranscriptionInput
import kotlinx.coroutines.flow.flowOf
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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


    @Test fun m4bExportIsVerifiedAndStoredInPrivatePhoneStorage() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "export-${UUID.randomUUID()}"
        repository.createProject(projectId, "Export test", "7".repeat(64), "/private/export.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter 1", 0, 100)
        val segment = repository.ensureSegment(
            projectId = projectId,
            chapterId = chapter.id,
            stableKey = "chapter-1:block-1",
            ordinal = 0,
            sourceText = "A short generated sentence.",
            speakerId = null,
            voiceProfileId = null,
        )
        val source = File(context.cacheDir, "test-${UUID.randomUUID()}.m4b")
        val bytes = "fake-m4b-container".toByteArray()
        source.writeBytes(bytes)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val store = GeneratorM4BExportStore(context, repository)
        val export = store.commitExport(
            projectId,
            source,
            sha,
            durationMs = 1_000,
            chapterCount = 1,
            exportScope = GeneratorM4BExportScope.CURRENT_PROGRESS.wireValue,
            segmentIds = listOf(segment.id),
        )
        assertEquals(GeneratorM4BExportScope.CURRENT_PROGRESS.wireValue, export.exportScope)
        assertEquals(listOf(segment.id), (0 until org.json.JSONArray(export.segmentIdsJson).length()).map {
            org.json.JSONArray(export.segmentIdsJson).getString(it)
        })
        assertTrue(store.verifyExport(export.id))
        assertTrue(store.resolve(export).isFile)
        store.resolve(export).writeBytes("tampered".toByteArray())
        assertFalse(store.verifyExport(export.id))
        assertTrue(store.deleteExport(export.id))
        assertTrue(repository.getExport(export.id) == null)
        source.delete()
    }

    @Test fun repeatedIdenticalDialogueKeepsEachUtterancesSpeaker() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val library = Room.inMemoryDatabaseBuilder(context, ReadAlongDatabase::class.java)
            .allowMainThreadQueries().build()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        try {
            val repository = GeneratorRepository(db)
            val projectId = "repeat-dialogue-${UUID.randomUUID()}"
            repository.createProject(projectId, "Repeated dialogue", "c".repeat(64), "/private/repeat.epub")
            val mira = repository.createConfirmedCastMember(projectId, "Mira")
            val kai = repository.createConfirmedCastMember(projectId, "Kai")
            val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 1)
            val source = "“I know.” Mira answered. “I know.” Kai replied."
            db.generatorDao().putSourceBlocks(listOf(
                GeneratorSourceBlockEntity(projectId, 0, 0, "chapter.xhtml", source, "P")
            ))
            val analysis = """{"chapter_id":"${chapter.id}","entities":[],"dialogue":[{"quote":"I know.","speaker_name":"Mira","matched_speaker_id":"${mira.id}","resolved_speaker_id":"${mira.id}","confidence":0.99},{"quote":"I know.","speaker_name":"Kai","matched_speaker_id":"${kai.id}","resolved_speaker_id":"${kai.id}","confidence":0.99}],"unresolved_references":[],"chunk":{"chunk_index":0,"block_offset":0,"char_offset":0,"next_block_offset":1,"next_char_offset":0,"end_reached":true}}"""
            repository.saveChapterAnalysis(projectId, chapter.id, analysis)
            val reader = GeneratorChapterReader(library, db)
            GeneratorChapterSegmentPlanner(repository, reader).planChapter(projectId, chapter.id)
            val dialogueSegments = repository.getChapterSegments(projectId, chapter.id)
                .filter { it.sourceText.contains("I know.") }
            assertEquals(listOf(mira.id, kai.id), dialogueSegments.map { it.speakerId })
        } finally {
            library.close()
        }
    }

    @Test fun voiceProfileWithoutReusablePromptCannotBeAssignedToCharacter() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "voice-readiness-${UUID.randomUUID()}"
        repository.createProject(projectId, "Voice readiness", "b".repeat(64), "/private/voice.epub")
        val cast = repository.createConfirmedCastMember(projectId, "Mira")
        val now = System.currentTimeMillis()
        val incomplete = GeneratorVoiceProfileEntity(
            id = "voice-${UUID.randomUUID()}",
            projectId = projectId,
            castMemberId = cast.id,
            designPrompt = "A calm, measured voice.",
            referenceAudioPath = "voices/reference.wav",
            referenceAudioSha256 = "a".repeat(64),
            reusablePromptPath = null,
            reusablePromptSha256 = null,
            fingerprint = "voice-fingerprint",
            status = "ready",
            createdAt = now,
            updatedAt = now,
        )
        repository.saveVoiceProfile(incomplete)
        var rejected = false
        try {
            repository.assignVoiceProfile(cast.id, incomplete.id)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("A reference-only voice must not be presented as generation-ready.", rejected)
        assertEquals(null, repository.getCastMember(cast.id)?.voiceProfileId)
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
        val savedAudio = store.resolve(persisted.audioPath!!)
        assertTrue(savedAudio.isFile)
        assertTrue(store.deleteSegmentAudio(segment.id))
        assertFalse(savedAudio.exists())
        assertTrue(db.generatorDao().segment(segment.id)?.audioPath == null)
        assertEquals(1, repository.deleteSegments(listOf(segment.id)))
        assertTrue(repository.getSegment(segment.id) == null)
    }


    @Test fun androidPayloadEnvelopeRoundTripsWithAesGcm() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vault = GeneratorPayloadKeyVault(context)
        val key = vault.generateBase64Key()
        vault.save(key)
        assertTrue(vault.read() == key)

        val plaintext = """{"schema_version":1,"project_id":"project-1"}""".toByteArray()
        val encrypted = GeneratorPayloadCipher.encrypt(plaintext, key)
        val envelope = JSONObject(String(encrypted, Charsets.UTF_8))
        assertTrue(envelope.getString("encryption") == "AES-256-GCM")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(Base64.decode(key, Base64.DEFAULT), "AES"),
            GCMParameterSpec(128, Base64.decode(envelope.getString("nonce"), Base64.NO_WRAP)),
        )
        cipher.updateAAD("readalong-audiobook-generator:v1".toByteArray(Charsets.UTF_8))
        val decoded = cipher.doFinal(Base64.decode(envelope.getString("ciphertext"), Base64.NO_WRAP))
        assertTrue(decoded.contentEquals(plaintext))
        vault.clear()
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


    @Test fun epubChapterIndexUsesBoundedPagesAndSpineFallback() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val library = Room.inMemoryDatabaseBuilder(context, ReadAlongDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val generator = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val bookId = "index-book-${UUID.randomUUID()}"
            val editionId = "edition-1"
            library.bookDao().insertBooks(
                listOf(BookEntity(bookId, "Indexed book", null, null, null, null, 0L, false, 0))
            )
            library.importedEpubDao().put(
                ImportedEpubEntity(bookId, editionId, "file:///tmp/test.epub", "Indexed book",
                    "READY", "Ready", "EPUB", 0, 0, 0, 0, 0, System.currentTimeMillis())
            )
            library.importedEpubDao().putBlocks((0 until 60).map { ordinal ->
                val spine = when {
                    ordinal < 20 -> 0
                    ordinal < 45 -> 1
                    else -> 2
                }
                ImportedEpubBlockEntity(
                    bookId, editionId, ordinal, spine, "chapter-$spine.xhtml#p$ordinal",
                    "Text block $ordinal", "P", "[]", false, "[]", -1, -1, 0f,
                )
            })
            val projectId = "index-${UUID.randomUUID()}"
            val repository = GeneratorRepository(generator)
            repository.createProject(projectId, "Indexed book", "c".repeat(64), "/private/book.epub", bookId, editionId)
            val progress = mutableListOf<Int>()
            val chapters = GeneratorEpubIndexer(library, repository, pageSize = 25)
                .index(projectId, bookId, editionId) { done, _ -> progress += done }

            assertTrue(chapters.size == 3)
            assertTrue(chapters.map { it.sourceStart to it.sourceEnd } == listOf(0 to 20, 20 to 45, 45 to 60))
            assertTrue(progress == listOf(25, 50, 60))

            val reader = GeneratorChapterReader(library, generator, maxPageSize = 10)
            val secondChapter = chapters[1]
            val firstPage = reader.readPage(projectId, secondChapter.id, 0, 10)
            val secondPage = reader.readPage(projectId, secondChapter.id, 10, 10)
            val lastPage = reader.readPage(projectId, secondChapter.id, 20, 10)
            assertTrue(firstPage.map { it.ordinal } == (20 until 30).toList())
            assertTrue(secondPage.map { it.ordinal } == (30 until 40).toList())
            assertTrue(lastPage.map { it.ordinal } == (40 until 45).toList())
            assertTrue(reader.readPage(projectId, secondChapter.id, 25, 10).isEmpty())

            val firstTextChunk = reader.readTextChunk(projectId, secondChapter.id, 0, maxChars = 15, maxBlocks = 5)
            assertTrue(firstTextChunk.text.length == 15)
            assertTrue(firstTextChunk.nextBlockOffset == 1)
            assertTrue(firstTextChunk.nextCharOffset == 1)
            val continuation = reader.readTextChunk(
                projectId,
                secondChapter.id,
                firstTextChunk.nextBlockOffset,
                firstTextChunk.nextCharOffset,
                maxChars = 15,
                maxBlocks = 5,
            )
            assertTrue(continuation.text.startsWith("ext block 21"))
        } finally {
            library.close()
            generator.close()
        }
    }








    @Test fun transferBrokerTokenIsEncryptedAndEndpointIsValidated() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vault = GeneratorTransferBrokerVault(context)
        vault.save("https://broker.example", "broker-token-".padEnd(40, 'x'))
        val config = vault.read()
        assertTrue(config?.endpoint == "https://broker.example")
        assertTrue(config?.token == "broker-token-".padEnd(40, 'x'))
        var rejected = false
        try {
            vault.save("http://insecure.example", "broker-token-".padEnd(40, 'x'))
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        vault.clear()
        assertTrue(vault.read() == null)
    }


    @Test fun chapterAnalysisChunksMergeWithoutDuplicatingCastIdentity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "chunk-merge-${UUID.randomUUID()}"
        repository.createProject(projectId, "Chunk merge", "8".repeat(64), "/private/chunks.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val first = """{"chapter_id":"${chapter.id}","entities":[{"canonical_name":"Mira","is_character":true,"is_possible_speaker":true,"gender_presentation":"unknown","description_evidence":"Named in the first excerpt.","voice_notes":"","confidence":0.9}],"dialogue":[{"quote":"Hello.","speaker_name":"Mira","matched_speaker_id":"","attribution_evidence":"Dialogue tag.","confidence":0.9}],"unresolved_references":["the stranger","the sealed door"],"chunk":{"chunk_index":0,"block_offset":0,"char_offset":0,"next_block_offset":4,"next_char_offset":0,"end_reached":false}}"""
        repository.saveChapterAnalysis(projectId, chapter.id, first)
        val castMember = repository.getCastMembers(projectId).single()
        val second = """{"chapter_id":"${chapter.id}","entities":[{"canonical_name":"Mira","is_character":true,"is_possible_speaker":true,"gender_presentation":"feminine","description_evidence":"Further textual evidence.","voice_notes":"Measured delivery.","confidence":0.95}],"dialogue":[{"quote":"I remember.","speaker_name":"Mira","matched_speaker_id":"${castMember.id}","attribution_evidence":"Known cast match.","confidence":0.98}],"unresolved_references":["the sealed door","unknown name"],"chunk":{"chunk_index":1,"block_offset":4,"char_offset":0,"next_block_offset":10,"next_char_offset":0,"end_reached":true}}"""
        repository.saveChapterAnalysis(projectId, chapter.id, second)

        val saved = repository.getChapter(chapter.id)!!
        val analysis = org.json.JSONObject(saved.analysisJson!!)
        assertTrue(saved.status == "analyzed")
        assertTrue(analysis.optBoolean("complete"))
        assertTrue(analysis.optInt("last_chunk_index") == 1)
        assertTrue(analysis.optJSONArray("chunks")!!.length() == 2)
        assertTrue(analysis.optJSONArray("entities")!!.length() == 1)
        assertTrue(analysis.optJSONArray("dialogue")!!.length() == 2)
        assertTrue(analysis.optJSONArray("unresolved_references")!!.length() == 3)
        assertTrue(repository.getCastMembers(projectId).size == 1)
        assertTrue(repository.getCastMembers(projectId).single().id == castMember.id)
        assertTrue(repository.getCastMembers(projectId).single().genderPresentation == "feminine")
    }

    @Test fun temporaryGeminiArtifactIsSavedIntoLocalChapterRecord() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "artifact-${UUID.randomUUID()}"
        repository.createProject(projectId, "Artifact test", "9".repeat(64), "/private/artifact.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 1)
        val now = System.currentTimeMillis()
        val job = GeneratorJobEntity(
            id = "analysis-job-${UUID.randomUUID()}",
            projectId = projectId,
            segmentId = null,
            operation = "analyze-chapter",
            idempotencyKey = "analysis-artifact-key",
            createdAt = now,
            updatedAt = now,
        )
        repository.enqueueJob(job)
        repository.recordJobResult(job.id, "succeeded", remoteRunId = 9876L)
        val resultJson = """{"chapter_id":"${chapter.id}","entities":[{"canonical_name":"Mira","is_character":true,"is_possible_speaker":true,"gender_presentation":"unknown","description_evidence":"A named character.","voice_notes":"Calm, measured phrasing.","confidence":0.95}],"dialogue":[{"quote":"Hello.","speaker_name":"Mira","matched_speaker_id":"","attribution_evidence":"Clear dialogue tag.","confidence":0.95}],"unresolved_references":[],"chunk":{"chunk_index":0,"block_offset":0,"char_offset":0,"next_block_offset":1,"next_char_offset":0,"end_reached":true}}"""
        val zipBytes = ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                zip.putNextEntry(ZipEntry("generator-result.json"))
                zip.write(resultJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
        val artifacts = object : GeneratorArtifactSource {
            override suspend fun listArtifacts(runId: Long) = listOf(
                GeneratorArtifact(
                    id = 123L,
                    name = "generator-result-${job.id}",
                    sizeBytes = zipBytes.size.toLong(),
                    expired = false,
                    expiresAt = "2026-12-24T00:00:00Z",
                )
            )
            override suspend fun downloadArtifactZip(artifactId: Long) = zipBytes
            override suspend fun deleteArtifact(artifactId: Long) { }
        }
        val runs = object : GeneratorWorkflowRunSource {
            override suspend fun recentRuns(limit: Int) = emptyList<GeneratorWorkflowRun>()
        }

        val downloaded = GeneratorJobMonitor(repository, runs, artifacts).downloadChapterAnalysis(job.id)
        val savedChapter = repository.getChapter(chapter.id)!!
        assertTrue(downloaded.chapterId == chapter.id)
        assertTrue(downloaded.entityCount == 1 && downloaded.dialogueCount == 1)
        assertTrue(savedChapter.status == "analyzed")
        assertTrue(repository.getJob(job.id)?.status == "result_saved")
        val savedAnalysis = org.json.JSONObject(savedChapter.analysisJson!!)
        assertTrue(savedAnalysis.optString("chapter_id") == chapter.id)
        assertTrue(savedAnalysis.optBoolean("complete"))
        assertTrue(savedAnalysis.optJSONArray("entities")!!.length() == 1)
        assertTrue(savedAnalysis.optJSONArray("chunks")!!.length() == 1)
        val cast = repository.getCastMembers(projectId).single()
        assertTrue(cast.displayName == "Mira")
        assertTrue(cast.identityKind == "provisional")
        assertTrue(cast.genderPresentation == "neutral")
        val savedEntity = savedAnalysis.optJSONArray("entities")!!.getJSONObject(0)
        assertTrue(savedEntity.optString("speaker_id") == cast.id)
        val savedDialogue = savedAnalysis.optJSONArray("dialogue")!!.getJSONObject(0)
        assertTrue(savedDialogue.optString("resolved_speaker_id") == cast.id)
    }

    @Test fun generatedAudioAlignmentUsesRealWordTimesAndPersistsThem() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "alignment-${UUID.randomUUID()}"
        repository.createProject(
            projectId, "Alignment test", "f".repeat(64), "/private/alignment.epub",
        )
        val chapter = repository.ensureChapter(projectId, 0, "Chapter 1", 0, 1)
        val segment = repository.ensureSegment(
            projectId, chapter.id, "chapter-1-segment-1", 0,
            "The quick brown fox jumps.", null, null,
        )
        val audioStore = GeneratorAudioStore(context, db)
        val audioBytes = "verified-generated-audio".toByteArray()
        val audioSha = MessageDigest.getInstance("SHA-256").digest(audioBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        audioStore.commitSegmentAudio(segment.id, audioBytes, audioSha)
        val transcriptText = "The quick brown fox jumps."
        val words = listOf(
            TranscriptWord("The", 0L, 170L, 0.99f),
            TranscriptWord("quick", 190L, 360L, 0.98f),
            TranscriptWord("brown", 390L, 610L, 0.97f),
            TranscriptWord("fox", 640L, 790L, 0.96f),
            TranscriptWord("jumps", 830L, 1_120L, 0.95f),
        )
        val engine = object : TranscriptionEngine {
            override val id = "test-whistle"
            override fun transcribe(input: TranscriptionInput) = flowOf(
                TranscriptSegment(
                    id = "generated-audio-0",
                    bookId = input.bookId,
                    chapterId = input.chapterId,
                    startMs = 0L,
                    endMs = 1_500L,
                    text = transcriptText,
                    confidence = 0.97f,
                    words = words,
                )
            )
        }
        val summary = GeneratorSegmentAligner(engine, repository, audioStore).alignAndSave(
            segmentId = segment.id,
            durationMs = 1_500L,
        )
        val saved = repository.getSegment(segment.id)!!
        assertTrue(summary.matchedWords == 5)
        assertTrue(summary.coverage == 1f)
        assertTrue(saved.status == "aligned")
        assertTrue(saved.alignmentJson!!.contains("\"start_ms\":0"))
        assertTrue(saved.alignmentJson!!.contains("\"end_ms\":1120"))
    }

    @Test fun githubRunStatusReconcilesIntoLocalJobCheckpoint() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "monitor-${UUID.randomUUID()}"
        repository.createProject(projectId, "Monitor test", "b".repeat(64), "/private/monitor.epub")
        val now = System.currentTimeMillis()
        val job = GeneratorJobEntity(
            id = "monitor-job-${UUID.randomUUID()}",
            projectId = projectId,
            segmentId = null,
            operation = "validate-project",
            idempotencyKey = "monitor-idempotency",
            createdAt = now,
            updatedAt = now,
        )
        repository.enqueueJob(job)
        repository.recordJobResult(job.id, "awaiting_result")
        val source = object : GeneratorWorkflowRunSource {
            override suspend fun recentRuns(limit: Int) = listOf(
                GeneratorWorkflowRun(
                    id = 1234L,
                    name = "Audiobook CI / $projectId / ${job.id}",
                    status = "completed",
                    conclusion = "success",
                    htmlUrl = "https://github.com/Abyssal-T/ReadAlong/actions/runs/1234",
                    createdAt = "2026-12-17T00:00:00Z",
                    headSha = "c".repeat(40),
                )
            )
        }

        val synced = GeneratorJobMonitor(repository, source).sync(projectId).single()
        assertTrue(synced.status == "succeeded")
        assertTrue(synced.remoteRunId == 1234L)
    }

    @Test fun encryptedJobSubmissionIsCheckpointedAndIdempotent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "submit-${UUID.randomUUID()}"
        repository.createProject(projectId, "Submission test", "a".repeat(64), "/private/submit.epub")
        val keyVault = GeneratorPayloadKeyVault(context)
        keyVault.save(keyVault.generateBase64Key())
        var uploads = 0
        var dispatches = 0
        val uploader = GeneratorPayloadUploader { encrypted, _, downloadUrl, expiry ->
            uploads++
            assertFalse(String(encrypted, Charsets.UTF_8).contains("private chapter text"))
            StagedGeneratorPayload(
                downloadUrl,
                GeneratorPayloadCipher.sha256(encrypted),
                encrypted.size,
                expiry,
            )
        }
        val actions = object : GeneratorActionsClient {
            override suspend fun recentRuns(limit: Int) = emptyList<GeneratorWorkflowRun>()
            override suspend fun dispatch(
                projectId: String,
                jobId: String,
                operation: String,
                payloadUrl: String,
                payloadSha256: String,
            ) {
                dispatches++
                assertTrue(payloadUrl.startsWith("https://"))
                assertTrue(payloadSha256.length == 64)
            }
        }
        val submission = GeneratorJobSubmission(repository, keyVault, uploader, actions)
        val now = System.currentTimeMillis()
        val job = GeneratorJobEntity(
            id = "job-${UUID.randomUUID()}",
            projectId = projectId,
            segmentId = null,
            operation = "validate-project",
            idempotencyKey = "submission-once",
            createdAt = now,
            updatedAt = now,
        )
        val payload = """{"schema_version":1,"project_id":"$projectId","job_id":"${job.id}","operation":"validate-project","private_text":"private chapter text"}"""
        val target = GeneratorUploadTarget(
            "https://upload.example/presigned",
            "https://download.example/presigned",
            System.currentTimeMillis() / 1000L + 600,
        )

        val first = submission.submit(job, payload, target)
        assertTrue(first.job.status == "awaiting_result")
        assertTrue(!first.alreadySubmitted)
        assertTrue(uploads == 1 && dispatches == 1)
        val second = submission.submit(job, payload, target)
        assertTrue(second.alreadySubmitted)
        assertTrue(uploads == 1 && dispatches == 1)
        keyVault.clear()
    }

    @Test fun syntheticVoiceAssetsAreVerifiedAndCommittedLocally() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "voice-${UUID.randomUUID()}"
        repository.createProject(projectId, "Voice asset test", "e".repeat(64), "/private/voice.epub")
        val now = System.currentTimeMillis()
        val castMember = repository.ensureProvisionalCastMember(projectId, "Narrator")
        val profile = GeneratorVoiceProfileEntity(
            id = "voice-profile-1",
            projectId = projectId,
            castMemberId = castMember.id,
            designPrompt = "A calm, clear narrator voice.",
            fingerprint = "f".repeat(64),
            createdAt = now,
            updatedAt = now,
        )
        repository.saveVoiceProfile(profile)
        val store = GeneratorVoiceAssetStore(context)
        val referenceBytes = "synthetic-reference-wave".toByteArray()
        val promptBytes = "opaque-qwen-prompt-tensors".toByteArray()
        val referenceSha = MessageDigest.getInstance("SHA-256").digest(referenceBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val promptSha = MessageDigest.getInstance("SHA-256").digest(promptBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val reference = store.saveReferenceAudio(profile.id, referenceBytes, referenceSha)
        val prompt = store.saveReusablePrompt(profile.id, promptBytes, promptSha)
        assertTrue(store.verify(reference.relativePath, reference.sha256))
        assertTrue(store.verify(prompt.relativePath, prompt.sha256))
        val committed = repository.commitVoiceProfileAssets(profile.id, reference, prompt, store)
        assertTrue(committed.status == "ready")
        assertTrue(committed.referenceAudioSha256 == referenceSha)
        assertTrue(committed.reusablePromptSha256 == promptSha)
        repository.assignVoiceProfile(castMember.id, profile.id)
        assertTrue(repository.getCastMember(castMember.id)!!.voiceProfileId == profile.id)
    }

    @Test fun provisionalSpeakerIdsAreStableAndUseNeutralPresentation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "cast-${UUID.randomUUID()}"
        repository.createProject(projectId, "Cast test", "d".repeat(64), "/private/cast.epub")

        val first = repository.ensureProvisionalCastMember(projectId, "Mira Vale", "Named in chapter one.")
        val repeated = repository.ensureProvisionalCastMember(projectId, "  mira   vale  ", "Seen again.")
        assertTrue(first.id == repeated.id)
        assertTrue(first.identityKind == "provisional")
        assertTrue(first.genderPresentation == "neutral")

        val confirmed = first.copy(identityKind = "confirmed", genderPresentation = "feminine")
        repository.saveCastMember(confirmed)
        val afterConfirmation = repository.ensureProvisionalCastMember(projectId, "MIRA VALE")
        assertTrue(afterConfirmation.identityKind == "confirmed")
        assertTrue(afterConfirmation.genderPresentation == "feminine")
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


    @Test fun reviewedAliasesResolveDialogueAndLockedNotesStayUserOwned() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "alias-cast-${UUID.randomUUID()}"
        repository.createProject(projectId, "Alias cast", "6".repeat(64), "/private/alias.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val cast = repository.ensureProvisionalCastMember(projectId, "Mira", "Initial evidence.")
        repository.updateCastIdentity(cast.id, "Mira Vale", listOf("The Wanderer"), "User-authored identity notes.", true, "character")
        val entity = JSONObject().put("canonical_name", "Mira").put("is_character", true)
            .put("is_possible_speaker", true).put("gender_presentation", "feminine")
            .put("description_evidence", "Automated conflicting note.").put("voice_notes", "").put("confidence", 0.99)
        val dialogue = JSONObject().put("quote", "I am here.").put("speaker_name", "The Wanderer")
            .put("matched_speaker_id", "").put("attribution_evidence", "Reviewed alias.").put("confidence", 0.98)
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 10).put("next_char_offset", 0).put("end_reached", true)
        val analysis = JSONObject().put("chapter_id", chapter.id)
            .put("entities", JSONArray().put(entity)).put("dialogue", JSONArray().put(dialogue))
            .put("unresolved_references", JSONArray()).put("chunk", chunk).toString()
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)
        val saved = repository.getCastMember(cast.id)!!
        val savedAnalysis = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!)
        val savedDialogue = savedAnalysis.getJSONArray("dialogue").getJSONObject(0)
        assertTrue(saved.identityLocked)
        assertTrue(saved.displayName == "Mira Vale")
        assertTrue(saved.genderPresentation == "neutral")
        assertTrue(saved.notes == "User-authored identity notes.")
        assertTrue(saved.analysisEvidence.contains("Automated conflicting note."))
        assertTrue(saved.analysisConfidence >= 0.98)
        assertTrue(saved.aliasesJson.contains("The Wanderer"))
        assertTrue(savedDialogue.optString("resolved_speaker_id") == cast.id)
        assertTrue(repository.getCastMembers(projectId).size == 1)
    }


    @Test fun sharedAliasRemainsUnresolvedInsteadOfCreatingOrGuessingIdentity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "ambiguous-alias-${UUID.randomUUID()}"
        repository.createProject(projectId, "Ambiguous alias", "5".repeat(64), "/private/ambiguous.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val mira = repository.ensureProvisionalCastMember(projectId, "Mira")
        val jon = repository.ensureProvisionalCastMember(projectId, "Jon")
        repository.updateCastIdentity(mira.id, "Mira", listOf("The Wanderer"), "", true, "character")
        repository.updateCastIdentity(jon.id, "Jon", listOf("The Wanderer"), "", true, "character")
        val entity = JSONObject().put("canonical_name", "Mira").put("is_character", true)
            .put("is_possible_speaker", true).put("gender_presentation", "neutral")
        val dialogue = JSONObject().put("quote", "Who is there?").put("speaker_name", "The Wanderer")
            .put("matched_speaker_id", "").put("confidence", 0.99)
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 10).put("next_char_offset", 0).put("end_reached", true)
        val analysis = JSONObject().put("chapter_id", chapter.id)
            .put("entities", JSONArray().put(entity)).put("dialogue", JSONArray().put(dialogue))
            .put("unresolved_references", JSONArray()).put("chunk", chunk).toString()
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)
        val saved = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!)
            .getJSONArray("dialogue").getJSONObject(0)
        assertTrue(saved.optString("resolved_speaker_id").isBlank())
        assertTrue(repository.getCastMembers(projectId).size == 2)
    }


    @Test fun analysisCannotChangeConfirmedOrVoiceAssignedCharacterIdentity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "confirmed-cast-${UUID.randomUUID()}"
        repository.createProject(projectId, "Confirmed cast", "4".repeat(64), "/private/confirmed.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val provisional = repository.ensureProvisionalCastMember(projectId, "Mira")
        repository.saveCastMember(provisional.copy(
            identityKind = "confirmed", genderPresentation = "masculine",
            voiceProfileId = "existing-voice-profile",
        ))
        val entity = JSONObject().put("canonical_name", "Mira").put("is_character", true)
            .put("is_possible_speaker", true).put("gender_presentation", "feminine")
            .put("description_evidence", "New evidence.").put("confidence", 0.91)
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 10).put("next_char_offset", 0).put("end_reached", true)
        val analysis = JSONObject().put("chapter_id", chapter.id)
            .put("entities", JSONArray().put(entity)).put("dialogue", JSONArray())
            .put("unresolved_references", JSONArray()).put("chunk", chunk).toString()
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)
        val saved = repository.getCastMember(provisional.id)!!
        assertTrue(saved.identityKind == "confirmed")
        assertTrue(saved.genderPresentation == "masculine")
        assertTrue(saved.voiceProfileId == "existing-voice-profile")
        assertTrue(saved.analysisEvidence == "New evidence.")
    }


    @Test fun manualSpeakerReviewPersistsAssignmentForLaterSegmentPlanning() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "manual-speaker-${UUID.randomUUID()}"
        repository.createProject(projectId, "Manual speaker", "3".repeat(64), "/private/manual.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val cast = repository.ensureProvisionalCastMember(projectId, "Mira")
        val dialogue = JSONObject().put("quote", "I found the key.").put("speaker_name", "Mira")
            .put("matched_speaker_id", cast.id).put("confidence", 0.2)
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 10).put("next_char_offset", 0).put("end_reached", true)
        val analysis = JSONObject().put("chapter_id", chapter.id).put("entities", JSONArray())
            .put("dialogue", JSONArray().put(dialogue)).put("unresolved_references", JSONArray())
            .put("chunk", chunk).toString()
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)
        val beforeReview = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!)
            .getJSONArray("dialogue").getJSONObject(0)
        assertTrue(beforeReview.optString("resolved_speaker_id").isBlank())
        repository.reviewDialogueSpeaker(projectId, chapter.id, 0, cast.id)
        // A retried analysis chunk must not erase or duplicate the user's speaker decision.
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)
        val savedDialogue = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!)
            .getJSONArray("dialogue")
        val saved = savedDialogue.getJSONObject(0)
        assertTrue(savedDialogue.length() == 1)
        assertTrue(saved.optString("resolved_speaker_id") == cast.id)
        assertTrue(saved.optBoolean("manual_reviewed"))
        assertTrue(repository.getCastMember(cast.id)!!.identityKind == "confirmed")
    }


    @Test fun userAddedCharacterConfirmsExistingAliasWithoutCreatingDuplicate() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "user-cast-${UUID.randomUUID()}"
        repository.createProject(projectId, "User cast", "2".repeat(64), "/private/user-cast.epub")
        val first = repository.ensureProvisionalCastMember(projectId, "Mira")
        repository.updateCastIdentity(first.id, "Mira Vale", emptyList(), "User notes.", false, "character")
        val added = repository.createConfirmedCastMember(projectId, "Mira")
        assertTrue(added.id == first.id)
        assertTrue(added.displayName == "Mira Vale")
        assertTrue(added.identityKind == "confirmed")
        assertTrue(added.notes == "User notes.")
        assertTrue(repository.getCastMembers(projectId).size == 1)
    }


    @Test fun versionThreeCastMigrationAddsEvidenceColumnsWithSafeDefaults() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE generator_cast (id TEXT NOT NULL PRIMARY KEY)")
                }
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        try {
            val db = helper.writableDatabase
            GeneratorDatabase.MIGRATION_2_3.migrate(db)
            GeneratorDatabase.MIGRATION_3_4.migrate(db)
            db.execSQL("INSERT INTO generator_cast(id) VALUES('cast')")
            db.query(
                "SELECT aliasesJson, identityLocked, castRole, analysisEvidence, analysisConfidence FROM generator_cast WHERE id = 'cast'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.getString(0) == "[]")
                assertTrue(cursor.getInt(1) == 0)
                assertTrue(cursor.getString(2) == "character")
                assertTrue(cursor.getString(3).isEmpty())
                assertTrue(cursor.getDouble(4) == 0.0)
            }
        } finally {
            helper.close()
        }
    }

    @Test fun providerEvidencePersistsForEveryChunkAndKeepsUserResolutions() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "provider-evidence-${UUID.randomUUID()}"
        val fingerprint = "f".repeat(64)
        repository.createProject(projectId, "Provider evidence", fingerprint, "/private/provider-evidence.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)

        fun result(chunkIndex: Int, provider: String, confidence: Double) = JSONObject()
            .put("chapter_id", chapter.id)
            .put("entities", JSONArray().put(JSONObject()
                .put("canonical_name", "Mira")
                .put("is_character", true)
                .put("confidence", confidence)))
            .put("dialogue", JSONArray())
            .put("chunk", JSONObject()
                .put("chunk_index", chunkIndex)
                .put("block_offset", chunkIndex)
                .put("char_offset", 0)
                .put("next_block_offset", chunkIndex + 1)
                .put("next_char_offset", 0)
                .put("end_reached", false))
            .put("provenance", JSONObject().put("provider", provider).put("model", "test-model"))

        val first = repository.saveProviderComparison(
            projectId, chapter.id,
            result(0, "Gemini", 0.95).toString(),
            result(0, "Local Qwen3", 0.30).toString(),
        )
        val firstIssue = first.getJSONArray("discrepancies").getJSONObject(0).getString("id")
        repository.resolveProviderDiscrepancy(projectId, chapter.id, firstIssue, "accepted", "Reviewed against the source.")

        repository.saveProviderComparison(
            projectId, chapter.id,
            result(1, "Gemini", 0.92).toString(),
            result(1, "Local Qwen3", 0.25).toString(),
        )
        // Re-checking a chunk must not erase its prior human decision.
        repository.saveProviderComparison(
            projectId, chapter.id,
            result(0, "Gemini", 0.95).toString(),
            result(0, "Local Qwen3", 0.30).toString(),
        )

        val comparison = repository.getProviderComparison(chapter.id) ?: error("Provider comparison was not saved.")
        val evidence = comparison.getJSONObject("provider_results_by_chunk")
        assertTrue("Both chunk results must be retained", evidence.length() == 2)
        assertTrue(evidence.getJSONObject("0").getString("source_fingerprint") == fingerprint)
        assertTrue(evidence.getJSONObject("0").getJSONObject("cloud").getJSONObject("provenance").getString("provider") == "Gemini")
        assertTrue(evidence.getJSONObject("0").getJSONObject("local").getJSONObject("provenance").getString("provider") == "Local Qwen3")
        val discrepancyRows = comparison.getJSONArray("discrepancies")
        val preserved = (0 until discrepancyRows.length())
            .map { discrepancyRows.getJSONObject(it) }
            .single { it.getString("id") == firstIssue }
        assertTrue(preserved.getString("resolution") == "accepted")
        assertTrue(preserved.getString("user_note") == "Reviewed against the source.")
        assertTrue(comparison.getInt("chunks_compared") == 2)
    }


    @Test fun mergingCastIdentitiesRepointsSegmentsAndChapterAnalysis() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "cast-merge-${UUID.randomUUID()}"
        repository.createProject(projectId, "Cast merge", "a".repeat(64), "/private/merge.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 100)
        val source = repository.ensureProvisionalCastMember(projectId, "Mira")
        val target = repository.ensureProvisionalCastMember(projectId, "Mira Vale")
        repository.saveCastMember(source.copy(identityKind = "confirmed", genderPresentation = "feminine"))
        val segment = repository.ensureSegment(projectId, chapter.id, "block-1", 0, "Hello there.", source.id, null)
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 1).put("next_char_offset", 0).put("end_reached", true)
        val entity = JSONObject().put("canonical_name", "Mira").put("speaker_id", source.id)
        val utterance = JSONObject().put("quote", "Hello there.").put("speaker_name", "Mira")
            .put("matched_speaker_id", source.id).put("resolved_speaker_id", source.id).put("confidence", 0.99)
        val analysis = JSONObject().put("chapter_id", chapter.id)
            .put("entities", JSONArray().put(entity)).put("dialogue", JSONArray().put(utterance))
            .put("unresolved_references", JSONArray()).put("chunk", chunk).toString()
        repository.saveChapterAnalysis(projectId, chapter.id, analysis)

        repository.mergeCastMembers(projectId, source.id, target.id)

        assertTrue(repository.getCastMember(source.id) == null)
        assertTrue(repository.getCastMember(target.id) != null)
        assertTrue(repository.getSegment(segment.id)!!.speakerId == target.id)
        val saved = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!)
        assertTrue(saved.getJSONArray("entities").getJSONObject(0).optString("speaker_id") == target.id)
        assertTrue(saved.getJSONArray("dialogue").getJSONObject(0).optString("resolved_speaker_id") == target.id)
        val savedChunk = saved.getJSONArray("chunks").getJSONObject(0)
        assertTrue(savedChunk.getJSONArray("entities").getJSONObject(0).optString("speaker_id") == target.id)
        assertTrue(savedChunk.getJSONArray("dialogue").getJSONObject(0).optString("resolved_speaker_id") == target.id)
        assertTrue(repository.getCastMember(target.id)!!.aliasesJson.contains("Mira"))
        assertEquals("confirmed", repository.getCastMember(target.id)!!.identityKind)
        assertEquals("feminine", repository.getCastMember(target.id)!!.genderPresentation)
    }


    @Test fun repeatedIdenticalUtterancesByOneSpeakerRemainSeparateAnalysisOccurrences() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "same-speaker-repeat-${UUID.randomUUID()}"
        repository.createProject(projectId, "Same speaker repeats", "d".repeat(64), "/private/repeats.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val speaker = repository.createConfirmedCastMember(projectId, "Mira")
        val chunk = JSONObject().put("chunk_index", 0).put("block_offset", 0).put("char_offset", 0)
            .put("next_block_offset", 1).put("next_char_offset", 0).put("end_reached", true)
        val dialogue = JSONArray()
            .put(JSONObject().put("quote", "I know.").put("speaker_name", "Mira").put("matched_speaker_id", speaker.id).put("confidence", 0.99))
            .put(JSONObject().put("quote", "I know.").put("speaker_name", "Mira").put("matched_speaker_id", speaker.id).put("confidence", 0.99))
        repository.saveChapterAnalysis(projectId, chapter.id, JSONObject().put("chapter_id", chapter.id)
            .put("entities", JSONArray()).put("dialogue", dialogue).put("unresolved_references", JSONArray()).put("chunk", chunk).toString())
        val saved = JSONObject(repository.getChapter(chapter.id)!!.analysisJson!!).getJSONArray("dialogue")
        assertEquals(2, saved.length())
        assertEquals(0, saved.getJSONObject(0).getInt("source_chunk_index"))
        assertEquals(0, saved.getJSONObject(1).getInt("source_chunk_index"))
    }



    @Test fun castMergeInvalidatesOnlySegmentsWhoseVoiceChanges() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "cast-voice-merge-${UUID.randomUUID()}"
        repository.createProject(projectId, "Cast voice merge", "e".repeat(64), "/private/voice-merge.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 100)
        val source = repository.createConfirmedCastMember(projectId, "Mira")
        val target = repository.createConfirmedCastMember(projectId, "Mira Vale")
        val now = System.currentTimeMillis()
        fun profile(id: String, owner: String) = GeneratorVoiceProfileEntity(
            id = id, projectId = projectId, castMemberId = owner, designPrompt = "A clear measured voice.",
            referenceAudioPath = "voices/$id.wav", referenceAudioSha256 = "a".repeat(64),
            reusablePromptPath = "voices/$id.prompt", reusablePromptSha256 = "b".repeat(64),
            fingerprint = id, status = "ready", createdAt = now, updatedAt = now,
        )
        val sourceVoice = profile("source-voice", source.id)
        val targetVoice = profile("target-voice", target.id)
        repository.saveVoiceProfile(sourceVoice)
        repository.saveVoiceProfile(targetVoice)
        repository.assignVoiceProfile(source.id, sourceVoice.id)
        repository.assignVoiceProfile(target.id, targetVoice.id)
        val sourceSegment = repository.ensureSegment(projectId, chapter.id, "source", 0, "I know.", source.id, sourceVoice.id)
        val targetSegment = repository.ensureSegment(projectId, chapter.id, "target", 1, "I understand.", target.id, targetVoice.id)
        db.generatorDao().markSegmentAudioReady(sourceSegment.id, "audio/source.wav", "c".repeat(64), now)
        db.generatorDao().markSegmentAudioReady(targetSegment.id, "audio/target.wav", "d".repeat(64), now)
        val alignment = """{"words":[{"word":"I","start_ms":0,"end_ms":100}]}"""
        db.generatorDao().saveSegmentAlignment(sourceSegment.id, alignment, now)
        db.generatorDao().saveSegmentAlignment(targetSegment.id, alignment, now)

        repository.mergeCastMembers(projectId, source.id, target.id)

        val moved = repository.getSegment(sourceSegment.id)!!
        val retained = repository.getSegment(targetSegment.id)!!
        assertEquals(target.id, moved.speakerId)
        assertEquals(targetVoice.id, moved.voiceProfileId)
        assertEquals(null, moved.audioPath)
        assertEquals(null, moved.alignmentJson)
        assertEquals("planned", moved.status)
        assertEquals("audio/target.wav", retained.audioPath)
        assertEquals(alignment, retained.alignmentJson)
        assertEquals(null, repository.getVoiceProfile(sourceVoice.id)!!.castMemberId)
        assertEquals(target.id, repository.getVoiceProfile(targetVoice.id)!!.castMemberId)
    }



    @Test fun speechGenerationAttemptsPersistFailuresAndRecoverAfterProcessInterruption() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "generation-recovery-${UUID.randomUUID()}"
        repository.createProject(projectId, "Generation recovery", "f".repeat(64), "/private/recovery.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val segment = repository.ensureSegment(projectId, chapter.id, "recovery-segment", 0, "A test sentence.", null, null)

        repository.beginSegmentGeneration(segment.id)
        assertEquals(1, repository.getSegment(segment.id)!!.attemptCount)
        assertEquals("generating", repository.getSegment(segment.id)!!.status)
        repository.failSegmentGeneration(segment.id)
        assertEquals("failed", repository.getSegment(segment.id)!!.status)
        repository.beginSegmentGeneration(segment.id)
        assertEquals(2, repository.getSegment(segment.id)!!.attemptCount)
        assertEquals(1, repository.recoverInterruptedSegmentGeneration(projectId))
        assertEquals("planned", repository.getSegment(segment.id)!!.status)
        assertEquals(2, repository.getSegment(segment.id)!!.attemptCount)
    }



    @Test fun missingOrCorruptAudioCheckpointIsClearedForRegeneration() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "invalid-audio-${UUID.randomUUID()}"
        repository.createProject(projectId, "Invalid audio", "9".repeat(64), "/private/invalid-audio.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val segment = repository.ensureSegment(projectId, chapter.id, "audio-checkpoint", 0, "Hello there.", null, null)
        val now = System.currentTimeMillis()
        db.generatorDao().markSegmentAudioReady(segment.id, "segments/missing.audio", "a".repeat(64), now)
        db.generatorDao().saveSegmentAlignment(segment.id, """{"words":[{"word":"Hello","start_ms":0,"end_ms":100}]}""", now)
        val store = GeneratorAudioStore(context, db)

        assertTrue(store.clearInvalidSegmentAudio(segment.id))
        val repaired = repository.getSegment(segment.id)!!
        assertEquals(null, repaired.audioPath)
        assertEquals(null, repaired.audioSha256)
        assertEquals(null, repaired.alignmentJson)
        assertEquals("planned", repaired.status)
        assertFalse(store.clearInvalidSegmentAudio(segment.id))
    }



    @Test fun sourceStableSegmentKeysUpgradeLegacySpeakerScopedCheckpointsInPlace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "stable-source-key-${UUID.randomUUID()}"
        repository.createProject(projectId, "Stable source key", "7".repeat(64), "/private/stable-key.epub")
        val chapter = repository.ensureChapter(projectId, 0, "Chapter One", 0, 10)
        val oldCast = repository.createConfirmedCastMember(projectId, "Old identity")
        val newCast = repository.createConfirmedCastMember(projectId, "Canonical identity")
        val legacy = repository.ensureSegment(projectId, chapter.id, "${chapter.id}:0:0:10:${oldCast.id}", 0, "Hello there.", oldCast.id, null)

        val replanned = repository.ensureSegment(projectId, chapter.id, "${chapter.id}:0:0:10", 0, "Hello there.", newCast.id, null)

        assertEquals(legacy.id, replanned.id)
        assertEquals("${chapter.id}:0:0:10", replanned.stableKey)
        assertEquals(newCast.id, replanned.speakerId)
        assertEquals(1, repository.getSegments(projectId).size)
    }



    @Test fun projectCannotHaveTwoNarratorIdentities() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "single-narrator-${UUID.randomUUID()}"
        repository.createProject(projectId, "Single narrator", "6".repeat(64), "/private/narrator.epub")
        val first = repository.createConfirmedCastMember(projectId, "Narrator")
        val second = repository.createConfirmedCastMember(projectId, "Storyteller")
        repository.updateCastIdentity(first.id, first.displayName, emptyList(), first.notes, false, "narrator")
        var rejected = false
        try { repository.updateCastIdentity(second.id, second.displayName, emptyList(), second.notes, false, "narrator") }
        catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertEquals("narrator", repository.getCastMember(first.id)!!.castRole)
        assertEquals("character", repository.getCastMember(second.id)!!.castRole)
    }



    @Test fun changingCharacterVoiceReleasesPreviousProfileForReuse() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java).allowMainThreadQueries().build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "voice-reassignment-${UUID.randomUUID()}"
        repository.createProject(projectId, "Voice reassignment", "5".repeat(64), "/private/voice-reassignment.epub")
        val cast = repository.createConfirmedCastMember(projectId, "Mira")
        val now = System.currentTimeMillis()
        fun readyProfile(id: String) = GeneratorVoiceProfileEntity(
            id = id, projectId = projectId, castMemberId = cast.id, designPrompt = "A distinct voice.",
            referenceAudioPath = "voices/$id.wav", referenceAudioSha256 = "a".repeat(64),
            reusablePromptPath = "voices/$id.prompt", reusablePromptSha256 = "b".repeat(64),
            fingerprint = id, status = "ready", createdAt = now, updatedAt = now,
        )
        val first = readyProfile("first-voice")
        val second = readyProfile("second-voice")
        repository.saveVoiceProfile(first)
        repository.saveVoiceProfile(second)
        repository.assignVoiceProfile(cast.id, first.id)
        repository.assignVoiceProfile(cast.id, second.id)
        assertEquals(second.id, repository.getCastMember(cast.id)!!.voiceProfileId)
        assertEquals(null, repository.getVoiceProfile(first.id)!!.castMemberId)
        assertEquals(cast.id, repository.getVoiceProfile(second.id)!!.castMemberId)
    }



    @Test fun tenThousandChapterProjectIsPersistedAndReadInBoundedPages() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, GeneratorDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        database = db
        val repository = GeneratorRepository(db)
        val projectId = "large-book-${UUID.randomUUID()}"
        repository.createProject(projectId, "Ten thousand chapters", "d".repeat(64), "/private/large-book.epub")

        val total = 10_000
        var offset = 0
        while (offset < total) {
            val count = minOf(GeneratorRepository.DEFAULT_PAGE_SIZE, total - offset)
            val drafts = (0 until count).map { index ->
                val ordinal = offset + index
                GeneratorChapterDraft("Chapter ${ordinal + 1}", ordinal, ordinal + 1)
            }
            val saved = repository.ensureChapterBatch(projectId, offset, drafts)
            assertEquals(count, saved.size)
            offset += count
        }

        assertEquals(total, repository.getChapterCount(projectId))
        val firstPage = repository.getChapterPage(projectId, 0, 200)
        val middlePage = repository.getChapterPage(projectId, 4_900, 200)
        val lastPage = repository.getChapterPage(projectId, 9_800, 200)
        assertEquals(200, firstPage.size)
        assertEquals(200, middlePage.size)
        assertEquals(200, lastPage.size)
        assertEquals((0 until 200).toList(), firstPage.map { it.ordinal })
        assertEquals((4_900 until 5_100).toList(), middlePage.map { it.ordinal })
        assertEquals((9_800 until 10_000).toList(), lastPage.map { it.ordinal })
        assertEquals("Chapter 10000", lastPage.last().title)
    }

}
