package com.example.readalong.data.generator

import android.content.Context
import androidx.core.content.FileProvider
import com.example.readalong.data.epub.GeneratedEpubWordTiming
import com.example.readalong.data.epub.ImportedEpubRepository
import com.example.readalong.data.importing.AudioImporter
import com.example.readalong.data.local.ReadAlongDatabase
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

data class GeneratorPlayableBookResult(val bookId: String, val wordCount: Int, val alreadyImported: Boolean)

/**
 * Publishes the generated M4B as a normal library audiobook, imports the exact source EPUB
 * beside it, then installs the verified word map. The source audiobook is never overwritten.
 */
class GeneratorPlaybackSyncCoordinator(
    private val context: Context,
    private val database: ReadAlongDatabase,
    private val repository: GeneratorRepository,
    private val exports: GeneratorM4BExportStore,
    private val importedEpub: ImportedEpubRepository,
    private val audioImporter: AudioImporter,
) {
    suspend fun createPlayableBook(exportId: String): GeneratorPlayableBookResult {
        val savedExport = requireNotNull(repository.getExport(exportId)) { "The generated audiobook export is no longer available." }
        require(savedExport.exportScope == GeneratorM4BExportScope.FULL.wireValue) {
            "Only a full audiobook export can be added as a complete read-along book."
        }
        require(exports.verifyExport(exportId)) { "The generated M4B failed its local integrity check. Export it again before syncing." }
        val project = requireNotNull(repository.getProject(savedExport.projectId)) { "The generator project is missing." }
        val sourceEpub = File(project.sourceEpubPath).canonicalFile
        require(sourceEpub.isFile && sourceEpub.length() > 0L) {
            "The source EPUB is no longer available on this phone. Re-import it before creating the generated audiobook."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        sourceEpub.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val fingerprint = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(fingerprint.equals(project.sourceFingerprint, ignoreCase = true)) {
            "The source EPUB changed after this project was created. Re-index the EPUB before syncing."
        }
        val raw = requireNotNull(exports.wordTimingManifest(exportId)) {
            "This export has no verified word-timing sidecar. Rebuild it with the latest generator version."
        }
        val timingArray = JSONArray(raw)
        require(timingArray.length() > 0) { "The generated audiobook has no word-level timing entries." }
        val segments = repository.getSegments(savedExport.projectId).associateBy { it.id }
        val timings = ArrayList<GeneratedEpubWordTiming>(timingArray.length())
        for (index in 0 until timingArray.length()) {
            val item = timingArray.optJSONObject(index) ?: error("The generated word-timing manifest contains an invalid entry.")
            val segmentId = item.optString("segment_id")
            val segment = segments[segmentId] ?: error("The timing manifest references a segment that is no longer in this project.")
            val coordinates = segment.stableKey.removePrefix("\${segment.chapterId}:").split(':')
            require(coordinates.size == 3) { "A generated segment has invalid source EPUB coordinates." }
            val sourceBlockOrdinal = coordinates[0].toIntOrNull()
                ?: error("A generated segment has an invalid source paragraph identity.")
            val sourceStart = coordinates[1].toIntOrNull()
                ?: error("A generated segment has an invalid source character start.")
            val sourceEnd = coordinates[2].toIntOrNull()
                ?: error("A generated segment has an invalid source character end.")
            require(sourceBlockOrdinal == item.optInt("source_block_ordinal", -1) &&
                item.optInt("source_char_start", -1) >= sourceStart &&
                item.optInt("source_char_end", -1) <= sourceEnd) {
                "A generated word timing no longer points to the original EPUB text."
            }
            timings += GeneratedEpubWordTiming(
                sourceBlockOrdinal, item.getInt("source_char_start"), item.getInt("source_char_end"),
                item.getString("word"), item.getLong("start_ms"), item.getLong("end_ms"),
                item.optDouble("confidence", 0.0),
            )
        }

        val m4b = exports.resolve(savedExport)
        val authority = "\${context.packageName}.files"
        val audioUri = FileProvider.getUriForFile(context, authority, m4b)
        val epubUri = FileProvider.getUriForFile(context, authority, sourceEpub)
        val import = audioImporter.importFiles(listOf(audioUri), persistAccess = false, prepareReading = false)
        val bookId = import.bookIds.singleOrNull() ?: error("ReadAlong could not create one library entry for the generated M4B.")
        val existingEdition = database.importedEpubDao().find(bookId)
        val edition = existingEdition ?: run {
            importedEpub.import(bookId, epubUri)
            requireNotNull(database.importedEpubDao().find(bookId)) {
                "The generated audiobook was added, but its source EPUB could not be attached."
            }
        }
        val count = importedEpub.applyGeneratedWordTimings(bookId, edition.editionId, timings)
        return GeneratorPlayableBookResult(bookId, count, existingEdition != null)
    }
}
