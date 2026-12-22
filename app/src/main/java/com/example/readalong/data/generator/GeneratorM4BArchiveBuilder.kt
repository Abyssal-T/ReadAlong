package com.example.readalong.data.generator

import android.os.StatFs
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class GeneratorM4BArchive(
    val encryptedFile: File,
    val sha256: String,
    val bytes: Long,
    val chapterCount: Int,
    val segmentCount: Int,
    val sourceChapterCount: Int,
    val sourceSegmentCount: Int,
    val exportScope: GeneratorM4BExportScope,
    val segmentIds: List<String>,
)

/** Streams a verified full or partial phone-local audio snapshot into an AES-GCM encrypted ZIP. */
class GeneratorM4BArchiveBuilder(
    private val repository: GeneratorRepository,
    private val audioStore: GeneratorAudioStore,
    private val keyVault: GeneratorPayloadKeyVault,
) {
    suspend fun build(
        projectId: String,
        destination: File,
        scope: GeneratorM4BExportScope = GeneratorM4BExportScope.FULL,
    ): GeneratorM4BArchive = withContext(Dispatchers.IO) {
        val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
        val chapters = repository.getChapters(projectId)
        val segments = repository.getSegments(projectId)
        val verified = mutableMapOf<String, Boolean>()
        val selection = GeneratorM4BExportSelectionBuilder.select(
            chapters = chapters,
            segments = segments,
            scope = scope,
        ) { segment ->
            val hasAudio = !segment.audioPath.isNullOrBlank() && !segment.audioSha256.isNullOrBlank()
            val ready = hasAudio && audioStore.verifySegment(segment.id)
            verified[segment.id] = ready
            ready
        }
        val chaptersById = selection.chapters.associateBy { it.id }
        val chapterOrdinalById = selection.chapters.mapIndexed { index, chapter -> chapter.id to index }.toMap()
        val segmentOrdinalById = selection.segments.groupBy { it.chapterId }.flatMap { (chapterId, items) ->
            items.mapIndexed { index, segment -> segment.id to index }
        }.toMap()

        val audioFiles = selection.segments.map { segment ->
            val path = segment.audioPath ?: error("Segment ${segment.id} has no generated audio.")
            val sha = segment.audioSha256 ?: error("Segment ${segment.id} has no audio checksum.")
            require(verified[segment.id] == true) {
                "Segment ${segment.id} failed local audio verification. Regenerate it before export."
            }
            val file = audioStore.resolve(path)
            require(file.isFile && file.length() > 44L) { "Segment ${segment.id} has an empty audio file." }
            Triple(segment, file, sha)
        }

        val exportDescription = when (scope) {
            GeneratorM4BExportScope.FULL -> "full audiobook"
            GeneratorM4BExportScope.COMPLETED_CHAPTERS -> "completed chapters"
            GeneratorM4BExportScope.CURRENT_PROGRESS -> "current progress snapshot"
        }
        val metadata = JSONObject()
            .put("title", project.title)
            .put("album", project.title)
            .put("genre", "Audiobook")
            .put("comment", "Generated with ReadAlong · $exportDescription")
        val segmentManifest = JSONArray()
        val wordTimingManifest = JSONArray()
        var timelineCursorMs = 0L
        audioFiles.forEachIndexed { index, (segment, _, sha) ->
            val chapter = chaptersById.getValue(segment.chapterId)
            val sourceRange = parseSourceRange(segment.stableKey, segment.chapterId)
            val alignment = segment.alignmentJson?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
                ?: error("Segment ${segment.id} has no saved word timings. Align every exported segment first.")
            val segmentDurationMs = alignment.optLong("duration_ms", 0L)
            require(segmentDurationMs > 0L && alignment.optString("audio_sha256").equals(sha, ignoreCase = true)) {
                "Segment ${segment.id} alignment is missing or stale. Re-align it before export."
            }
            val words = alignment.optJSONArray("words")
                ?: error("Segment ${segment.id} has no saved word timings. Align every exported segment first.")
            val segmentStartMs = timelineCursorMs
            segmentManifest.put(
                JSONObject()
                    .put("segment_id", segment.id)
                    .put("path", "segments/segment-${index.toString().padStart(7, '0')}.audio")
                    .put("sha256", sha)
                    .put("chapter_id", chapter.id)
                    .put("chapter_title", chapter.title)
                    .put("chapter_ordinal", chapterOrdinalById.getValue(chapter.id))
                    .put("segment_ordinal", segmentOrdinalById.getValue(segment.id))
                    .put("timeline_start_ms", segmentStartMs)
                    .put("duration_ms", segmentDurationMs)
                    .put("source_block_ordinal", sourceRange.first)
                    .put("source_char_start", sourceRange.second)
                    .put("source_char_end", sourceRange.third)
            )
            for (wordIndex in 0 until words.length()) {
                val word = words.optJSONObject(wordIndex) ?: continue
                val localStart = word.optLong("start_ms", -1L)
                val localEnd = word.optLong("end_ms", -1L)
                val charStart = word.optInt("char_start", -1)
                val charEnd = word.optInt("char_end", -1)
                require(localStart >= 0L && localEnd > localStart && localEnd <= segmentDurationMs &&
                    charStart >= 0 && charEnd > charStart && charEnd <= segment.sourceText.length) {
                    "Segment ${segment.id} contains an invalid word timing. Re-align it before export."
                }
                wordTimingManifest.put(
                    JSONObject()
                        .put("segment_id", segment.id)
                        .put("chapter_id", chapter.id)
                        .put("source_block_ordinal", sourceRange.first)
                        .put("word", word.optString("word"))
                        .put("start_ms", segmentStartMs + localStart)
                        .put("end_ms", segmentStartMs + localEnd)
                        .put("source_char_start", sourceRange.second + charStart)
                        .put("source_char_end", sourceRange.second + charEnd)
                        .put("confidence", word.optDouble("confidence", 0.0))
                )
            }
            timelineCursorMs += segmentDurationMs
        }
        val manifest = JSONObject()
            .put("schema_version", 2)
            .put("project_id", projectId)
            .put("export_scope", scope.wireValue)
            .put("source_chapter_count", selection.sourceChapterCount)
            .put("source_segment_count", selection.sourceSegmentCount)
            .put("metadata", metadata)
            .put("segments", segmentManifest)
            .put("word_timings", wordTimingManifest)
            .put("timeline_duration_ms", timelineCursorMs)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val audioBytes = audioFiles.sumOf { it.second.length() }
        require(audioBytes in 1L..(4L * 1024L * 1024L * 1024L - 64L * 1024L * 1024L)) {
            "This audiobook archive exceeds the 4 GB GitHub runner transfer limit."
        }
        val parentForSpace = destination.parentFile ?: error("Export archive destination has no parent folder.")
        val requiredFree = audioBytes + 64L * 1024L * 1024L
        require(StatFs(parentForSpace.absolutePath).availableBytes >= requiredFree) {
            "Not enough free phone storage to stage the encrypted export archive. Free at least " +
                (requiredFree / (1024L * 1024L)) + " MB."
        }
        val keyBase64 = keyVault.read() ?: error("Generate and save the AES-256 payload key before exporting.")
        val key = Base64.decode(keyBase64, Base64.DEFAULT)
        require(key.size == 32) { "Stored payload key is not a valid AES-256 key." }
        val parent = destination.parentFile ?: error("Export archive destination has no parent folder.")
        check(parent.exists() || parent.mkdirs()) { "Could not create export archive folder." }
        val temporary = File(parent, destination.name + ".partial")
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(ASSET_AAD)
        }
        try {
            FileOutputStream(temporary).use { raw ->
                raw.write(MAGIC)
                raw.write(nonce)
                val encrypted = CipherOutputStream(raw, cipher)
                ZipOutputStream(encrypted).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write(manifest)
                    zip.closeEntry()
                    audioFiles.forEachIndexed { index, (_, file, expectedSha) ->
                        val entryName = "segments/segment-${index.toString().padStart(7, '0')}.audio"
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(file).use { input ->
                            val digest = MessageDigest.getInstance("SHA-256")
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                digest.update(buffer, 0, count)
                                zip.write(buffer, 0, count)
                            }
                            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            require(actual.equals(expectedSha, ignoreCase = true)) {
                                "Audio segment changed while the export archive was being built."
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
            check(temporary.renameTo(destination)) { "Could not finalize encrypted audiobook archive." }
        } catch (failure: Throwable) {
            temporary.delete()
            throw failure
        }
        GeneratorM4BArchive(
            encryptedFile = destination,
            sha256 = sha256(destination),
            bytes = destination.length(),
            chapterCount = selection.chapters.size,
            segmentCount = selection.segments.size,
            sourceChapterCount = selection.sourceChapterCount,
            sourceSegmentCount = selection.sourceSegmentCount,
            exportScope = scope,
            segmentIds = selection.segments.map { it.id },
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun parseSourceRange(stableKey: String, chapterId: String): Triple<Int, Int, Int> {
        val prefix = "$chapterId:"
        require(stableKey.startsWith(prefix)) { "Segment source identity is invalid; re-plan this chapter before export." }
        val coordinates = stableKey.removePrefix(prefix).split(':')
        require(coordinates.size == 3) { "Segment source coordinates are missing; re-plan this chapter before export." }
        val blockOrdinal = coordinates[0].toIntOrNull() ?: error("Segment source block ordinal is invalid.")
        val charStart = coordinates[1].toIntOrNull() ?: error("Segment source character start is invalid.")
        val charEnd = coordinates[2].toIntOrNull() ?: error("Segment source character end is invalid.")
        require(blockOrdinal >= 0 && charStart >= 0 && charEnd > charStart) {
            "Segment source coordinates are outside the EPUB text."
        }
        return Triple(blockOrdinal, charStart, charEnd)
    }

    companion object {
        val ASSET_AAD: ByteArray = "readalong-audiobook-generator:asset:v1".toByteArray(Charsets.UTF_8)
        val MAGIC: ByteArray = byteArrayOf('R'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), '1'.code.toByte())
    }
}
