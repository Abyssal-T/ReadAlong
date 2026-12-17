package com.example.readalong.data.generator

import com.example.readalong.data.local.ImportedEpubBlockEntity
import com.example.readalong.data.local.ReadAlongDatabase

/**
 * Lazy, bounded chapter text access. Each call reads only one requested page of imported blocks;
 * callers must not collect every page into a full-book list.
 */
class GeneratorChapterReader(
    private val libraryDatabase: ReadAlongDatabase,
    private val generatorDatabase: GeneratorDatabase,
    private val maxPageSize: Int = 200,
) {
    init { require(maxPageSize in 1..500) }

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
