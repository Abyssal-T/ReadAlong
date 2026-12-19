package com.example.readalong.data.generator

import com.example.readalong.data.local.ImportedEpubBlockEntity
import com.example.readalong.data.local.ReadAlongDatabase

/**
 * Lazy, bounded chapter text access. Restored portable projects read from their own source-block
 * table; projects created from the library continue reading the library's current EPUB edition.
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
        val blockCount = chapter.sourceEnd - chapter.sourceStart
        require(blockOffset <= blockCount) { "Block continuation offset is outside the chapter." }
        var nextBlock = blockOffset
        var nextChar = charOffset
        val output = StringBuilder(minOf(maxChars, 8_192))
        val page = readTextPage(project, chapter.sourceStart + blockOffset, minOf(maxBlocks, blockCount - blockOffset))
        require(page.isNotEmpty() || blockOffset >= blockCount) {
            "Missing imported EPUB block at ordinal ${chapter.sourceStart + blockOffset}."
        }
        for (text in page) {
            if (output.length >= maxChars) break
            require(nextChar <= text.length) { "Text continuation offset is outside the source block." }
            val remaining = maxChars - output.length
            val available = text.length - nextChar
            val take = minOf(available, remaining)
            if (take > 0) output.append(text, nextChar, nextChar + take)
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
        val absoluteOffset = chapter.sourceStart + pageOffset
        if (absoluteOffset >= chapter.sourceEnd) return emptyList()
        val boundedCount = minOf(pageSize, chapter.sourceEnd - absoluteOffset)
        val bookId = project.sourceBookId
        val editionId = project.sourceEditionId
        if (bookId != null && editionId != null) {
            return libraryDatabase.importedEpubDao().blockPage(bookId, editionId, boundedCount, absoluteOffset)
        }
        require(bookId == null && editionId == null) { "Project has an incomplete library EPUB reference." }
        return dao.sourceBlockPage(projectId, absoluteOffset, boundedCount).map { block ->
            ImportedEpubBlockEntity(
                bookId = project.id,
                editionId = "portable-" + project.id,
                ordinal = block.ordinal,
                spine = block.spine,
                href = block.href,
                text = block.text,
                kind = block.kind,
                stylesJson = block.stylesJson,
                centered = block.centered,
                anchorsJson = "[]",
                startMs = -1,
                endMs = -1,
                confidence = 0f,
            )
        }
    }

    private suspend fun readTextPage(
        project: GeneratorProjectEntity,
        absoluteOffset: Int,
        count: Int,
    ): List<String> {
        if (count <= 0) return emptyList()
        val bookId = project.sourceBookId
        val editionId = project.sourceEditionId
        if (bookId != null && editionId != null) {
            return libraryDatabase.importedEpubDao().blockPage(bookId, editionId, count, absoluteOffset).map { it.text }
        }
        require(bookId == null && editionId == null) { "Project has an incomplete library EPUB reference." }
        return generatorDatabase.generatorDao().sourceBlockPage(project.id, absoluteOffset, count).map { it.text }
    }
}
