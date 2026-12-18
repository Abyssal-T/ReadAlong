package com.example.readalong.data.generator

import com.example.readalong.data.local.ImportedEpubBlockEntity
import com.example.readalong.data.local.ReadAlongDatabase

/**
 * Lazy, bounded chapter text access. Each call reads only one requested page of imported blocks;
 * callers must not collect every page into a full-book list.
 */
data class GeneratorChapterTextChunk(
    val text: String,
    val nextBlockOffset: Int,
    val nextCharOffset: Int,
    val endReached: Boolean,
)

class GeneratorChapterReader(
    private val libraryDatabase: ReadAlongDatabase,
    private val generatorDatabase: GeneratorDatabase,
    private val maxPageSize: Int = 200,
) {
    init { require(maxPageSize in 1..500) }


    suspend fun readTextChunk(
        projectId: String,
        chapterId: String,
        blockOffset: Int,
        charOffset: Int = 0,
        maxChars: Int = 60_000,
        maxBlocks: Int = maxPageSize,
    ): GeneratorChapterTextChunk {
        require(maxChars in 1..60_000) { "Text chunk exceeds the 60,000-character analysis bound." }
        require(maxBlocks in 1..maxPageSize) { "Block count exceeds the configured bound." }
        require(blockOffset >= 0 && charOffset >= 0)
        val dao = generatorDatabase.generatorDao()
        val project = dao.project(projectId) ?: error("Unknown generator project.")
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Chapter does not belong to this project." }
        val bookId = project.sourceBookId ?: error("Project is not linked to an imported EPUB.")
        val editionId = project.sourceEditionId ?: error("Project is missing its imported EPUB edition.")
        val blockCount = chapter.sourceEnd - chapter.sourceStart
        require(blockOffset <= blockCount) { "Block continuation offset is outside the chapter." }
        var nextBlock = blockOffset
        var nextChar = charOffset
        val output = StringBuilder(minOf(maxChars, 8_192))
        val page = libraryDatabase.importedEpubDao()
            .blockPage(bookId, editionId, minOf(maxBlocks, blockCount - blockOffset), chapter.sourceStart + blockOffset)
        require(page.isNotEmpty() || blockOffset >= blockCount) {
            "Missing imported EPUB block at ordinal ${chapter.sourceStart + blockOffset}."
        }
        for (block in page) {
            if (output.length >= maxChars) break
            require(nextChar <= block.text.length) { "Text continuation offset is outside the source block." }
            val remaining = maxChars - output.length
            val available = block.text.length - nextChar
            val take = minOf(available, remaining)
            if (take > 0) output.append(block.text, nextChar, nextChar + take)
            if (take < available) {
                nextChar += take
                break
            }
            nextBlock++
            nextChar = 0
            if (nextBlock < blockCount && output.length < maxChars) output.append('\n')
        }
        return GeneratorChapterTextChunk(
            text = output.toString(),
            nextBlockOffset = nextBlock,
            nextCharOffset = nextChar,
            endReached = nextBlock >= blockCount,
        )
    }

    suspend fun readPage(
        projectId: String,
        chapterId: String,
        pageOffset: Int,
        pageSize: Int = maxPageSize,
    ): List<ImportedEpubBlockEntity> {
        require(pageOffset >= 0) { "Page offset cannot be negative." }
        require(pageSize in 1..maxPageSize) { "Page size exceeds the configured bound." }

        val dao = generatorDatabase.generatorDao()
        val project = dao.project(projectId) ?: error("Unknown generator project.")
        val chapter = dao.chapter(chapterId) ?: error("Unknown generator chapter.")
        require(chapter.projectId == projectId) { "Chapter does not belong to this project." }
        val bookId = project.sourceBookId ?: error("Project is not linked to an imported EPUB.")
        val editionId = project.sourceEditionId ?: error("Project is missing its imported EPUB edition.")
        val absoluteOffset = chapter.sourceStart + pageOffset
        if (absoluteOffset >= chapter.sourceEnd) return emptyList()

        val boundedCount = minOf(pageSize, chapter.sourceEnd - absoluteOffset)
        return libraryDatabase.importedEpubDao().blockPage(bookId, editionId, boundedCount, absoluteOffset)
    }
}
