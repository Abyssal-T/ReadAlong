package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.InputStreamReader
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
    val sourceAudioSha256: String,
    val sourceAudioBytes: Long,
    val exportScope: GeneratorM4BExportScope,
)

/**
 * Builds an encrypted archive without loading a book's chapter/segment graph or timing manifest
 * into memory. Database reads are bounded to Repository.DEFAULT_PAGE_SIZE; JSON is staged on disk.
 */
class GeneratorM4BArchiveBuilder(
    context: Context,
    private val repository: GeneratorRepository,
    private val chapterReader: GeneratorChapterReader,
    private val audioStore: GeneratorAudioStore,
    private val keyVault: GeneratorPayloadKeyVault,
) {
    private val appContext = context.applicationContext

    suspend fun build(
        projectId: String,
        destination: File,
        scope: GeneratorM4BExportScope = GeneratorM4BExportScope.FULL,
        continuationCursor: GeneratorSourceContinuationCursor? = null,
    ): GeneratorM4BArchive = withContext(Dispatchers.IO) {
        val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
        val sourceChapterCount = repository.getChapterCount(projectId)
        require(sourceChapterCount > 0) { "The EPUB has no indexed chapters." }
        val sourceSegmentCount = repository.getProjectSegmentCount(projectId)
        val parent = destination.parentFile ?: error("Export archive destination has no parent folder.")
        check(parent.exists() || parent.mkdirs()) { "Could not create export archive folder." }
        val work = File(parent, destination.name + ".work").apply {
            if (exists()) deleteRecursively()
            check(mkdirs()) { "Could not create temporary export workspace." }
        }
        val segmentJson = File(work, "segments.json")
        val timingJson = File(work, "word-timings.json")
        val manifestFile = File(work, "manifest.json")
        val selectedPerChapter = IntArray(sourceChapterCount)
        var includedChapters = 0
        var includedSegments = 0
        var audioBytes = 0L
        var countedSourceSegments = 0
        var timelineCursorMs = 0L
        var firstSegment = true
        var firstWord = true
        val exportDescription = when (scope) {
            GeneratorM4BExportScope.FULL -> "full audiobook"
            GeneratorM4BExportScope.COMPLETED_CHAPTERS -> "completed chapters"
            GeneratorM4BExportScope.CURRENT_PROGRESS -> "current progress snapshot"
        }

        try {
        val sourceAudioFile = File(work, "source-audiobook.bin")
        val sourceState = repository.getDiarizationState(projectId)
            ?.takeIf { it.audioUri.isNotBlank() && it.durationMs > 0L && !it.audioUri.contains("system-tts-source-") }
        if (sourceState != null) {
            val sourceAudioUri = Uri.parse(sourceState.audioUri)
            val sourceInput = if (sourceAudioUri.scheme == "file") {
                sourceAudioUri.path?.let { File(it).inputStream() }
            } else {
                appContext.contentResolver.openInputStream(sourceAudioUri)
            } ?: error("The original audiobook is no longer accessible. Re-select it before exporting.")
            sourceInput.use { input ->
                FileOutputStream(sourceAudioFile).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied = Math.addExact(copied, count.toLong())
                        require(copied <= 4L * 1024L * 1024L * 1024L) { "The original audiobook exceeds the export size limit." }
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                    require(copied > 0L) { "The original audiobook is empty." }
                }
            }
        }
        val sourceAudioBytes = sourceAudioFile.takeIf { it.isFile }?.length() ?: 0L
        val sourceAudioSha256 = sourceAudioFile.takeIf { it.isFile }?.let(::sha256).orEmpty()
            BufferedWriter(FileWriter(segmentJson, Charsets.UTF_8)).use { segmentWriter ->
                BufferedWriter(FileWriter(timingJson, Charsets.UTF_8)).use { timingWriter ->
                    segmentWriter.write("[")
                    timingWriter.write("[")
                    var stop = false
                    var chapterOffset = 0
                    while (chapterOffset < sourceChapterCount && !stop) {
                        val chapters = repository.getChapterPage(projectId, chapterOffset, GeneratorRepository.DEFAULT_PAGE_SIZE)
                        require(chapters.isNotEmpty()) { "Chapter paging ended before the indexed chapter count." }
                        chapters.forEachIndexed { localIndex, chapter ->
                            if (stop) return@forEachIndexed
                            val chapterOrdinal = chapterOffset + localIndex
                            require(chapter.ordinal == chapterOrdinal) {
                                "Chapter order is incomplete. Re-index the EPUB before exporting."
                            }
                            val sourceCount = repository.getChapterSegmentCount(projectId, chapter.id)
                            countedSourceSegments = Math.addExact(countedSourceSegments, sourceCount)
                            if (continuationCursor != null && chapterOrdinal < continuationCursor.chapterOrdinal) {
                                return@forEachIndexed
                            }
                            if (sourceCount == 0) {
                                val blockCount = (chapter.sourceEnd - chapter.sourceStart).coerceAtLeast(0)
                                var blockOffset = 0
                                var hasReadableText = false
                                while (blockOffset < blockCount && !hasReadableText) {
                                    val blocks = chapterReader.readPage(
                                        projectId, chapter.id, blockOffset, minOf(100, blockCount - blockOffset),
                                    )
                                    if (blocks.isEmpty()) {
                                        hasReadableText = true
                                        break
                                    }
                                    hasReadableText = blocks.any { it.text.isNotBlank() }
                                    blockOffset += blocks.size
                                }
                                if (hasReadableText) {
                                    when (scope) {
                                        GeneratorM4BExportScope.FULL -> error("Full audiobook export requires every chapter to be analyzed and planned.")
                                        else -> stop = true
                                    }
                                }
                                // Empty navigation/section entries are omitted without interrupting a batch.
                                return@forEachIndexed
                            }
                            var readyCount = 0
                            var chapterComplete = true
                            var chapterSegmentOffset = 0
                            while (chapterSegmentOffset < sourceCount && chapterComplete) {
                                val page = repository.getChapterSegmentPage(
                                    projectId, chapter.id, chapterSegmentOffset, GeneratorRepository.DEFAULT_PAGE_SIZE
                                )
                                require(page.isNotEmpty()) { "Segment paging ended before the chapter segment count." }
                                page.forEachIndexed { pageIndex, segment ->
                                    if (!chapterComplete) return@forEachIndexed
                                    require(segment.ordinal == chapterSegmentOffset + pageIndex) {
                                        "A chapter has missing or duplicate speech segment ordinals."
                                    }
                                    val hasAudio = !segment.audioPath.isNullOrBlank() && !segment.audioSha256.isNullOrBlank()
                                    val ready = hasAudio && audioStore.verifySegment(segment.id)
                                    if (!ready) {
                                        chapterComplete = false
                                        if (scope == GeneratorM4BExportScope.FULL) {
                                            error("Full audiobook export requires verified audio for every segment.")
                                        }
                                        return@forEachIndexed
                                    }
                                    readyCount++
                                }
                                chapterSegmentOffset += page.size
                            }
                            val selectedCount = when (scope) {
                                GeneratorM4BExportScope.FULL -> {
                                    require(chapterComplete && readyCount == sourceCount) {
                                        "Full audiobook export requires verified audio for every segment."
                                    }
                                    sourceCount
                                }
                                GeneratorM4BExportScope.COMPLETED_CHAPTERS ->
                                    if (chapterComplete && readyCount == sourceCount) sourceCount else 0
                                GeneratorM4BExportScope.CURRENT_PROGRESS -> readyCount
                            }
                            if (selectedCount == 0) {
                                stop = true
                                return@forEachIndexed
                            }
                            selectedPerChapter[chapterOrdinal] = selectedCount
                            includedChapters++
                            var segmentOffset = 0
                            while (segmentOffset < selectedCount) {
                                val page = repository.getChapterSegmentPage(
                                    projectId, chapter.id, segmentOffset,
                                    minOf(GeneratorRepository.DEFAULT_PAGE_SIZE, selectedCount - segmentOffset)
                                )
                                require(page.isNotEmpty()) { "Selected segment page unexpectedly became empty." }
                                page.forEachIndexed { pageIndex, segment ->
                                    val index = includedSegments++
                                    val path = segment.audioPath ?: error("Segment ${segment.id} has no generated audio.")
                                    val sha = segment.audioSha256 ?: error("Segment ${segment.id} has no audio checksum.")
                                    require(audioStore.verifySegment(segment.id)) {
                                        "Segment ${segment.id} failed local audio verification. Regenerate it before export."
                                    }
                                    val audio = audioStore.resolve(path)
                                    require(audio.isFile && audio.length() > 44L) { "Segment ${segment.id} has an empty audio file." }
                                    audioBytes = Math.addExact(audioBytes, audio.length())
                                    val sourceRange = parseSourceRange(segment.stableKey, chapter.id)
                                    val alignment = segment.alignmentJson?.let { raw ->
                                        runCatching { JSONObject(raw) }.getOrNull()
                                    } ?: error("Segment ${segment.id} has no saved word timings. Align every exported segment first.")
                                    val duration = alignment.optLong("duration_ms", 0L)
                                    require(duration > 0L && alignment.optString("audio_sha256").equals(sha, true)) {
                                        "Segment ${segment.id} alignment is missing or stale. Re-align it before export."
                                    }
                                    val words = alignment.optJSONArray("words")
                                        ?: error("Segment ${segment.id} has no saved word timings. Align every exported segment first.")
                                    val segmentStart = timelineCursorMs
                                    val segmentItem = JSONObject()
                                        .put("segment_id", segment.id)
                                        .put("path", "segments/segment-${index.toString().padStart(7, '0')}.audio")
                                        .put("sha256", sha)
                                        .put("chapter_id", chapter.id)
                                        .put("chapter_title", chapter.title)
                                        .put("chapter_ordinal", includedChapters - 1)
                                        .put("source_chapter_ordinal", chapterOrdinal)
                                        .put("segment_ordinal", segment.ordinal)
                                        .put("timeline_start_ms", segmentStart)
                                        .put("duration_ms", duration)
                                        .put("source_block_ordinal", sourceRange.first)
                                        .put("source_char_start", sourceRange.second)
                                        .put("source_char_end", sourceRange.third)
                                    if (!firstSegment) segmentWriter.write(",")
                                    segmentWriter.write(segmentItem.toString())
                                    firstSegment = false
                                    for (wordIndex in 0 until words.length()) {
                                        val word = words.optJSONObject(wordIndex) ?: continue
                                        val localStart = word.optLong("start_ms", -1L)
                                        val localEnd = word.optLong("end_ms", -1L)
                                        val charStart = word.optInt("char_start", -1)
                                        val charEnd = word.optInt("char_end", -1)
                                        require(localStart >= 0L && localEnd > localStart && localEnd <= duration &&
                                            charStart >= 0 && charEnd > charStart && charEnd <= segment.sourceText.length) {
                                            "Segment ${segment.id} contains an invalid word timing. Re-align it before export."
                                        }
                                        val wordItem = JSONObject()
                                            .put("segment_id", segment.id)
                                            .put("chapter_id", chapter.id)
                                            .put("source_block_ordinal", sourceRange.first)
                                            .put("word", word.optString("word"))
                                            .put("start_ms", segmentStart + localStart)
                                            .put("end_ms", segmentStart + localEnd)
                                            .put("source_char_start", sourceRange.second + charStart)
                                            .put("source_char_end", sourceRange.second + charEnd)
                                            .put("confidence", word.optDouble("confidence", 0.0))
                                        if (!firstWord) timingWriter.write(",")
                                        timingWriter.write(wordItem.toString())
                                        firstWord = false
                                    }
                                    timelineCursorMs = Math.addExact(timelineCursorMs, duration)
                                }
                                segmentOffset += page.size
                            }
                            if (scope == GeneratorM4BExportScope.CURRENT_PROGRESS && selectedCount < sourceCount) stop = true
                        }
                        chapterOffset += chapters.size
                    }
                    segmentWriter.write("]")
                    timingWriter.write("]")
                }
            }
            require(countedSourceSegments == sourceSegmentCount) {
                "Some speech segments refer to chapters that are no longer in this project. Re-index the EPUB before exporting."
            }
            require(includedSegments > 0 && includedChapters > 0) {
                when (scope) {
                    GeneratorM4BExportScope.COMPLETED_CHAPTERS -> "No completed chapters are ready yet. Generate and verify a chapter first."
                    else -> "No verified audio is ready for a progress export yet."
                }
            }
            val totalAudioBytes = Math.addExact(audioBytes, sourceAudioBytes)
            require(totalAudioBytes in 1L..(4L * 1024L * 1024L * 1024L - 64L * 1024L * 1024L)) {
                "The original audiobook and generated continuation exceed the 4 GB GitHub runner transfer limit."
            }
            val requiredFree = sourceAudioBytes + totalAudioBytes + 64L * 1024L * 1024L
            require(StatFs(parent.absolutePath).availableBytes >= requiredFree) {
                "Not enough free phone storage to stage the encrypted export archive. Free at least " +
                    (requiredFree / (1024L * 1024L)) + " MB."
            }
            val metadata = JSONObject()
                .put("title", project.title)
                .put("album", project.title)
                .put("genre", "Audiobook")
                .put("comment", "Generated with ReadAlong · $exportDescription")
            BufferedWriter(FileWriter(manifestFile, Charsets.UTF_8)).use { writer ->
                writer.write("{")
                writer.write("\"schema_version\":5,")
                writer.write("\"project_id\":${JSONObject.quote(projectId)},")
                writer.write("\"export_scope\":${JSONObject.quote(scope.wireValue)},")
                writer.write("\"source_chapter_count\":$sourceChapterCount,")
                writer.write("\"source_segment_count\":$sourceSegmentCount,")
                writer.write("\"source_audio_entry\":${JSONObject.quote(if (sourceAudioFile.isFile) "source/source-audiobook.bin" else "")},")
                writer.write("\"source_audio_sha256\":\"$sourceAudioSha256\",")
                writer.write("\"source_audio_bytes\":$sourceAudioBytes,")
                writer.write("\"continuation_start_chapter_ordinal\":${continuationCursor?.chapterOrdinal ?: -1},")
                writer.write("\"continuation_starts_mid_chapter\":${continuationCursor?.continuesInsideChapter == true},")
                writer.write("\"metadata\":${metadata},")
                writer.write("\"segments_entry\":\"segments.json\",")
                writer.write("\"word_timings_entry\":\"word-timings.json\",")
                writer.write("\"timeline_duration_ms\":$timelineCursorMs}")
            }

            val keyBase64 = keyVault.read() ?: error("Generate and save the AES-256 payload key before exporting.")
            val key = Base64.decode(keyBase64, Base64.DEFAULT)
            require(key.size == 32) { "Stored payload key is not a valid AES-256 key." }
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
                    ZipOutputStream(CipherOutputStream(raw, cipher)).use { zip ->
                        zip.setLevel(Deflater.BEST_SPEED)
                        zip.putNextEntry(ZipEntry("manifest.json"))
                        manifestFile.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("segments.json"))
                        segmentJson.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("word-timings.json"))
                        timingJson.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                        if (sourceAudioFile.isFile) {
                            zip.putNextEntry(ZipEntry("source/source-audiobook.bin"))
                            FileInputStream(sourceAudioFile).use { it.copyTo(zip, 256 * 1024) }
                            zip.closeEntry()
                        }
                        var globalIndex = 0
                        var chapterOffset = 0
                        while (chapterOffset < sourceChapterCount && globalIndex < includedSegments) {
                            val chapters = repository.getChapterPage(projectId, chapterOffset, GeneratorRepository.DEFAULT_PAGE_SIZE)
                            chapters.forEachIndexed { localIndex, chapter ->
                                val count = selectedPerChapter[chapterOffset + localIndex]
                                var segmentOffset = 0
                                while (segmentOffset < count) {
                                    val page = repository.getChapterSegmentPage(
                                        projectId, chapter.id, segmentOffset,
                                        minOf(GeneratorRepository.DEFAULT_PAGE_SIZE, count - segmentOffset)
                                    )
                                    require(page.isNotEmpty()) { "Selected segment page unexpectedly became empty during archive assembly." }
                                    page.forEach { segment ->
                                        val file = audioStore.resolve(segment.audioPath ?: error("Missing segment audio path."))
                                        val expectedSha = segment.audioSha256 ?: error("Missing segment checksum.")
                                        zip.putNextEntry(ZipEntry("segments/segment-${globalIndex.toString().padStart(7, '0')}.audio"))
                                        FileInputStream(file).use { input ->
                                            val digest = MessageDigest.getInstance("SHA-256")
                                            val buffer = ByteArray(256 * 1024)
                                            while (true) {
                                                val read = input.read(buffer)
                                                if (read < 0) break
                                                digest.update(buffer, 0, read)
                                                zip.write(buffer, 0, read)
                                            }
                                            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                                            require(actual.equals(expectedSha, true)) {
                                                "Audio segment changed while the export archive was being built."
                                            }
                                        }
                                        zip.closeEntry()
                                        globalIndex++
                                    }
                                    segmentOffset += page.size
                                }
                            }
                            chapterOffset += chapters.size
                        }
                        check(globalIndex == includedSegments) { "Export selection changed while the archive was being built." }
                    }
                }
                if (destination.exists()) check(destination.delete()) { "Could not replace previous export archive." }
                check(temporary.renameTo(destination)) { "Could not finalize encrypted audiobook archive." }
            } catch (failure: Throwable) {
                temporary.delete()
                throw failure
            }
            GeneratorM4BArchive(
                encryptedFile = destination,
                sha256 = sha256(destination),
                bytes = destination.length(),
                chapterCount = includedChapters,
                segmentCount = includedSegments,
                sourceChapterCount = sourceChapterCount,
                sourceSegmentCount = sourceSegmentCount,
                sourceAudioSha256 = sourceAudioSha256,
                sourceAudioBytes = sourceAudioBytes,
                exportScope = scope,
            )
        } finally {
            work.deleteRecursively()
        }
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
