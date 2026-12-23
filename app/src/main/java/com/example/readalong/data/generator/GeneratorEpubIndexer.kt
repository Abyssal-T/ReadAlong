package com.example.readalong.data.generator

import com.example.readalong.data.local.ImportedEpubDao
import com.example.readalong.data.local.ReadAlongDatabase
import org.json.JSONArray

/**
 * Builds a compact chapter index from ReadAlong's already-imported EPUB. It reads only TOC
 * metadata plus bounded 200-block pages; it never loads the full book text into memory.
 */
class GeneratorEpubIndexer(
    private val libraryDatabase: ReadAlongDatabase,
    private val generatorRepository: GeneratorRepository,
    private val pageSize: Int = 200,
) {
    init { require(pageSize in 25..500) }

    suspend fun index(
        projectId: String,
        bookId: String,
        editionId: String,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): List<GeneratorChapterEntity> {
        val chapters = ArrayList<GeneratorChapterEntity>()
        indexEach(projectId, bookId, editionId, onProgress) { chapters += it }
        return chapters
    }

    /**
     * Indexes and emits chapter rows incrementally. The list-returning API remains available for
     * existing callers, while large-book flows can avoid retaining every Room entity.
     */
    suspend fun indexEach(
        projectId: String,
        bookId: String,
        editionId: String,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onChapterIndexed: suspend (GeneratorChapterEntity) -> Unit,
    ): Int {
        val epubDao: ImportedEpubDao = libraryDatabase.importedEpubDao()
        val totalBlocks = epubDao.blockCount(bookId, editionId)
        require(totalBlocks > 0) { "The imported EPUB has no readable text blocks." }

        val contentsJson = libraryDatabase.bookDao().metadata("epub_contents:$editionId")
        val navigation = parseNavigation(contentsJson, totalBlocks)
        val ranges = if (navigation.isNotEmpty()) {
            val result = mutableListOf<Triple<String, Int, Int>>()
            if (navigation.first().second > 0) result += Triple("Opening", 0, navigation.first().second)
            navigation.forEachIndexed { index, item ->
                val end = navigation.getOrNull(index + 1)?.second ?: totalBlocks
                if (end > item.second) result += Triple(item.first, item.second, end)
            }
            result
        } else {
            deriveSpineRanges(epubDao, bookId, editionId, totalBlocks, onProgress)
        }

        var indexedCount = 0
        var rangeOffset = 0
        while (rangeOffset < ranges.size) {
            val end = minOf(rangeOffset + GeneratorRepository.DEFAULT_PAGE_SIZE, ranges.size)
            val batch = ranges.subList(rangeOffset, end).map { range ->
                GeneratorChapterDraft(range.first, range.second, range.third)
            }
            val persisted = generatorRepository.ensureChapterBatch(projectId, rangeOffset, batch)
            for (chapter in persisted) onChapterIndexed(chapter)
            indexedCount += persisted.size
            rangeOffset = end
        }
        return indexedCount
    }

    private fun parseNavigation(json: String?, totalBlocks: Int): List<Pair<String, Int>> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim().take(500)
                    val ordinal = item.optInt("ordinal", -1)
                    if (title.isNotBlank() && ordinal in 0 until totalBlocks) add(title to ordinal)
                }
            }.sortedBy { it.second }.distinctBy { it.second }
        }.getOrDefault(emptyList())
    }

    private suspend fun deriveSpineRanges(
        dao: ImportedEpubDao,
        bookId: String,
        editionId: String,
        totalBlocks: Int,
        onProgress: (Int, Int) -> Unit,
    ): List<Triple<String, Int, Int>> {
        val ranges = mutableListOf<Triple<String, Int, Int>>()
        var currentSpine: Int? = null
        var currentStart = 0
        var section = 0
        var offset = 0
        while (offset < totalBlocks) {
            val page = dao.blockPage(bookId, editionId, pageSize, offset)
            if (page.isEmpty()) break
            page.forEach { block ->
                if (currentSpine == null) {
                    currentSpine = block.spine
                    currentStart = block.ordinal
                } else if (block.spine != currentSpine) {
                    ranges += Triple("Section ${section + 1}", currentStart, block.ordinal)
                    section++
                    currentSpine = block.spine
                    currentStart = block.ordinal
                }
            }
            offset += page.size
            onProgress(offset.coerceAtMost(totalBlocks), totalBlocks)
        }
        if (currentSpine != null && currentStart < totalBlocks) {
            ranges += Triple("Section ${section + 1}", currentStart, totalBlocks)
        }
        return ranges
    }
}
