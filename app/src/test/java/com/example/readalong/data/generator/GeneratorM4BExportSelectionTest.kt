package com.example.readalong.data.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlinx.coroutines.runBlocking

class GeneratorM4BExportSelectionTest {

    @Test
    fun fullExportRequiresEverySegmentInEveryChapter() {
        val chapters = listOf(chapter("c1", 0), chapter("c2", 1))
        val segments = listOf(segment("s1", "c1", 0), segment("s2", "c2", 0))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { GeneratorM4BExportSelectionBuilder.select(
                chapters, segments, GeneratorM4BExportScope.FULL,
            ) { it.id == "s1" } }
        }
        assertEquals("Full audiobook export requires verified audio for every segment.", failure.message)
    }

    @Test
    fun completedChaptersStopsBeforeFirstIncompleteChapter() {
        val chapters = listOf(chapter("c1", 0), chapter("c2", 1), chapter("c3", 2))
        val segments = listOf(
            segment("s1", "c1", 0),
            segment("s2", "c1", 1),
            segment("s3", "c2", 0),
            segment("s4", "c3", 0),
        )

        val selection = runBlocking { GeneratorM4BExportSelectionBuilder.select(
            chapters, segments, GeneratorM4BExportScope.COMPLETED_CHAPTERS,
        ) { it.id in setOf("s1", "s2", "s4") } }

        assertEquals(listOf("c1"), selection.chapters.map { it.id })
        assertEquals(listOf("s1", "s2"), selection.segments.map { it.id })
        assertEquals(3, selection.sourceChapterCount)
        assertEquals(4, selection.sourceSegmentCount)
    }

    @Test
    fun currentProgressIncludesOnlyContiguousReadyPrefixOfNextChapter() {
        val chapters = listOf(chapter("c1", 0), chapter("c2", 1), chapter("c3", 2))
        val segments = listOf(
            segment("s1", "c1", 0),
            segment("s2", "c1", 1),
            segment("s3", "c2", 0),
            segment("s4", "c2", 1),
            segment("s5", "c2", 2),
            segment("s6", "c3", 0),
        )

        val selection = runBlocking { GeneratorM4BExportSelectionBuilder.select(
            chapters, segments, GeneratorM4BExportScope.CURRENT_PROGRESS,
        ) { it.id in setOf("s1", "s2", "s3", "s5", "s6") } }

        assertEquals(listOf("c1", "c2"), selection.chapters.map { it.id })
        assertEquals(listOf("s1", "s2", "s3"), selection.segments.map { it.id })
    }

    @Test
    fun progressExportFailsWhenNoAudioIsVerified() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { GeneratorM4BExportSelectionBuilder.select(
                listOf(chapter("c1", 0)),
                listOf(segment("s1", "c1", 0)),
                GeneratorM4BExportScope.CURRENT_PROGRESS,
            ) { false } }
        }
        assertEquals("No verified audio is ready for a progress export yet.", failure.message)
    }

    @Test
    fun selectionRejectsNonContiguousChapterOrSegmentOrdinals() {
        val chapterFailure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { GeneratorM4BExportSelectionBuilder.select(
                listOf(chapter("c1", 1)),
                listOf(segment("s1", "c1", 0)),
                GeneratorM4BExportScope.CURRENT_PROGRESS,
            ) { true } }
        }
        assertEquals("Chapter order is incomplete. Re-index the EPUB before exporting.", chapterFailure.message)

        val segmentFailure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { GeneratorM4BExportSelectionBuilder.select(
                listOf(chapter("c1", 0)),
                listOf(segment("s1", "c1", 1)),
                GeneratorM4BExportScope.CURRENT_PROGRESS,
            ) { true } }
        }
        assertEquals("A chapter has missing or duplicate speech segment ordinals.", segmentFailure.message)
    }

    @Test
    fun selectionHandlesTenThousandChaptersWithoutAChapterCountCeiling() {
        val chapters = (0 until 10_000).map { chapter("c$it", it) }
        val segments = chapters.mapIndexed { index, chapter ->
            segment("s$index", chapter.id, 0)
        }

        val selection = runBlocking {
            GeneratorM4BExportSelectionBuilder.select(
                chapters,
                segments,
                GeneratorM4BExportScope.FULL,
            ) { true }
        }

        assertEquals(10_000, selection.sourceChapterCount)
        assertEquals(10_000, selection.sourceSegmentCount)
        assertEquals(10_000, selection.chapters.size)
        assertEquals(10_000, selection.segments.size)
        assertEquals("c0", selection.chapters.first().id)
        assertEquals("c9999", selection.chapters.last().id)
    }

    private fun chapter(id: String, ordinal: Int) = GeneratorChapterEntity(
        id = id,
        projectId = "project",
        ordinal = ordinal,
        title = "Chapter ${ordinal + 1}",
        sourceStart = ordinal * 100,
        sourceEnd = (ordinal + 1) * 100,
    )

    private fun segment(id: String, chapterId: String, ordinal: Int) = GeneratorSegmentEntity(
        id = id,
        projectId = "project",
        chapterId = chapterId,
        stableKey = "$chapterId:$ordinal",
        ordinal = ordinal,
        sourceText = "Sample text",
        speakerId = "narrator",
        voiceProfileId = null,
        audioPath = "audio/$id.wav",
        audioSha256 = "a".repeat(64),
        updatedAt = 1L,
    )
}
