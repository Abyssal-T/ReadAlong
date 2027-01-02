package com.example.readalong.data

import com.example.readalong.data.processing.TranscriptionPlan
import com.example.readalong.data.local.AudioChapterEntity
import com.example.readalong.data.local.AudioFileEntity
import com.example.readalong.domain.transcription.TranscriptionInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionPlanTest {
    private val uri = "content://com.android.externalstorage.documents/tree/primary%3AAudiobooks/document/primary%3AAudiobooks%2FThe%20Count%20of%20Monte%20Cristo.m4b"
    private fun longBook(units: Int) = List(units) { i ->
        TranscriptionInput("book-1", "chapter-${i / 120}", if (i % 500 == 499) null else uri, i * 30_000L, i * 30_000L + 30_000, false, (i % 900) * 30_000L)
    }

    @Test fun compactPlanRoundTrips() {
        val plan = longBook(6_600)
        assertEquals(plan, TranscriptionPlan.decode(TranscriptionPlan.encode(plan)))
        assertEquals(emptyList<TranscriptionInput>(), TranscriptionPlan.decode(TranscriptionPlan.encode(emptyList())))
    }

    @Test fun compactPlanIsMuchSmallerThanLegacy() {
        val plan = longBook(6_600)
        val compact = TranscriptionPlan.encode(plan).length
        val legacy = legacy(plan).length
        assertTrue("compact=$compact legacy=$legacy", compact * 4 < legacy)
        assertTrue("A 55-hour plan must fit well inside a 2 MB CursorWindow: $compact", compact < 600_000)
    }

    @Test fun legacyCheckpointsStillDecode() {
        val plan = longBook(40) + TranscriptionInput("demo", "c", null, 0, 1000, true, 0)
        assertEquals(plan, TranscriptionPlan.decode(legacy(plan)))
        assertEquals(emptyList<TranscriptionInput>(), TranscriptionPlan.decode("[]"))
    }

    /** Units the way [TranscriptionPlan.inputs] cuts them: 30 s steps per file, book-wide clock. */
    private fun files(vararg lengths: Long, chapterAt: Long? = null) = buildList {
        var offset = 0L
        lengths.forEachIndexed { file, length ->
            var position = 0L
            while (position < length) {
                val end = minOf(position + 30_000, length, chapterAt?.takeIf { file == 0 && it > position } ?: Long.MAX_VALUE)
                add(TranscriptionInput("book", if (chapterAt != null && file == 0 && position >= chapterAt) "chapter-b" else "chapter-$file",
                    "content://file$file", offset + position, offset + end, false, position))
                position = end
            }
            offset += length
        }
    }

    @Test fun selectedAudiobookRangeBuildsOnlySelectedAudioChunks() {
        val file = AudioFileEntity("file", "book", "content://audio", "book.m4b", 0, 120_000L, null)
        val chapters = listOf(
            AudioChapterEntity("c1", "file", "Opening", 0, 0, 30_000),
            AudioChapterEntity("c2", "file", "Chapter 2", 1, 30_000, 60_000),
            AudioChapterEntity("c3", "file", "Chapter 3", 2, 60_000, 90_000),
            AudioChapterEntity("c4", "file", "Chapter 4", 3, 90_000, 120_000),
        )
        val plan = TranscriptionPlan.buildAudioInputs("book", listOf(file), chapters, "2:3")
        assertEquals(listOf("c2", "c3"), plan.map { it.chapterId }.distinct())
        assertEquals(2, plan.size)
        assertEquals(30_000L, plan.first().startMs)
        assertEquals(90_000L, plan.last().endMs)
        assertTrue(plan.all { it.endMs - it.startMs <= TranscriptionPlan.CHUNK_MS })
    }

    @Test fun selectedRangeCrossesFilesUsingBookWideTimeline() {
        val files = listOf(
            AudioFileEntity("f1", "book", "content://one", "one.m4b", 0, 60_000L, null),
            AudioFileEntity("f2", "book", "content://two", "two.m4b", 1, 60_000L, null),
        )
        val chapters = listOf(
            AudioChapterEntity("c1", "f1", "One", 0, 0, 30_000),
            AudioChapterEntity("c2", "f1", "Two", 1, 30_000, 60_000),
            AudioChapterEntity("c3", "f2", "Three", 2, 0, 30_000),
            AudioChapterEntity("c4", "f2", "Four", 3, 30_000, 60_000),
        )
        val plan = TranscriptionPlan.buildAudioInputs("book", files, chapters, "2:3")
        assertEquals(listOf("c2", "c3"), plan.map { it.chapterId }.distinct())
        assertEquals(30_000L, plan.first().startMs)
        assertEquals(90_000L, plan.last().endMs)
        assertEquals("content://two", plan.last().audioUri)
        assertEquals(0L, plan.last().fileStartMs)
    }

    @Test fun storyChapterNumbersResolveAgainstEmbeddedTitlesNotListPositions() {
        val file = AudioFileEntity("file", "book", "content://audio", "book.m4b", 0, 600_000L, null)
        val chapters = (200..354).mapIndexed { index, number ->
            AudioChapterEntity("c$number", "file", "Chapter $number - Story title $number", index,
                index * 3_000L, (index + 1) * 3_000L)
        }
        val selected = com.example.readalong.data.processing.AudioChapterRange.resolve(chapters, 200, 354)
        assertEquals(155, selected.size)
        assertEquals("c200", selected.first().id)
        assertEquals("c354", selected.last().id)
        val plan = TranscriptionPlan.buildAudioInputs("book", listOf(file), chapters, "200:354")
        assertEquals(155, plan.map { it.chapterId }.distinct().size)
        assertEquals(0L, plan.first().startMs)
        assertEquals(465_000L, plan.last().endMs)
    }

    @Test fun storyChapterNumberRangeCanSelectMiddleOfLongerAudiobook() {
        val file = AudioFileEntity("file", "book", "content://audio", "book.m4b", 0, 1_200_000L, null)
        val chapters = (1..400).map { number ->
            AudioChapterEntity("c$number", "file", "Chapter $number - Title", number - 1,
                (number - 1) * 3_000L, number * 3_000L)
        }
        val selected = com.example.readalong.data.processing.AudioChapterRange.resolve(chapters, 200, 354)
        assertEquals(155, selected.size)
        assertEquals("c200", selected.first().id)
        assertEquals("c354", selected.last().id)
    }

    @Test fun invalidOrUnavailableSelectedRangeFailsClosed() {
        val file = AudioFileEntity("file", "book", "content://audio", "book.m4b", 0, 60_000L, null)
        val chapters = listOf(AudioChapterEntity("c1", "file", "One", 0, 0, 30_000))
        for (range in listOf("0:1", "2:1", "1:2", "1", "abc:1")) {
            try {
                TranscriptionPlan.buildAudioInputs("book", listOf(file), chapters, range)
                throw AssertionError("Expected invalid range to fail: $range")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun correctedLengthKeepsProgress() {
        // The player finds the single file 40 ms longer than its metadata said.
        assertEquals(TranscriptionPlan.Carry(50, null), TranscriptionPlan.carryOver(files(3_000_000), 50, files(3_000_040)))
    }

    @Test fun smallShiftLeavesLaterFilesAlone() {
        // File 1 is 20 ms longer; file 2's saved text is 20 ms early, which is fine. The chunk across the old end is redone.
        assertEquals(TranscriptionPlan.Carry(30, null), TranscriptionPlan.carryOver(files(600_000, 600_000), 30, files(600_020, 600_000)))
    }

    @Test fun largeShiftRedoesOnlyLaterFiles() {
        assertEquals(TranscriptionPlan.Carry(20, 600_000), TranscriptionPlan.carryOver(files(600_000, 600_000), 30, files(602_000, 600_000)))
        // Work that hasn't reached the changed part is all kept.
        assertEquals(TranscriptionPlan.Carry(10, null), TranscriptionPlan.carryOver(files(600_000, 600_000), 10, files(602_000, 600_000)))
    }

    @Test fun changedFilesOrChaptersStartOver() {
        assertNull(TranscriptionPlan.carryOver(files(600_000, 600_000), 30, files(600_000)))
        assertNull(TranscriptionPlan.carryOver(files(600_000), 10, files(600_000, chapterAt = 45_000)))
    }

    /** The v1 encoder, kept verbatim so saved checkpoints from 0.35.2 and earlier stay covered. */
    private fun legacy(inputs: List<TranscriptionInput>): String = org.json.JSONArray().apply { inputs.forEach { input ->
        put(org.json.JSONObject().put("book", input.bookId).put("chapter", input.chapterId).put("uri", input.audioUri)
            .put("start", input.startMs).put("end", input.endMs).put("demo", input.isDemo).put("fileStart", input.fileStartMs))
    } }.toString()
}
