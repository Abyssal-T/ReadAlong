package com.example.readalong.data.generator

import com.example.readalong.data.epub.GeneratedEpubWordTiming
import com.example.readalong.data.epub.ImportedEpubRepository
import com.example.readalong.data.local.ReadAlongDatabase
import org.json.JSONArray

/** Applies a verified generated M4B timeline to the exact source EPUB edition. */
class GeneratorPlaybackSyncCoordinator(
    private val database: ReadAlongDatabase,
    private val repository: GeneratorRepository,
    private val exports: GeneratorM4BExportStore,
    private val importedEpub: ImportedEpubRepository,
) {
    suspend fun apply(exportId: String): Int {
        val savedExport = requireNotNull(repository.getExport(exportId)) { "The generated audiobook export is no longer available." }
        require(savedExport.exportScope == GeneratorM4BExportScope.FULL.wireValue) {
            "Only a full audiobook export can replace the source EPUB's complete reading timeline."
        }
        require(exports.verifyExport(exportId)) { "The generated M4B failed its local integrity check. Export it again before syncing." }
        val project = requireNotNull(repository.getProject(savedExport.projectId)) { "The generator project is missing." }
        val bookId = project.sourceBookId?.takeIf { it.isNotBlank() }
            ?: error("This project is not linked to a ReadAlong library book. Reopen the source EPUB from the library to create a linked project.")
        val editionId = project.sourceEditionId?.takeIf { it.isNotBlank() }
            ?: error("This project has no source EPUB edition identity. Re-index the source EPUB before syncing.")
        val book = requireNotNull(database.bookDao().findBook(bookId)) { "The source audiobook is no longer in the library." }
        require(kotlin.math.abs(book.durationMs - savedExport.durationMs) <= AUDIO_DURATION_TOLERANCE_MS) {
            "The generated M4B is \${savedExport.durationMs} ms, but the audio currently attached to this book is \${book.durationMs} ms. Attach the generated M4B to this book first, then apply its timings."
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
        return importedEpub.applyGeneratedWordTimings(bookId, editionId, timings)
    }

    private companion object { const val AUDIO_DURATION_TOLERANCE_MS = 2_000L }
}
