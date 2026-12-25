package com.example.readalong.data.epub

import com.example.readalong.data.local.ImportedEpubBlockEntity
import com.example.readalong.data.local.ImportedEpubChapterSummaryBlock
import com.example.readalong.data.local.ImportedEpubTimedBlockStart
import com.example.readalong.data.local.ImportedEpubEntity
import com.example.readalong.data.local.ReadAlongDatabase

/** One EPUB contents entry; [startMs] is the earliest matched audio time in its section, or -1 when unmatched. */
data class TimedEpubChapter(val ordinal: Int, val title: String, val startMs: Long)

/**
 * Shared by the reader's Contents and the player's chapter list. Load only the small timed-ordinal
 * projection, never every paragraph's full text, when building a 10k-chapter navigation list.
 */
suspend fun ReadAlongDatabase.epubChapters(edition: ImportedEpubEntity): List<TimedEpubChapter> {
    val nav = runCatching {
        val rows = org.json.JSONArray(bookDao().metadata("epub_contents:${edition.editionId}") ?: "[]")
        (0 until rows.length()).map { rows.getJSONObject(it).let { row -> row.getInt("ordinal") to row.getString("title") } }
    }.getOrDefault(emptyList())
    val dao = importedEpubDao()
    val timedBlocks = dao.timedBlockStarts(edition.bookId, edition.editionId)
    if (nav.isNotEmpty()) return epubChaptersFromTimedStarts(nav, timedBlocks)
    val summaries = dao.chapterSummaryBlocks(edition.bookId, edition.editionId)
    return epubChaptersFromSummaryBlocks(summaries, timedBlocks)
}

/** Compatibility helper for callers/tests that already hold block rows. */
fun epubChapters(nav: List<Pair<Int, String>>, blocks: List<ImportedEpubBlockEntity>): List<TimedEpubChapter> {
    val entries = if (nav.isNotEmpty()) nav else blocks.groupBy { it.spine }.values.map { section ->
        section.first().ordinal to (
            section.filter { it.kind.startsWith("H") }.take(3).joinToString(" · ") { it.text }
                .ifBlank { section.first().text.take(100) }
            )
    }
    return epubChaptersFromTimedStarts(
        entries,
        blocks.asSequence().filter { it.startMs >= 0 }.map { ImportedEpubTimedBlockStart(it.ordinal, it.startMs) }.sortedBy { it.ordinal }.toList(),
    )
}

private fun epubChaptersFromSummaryBlocks(
    blocks: List<ImportedEpubChapterSummaryBlock>,
    timedBlocks: List<ImportedEpubTimedBlockStart>,
): List<TimedEpubChapter> {
    val entries = blocks.groupBy { it.spine }.values.map { section ->
        section.first().ordinal to (
            section.filter { it.kind.startsWith("H") }.take(3).joinToString(" · ") { it.text }
                .ifBlank { section.first().text.take(100) }
            )
    }
    return epubChaptersFromTimedStarts(entries, timedBlocks)
}

internal fun epubChaptersFromTimedStarts(
    nav: List<Pair<Int, String>>,
    timedBlocks: List<ImportedEpubTimedBlockStart>,
): List<TimedEpubChapter> {
    val ordered = nav.distinctBy { it.first }.sortedBy { it.first }
    var timedOffset = 0
    return ordered.mapIndexed { index, (ordinal, title) ->
        val end = ordered.getOrNull(index + 1)?.first ?: Int.MAX_VALUE
        while (timedOffset < timedBlocks.size && timedBlocks[timedOffset].ordinal < ordinal) timedOffset++
        var scan = timedOffset
        var earliest = Long.MAX_VALUE
        while (scan < timedBlocks.size && timedBlocks[scan].ordinal < end) {
            earliest = minOf(earliest, timedBlocks[scan].startMs)
            scan++
        }
        timedOffset = scan
        TimedEpubChapter(ordinal, title, earliest.takeIf { it != Long.MAX_VALUE } ?: -1L)
    }
}
