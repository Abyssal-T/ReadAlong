package com.example.readalong.data.generator

enum class GeneratorM4BExportScope(val wireValue: String, val displayName: String) {
    FULL("FULL", "Full audiobook"),
    COMPLETED_CHAPTERS("COMPLETED_CHAPTERS", "Completed chapters"),
    CURRENT_PROGRESS("CURRENT_PROGRESS", "Current progress"),
}

data class GeneratorM4BExportSelection(
    val chapters: List<GeneratorChapterEntity>,
    val segments: List<GeneratorSegmentEntity>,
    val sourceChapterCount: Int,
    val sourceSegmentCount: Int,
)

/**
 * Selects a story-contiguous export snapshot without modifying the project or its audio.
 * Progress exports stop at the first unfinished chapter and may include only the ready prefix
 * of that chapter, so the resulting M4B never jumps over missing story content.
 */
object GeneratorM4BExportSelectionBuilder {
    suspend fun select(
        chapters: List<GeneratorChapterEntity>,
        segments: List<GeneratorSegmentEntity>,
        scope: GeneratorM4BExportScope,
        isAudioReady: suspend (GeneratorSegmentEntity) -> Boolean,
    ): GeneratorM4BExportSelection {
        val orderedChapters = chapters.sortedBy { it.ordinal }
        require(orderedChapters.isNotEmpty()) { "The EPUB has no indexed chapters." }
        require(orderedChapters.map { it.ordinal } == orderedChapters.indices.toList()) {
            "Chapter order is incomplete. Re-index the EPUB before exporting."
        }
        require(orderedChapters.map { it.id }.distinct().size == orderedChapters.size) {
            "The project contains duplicate chapter identities."
        }
        require(segments.map { it.id }.distinct().size == segments.size) {
            "The project contains duplicate speech segment identities."
        }
        val chapterIds = orderedChapters.mapTo(hashSetOf()) { it.id }
        require(segments.all { it.chapterId in chapterIds }) {
            "Some speech segments refer to chapters that are no longer in this project."
        }
        val grouped = segments.groupBy { it.chapterId }.mapValues { (_, items) -> items.sortedBy { it.ordinal } }
        grouped.values.forEach { items ->
            require(items.map { it.ordinal } == items.indices.toList()) {
                "A chapter has missing or duplicate speech segment ordinals."
            }
        }

        val includedChapters = mutableListOf<GeneratorChapterEntity>()
        val includedSegments = mutableListOf<GeneratorSegmentEntity>()
        when (scope) {
            GeneratorM4BExportScope.FULL -> {
                orderedChapters.forEach { chapter ->
                    val items = grouped[chapter.id].orEmpty()
                    require(items.isNotEmpty()) {
                        "Full audiobook export requires every chapter to be analyzed and planned."
                    }
                    for (segment in items) {
                        require(isAudioReady(segment)) {
                            "Full audiobook export requires verified audio for every segment."
                        }
                    }
                    includedChapters += chapter
                    includedSegments += items
                }
            }
            GeneratorM4BExportScope.COMPLETED_CHAPTERS -> {
                for (chapter in orderedChapters) {
                    val items = grouped[chapter.id].orEmpty()
                    if (items.isEmpty()) break
                    var chapterComplete = true
                    for (segment in items) {
                        if (!isAudioReady(segment)) {
                            chapterComplete = false
                            break
                        }
                    }
                    if (!chapterComplete) break
                    includedChapters += chapter
                    includedSegments += items
                }
                require(includedSegments.isNotEmpty()) {
                    "No completed chapters are ready yet. Generate and verify a chapter first."
                }
            }
            GeneratorM4BExportScope.CURRENT_PROGRESS -> {
                for (chapter in orderedChapters) {
                    val items = grouped[chapter.id].orEmpty()
                    if (items.isEmpty()) break
                    val readyPrefix = mutableListOf<GeneratorSegmentEntity>()
                    for (segment in items) {
                        if (!isAudioReady(segment)) break
                        readyPrefix += segment
                    }
                    if (readyPrefix.isEmpty()) break
                    includedChapters += chapter
                    includedSegments += readyPrefix
                    if (readyPrefix.size < items.size) break
                }
                require(includedSegments.isNotEmpty()) {
                    "No verified audio is ready for a progress export yet."
                }
            }
        }

        return GeneratorM4BExportSelection(
            chapters = includedChapters,
            segments = includedSegments,
            sourceChapterCount = orderedChapters.size,
            sourceSegmentCount = segments.size,
        )
    }
}
