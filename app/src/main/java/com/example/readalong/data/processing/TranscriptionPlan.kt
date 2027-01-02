package com.example.readalong.data.processing

import androidx.room.withTransaction
import com.example.readalong.data.local.*
import com.example.readalong.data.reading.DemoTranscript
import com.example.readalong.domain.transcription.TranscriptionInput

/** Resolves user-entered story chapter numbers against embedded chapter titles.
 * If titles carry explicit chapter numbers (e.g. "Chapter 200 - ..."), those numbers
 * win over the audiobook list position. Positional selection is retained for unnumbered titles.
 */
object AudioChapterRange {
    private val leadingNumber = Regex("""(?i)^\s*(?:(?:chapter|ch\.?|part|book)\s*[-#: ]?\s*(\d+)\b|(\d+)(?=\s*[-.:)]|\s*$))""")

    fun numberedBounds(chapters: List<AudioChapterEntity>): Pair<Int, Int>? {
        val numbers = chapters.mapNotNull { chapter ->
            leadingNumber.find(chapter.title.trim())?.groupValues?.drop(1)
                ?.firstOrNull { it.isNotBlank() }?.toIntOrNull()
        }
        return if (numbers.size == chapters.size && numbers.isNotEmpty()) numbers.minOrNull()!! to numbers.maxOrNull()!! else null
    }

    fun resolve(chapters: List<AudioChapterEntity>, first: Int, last: Int): List<AudioChapterEntity> {
        require(first >= 1 && last >= first) { "Enter a valid inclusive chapter range." }
        val numbered = chapters.map { chapter ->
            val match = leadingNumber.find(chapter.title.trim())
            chapter to (match?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.toIntOrNull())
        }
        val hasNumbers = numbered.any { it.second != null }
        if (hasNumbers) {
            val firstMatches = numbered.withIndex().filter { it.value.second == first }
            val lastMatches = numbered.withIndex().filter { it.value.second == last }
            require(firstMatches.size == 1 && lastMatches.size == 1) {
                "Couldn't uniquely find story chapters $first and $last in the audiobook's embedded chapter titles."
            }
            val start = firstMatches.single().index
            val end = lastMatches.single().index
            require(end >= start) { "The selected audiobook chapters are not in story order." }
            val selected = numbered.subList(start, end + 1)
            require(selected.all { it.second != null } &&
                selected.map { it.second!! } == (first..last).toList()) {
                "The embedded audiobook chapter numbers between $first and $last are incomplete or out of order."
            }
            return selected.map { it.first }
        }
        require(last <= chapters.size) {
            "The audiobook has ${chapters.size} embedded chapters; the selected range is $first–$last."
        }
        return chapters.subList(first - 1, last)
    }
}

object TranscriptionPlan {
    const val CHUNK_MS = 30_000L
    suspend fun inputs(database: ReadAlongDatabase, bookId: String): List<TranscriptionInput> {
        val book = requireNotNull(database.bookDao().findBook(bookId))
        if (book.isDemo) return DemoTranscript.segments(bookId).groupBy { it.chapterId }.values.map { segments ->
            TranscriptionInput(bookId, segments.first().chapterId, null, segments.first().startMs, segments.last().endMs, true)
        }
        val files = database.mediaDao().audioFiles(bookId)
        check(files.isNotEmpty()) { "No audio is available for this book. Restore its file access." }
        val chapters = database.mediaDao().chapters(bookId)
        val range = database.bookDao().metadata("epub_audio_chapter_range:$bookId")
        return buildAudioInputs(bookId, files, chapters, range)
    }

    /** Builds only the selected embedded audiobook chapters when a range is configured. */
    internal fun buildAudioInputs(
        bookId: String,
        files: List<AudioFileEntity>,
        chapters: List<AudioChapterEntity>,
        rangeSetting: String?,
    ): List<TranscriptionInput> {
        check(files.isNotEmpty()) { "No audio is available for this book. Restore its file access." }
        val durations = files.associate { file ->
            file.id to requireNotNull(file.durationMs) {
                "ReadAlong couldn't read this book's length. Play it for a moment, then try again."
            }.also { check(it > 0) }
        }
        val offsets = HashMap<String, Long>()
        var bookOffset = 0L
        files.forEach { file -> offsets[file.id] = bookOffset; bookOffset += durations.getValue(file.id) }

        if (!rangeSetting.isNullOrBlank()) {
            val parts = rangeSetting.split(':')
            require(parts.size == 2) { "Invalid audiobook chapter range." }
            val first = requireNotNull(parts[0].toIntOrNull()) { "Invalid audiobook chapter range." }
            val last = requireNotNull(parts[1].toIntOrNull()) { "Invalid audiobook chapter range." }
            val selected = AudioChapterRange.resolve(chapters, first, last)
            val byFile = chapters.groupBy { it.fileId }
            val inputs = ArrayList<TranscriptionInput>()
            for (chapter in selected) {
                val duration = durations[chapter.fileId]
                    ?: error("Audiobook chapter ${chapter.ordinal + 1} refers to a missing audio file.")
                val start = chapter.startMs
                val nextStart = byFile[chapter.fileId].orEmpty()
                    .firstOrNull { it.startMs > start }?.startMs
                val end = minOf(chapter.endMs ?: nextStart ?: duration, duration)
                require(start >= 0 && start < duration && end > start) {
                    "Audiobook chapter ${chapter.ordinal + 1} has invalid timestamps."
                }
                var position = start
                while (position < end) {
                    val chunkEnd = minOf(position + CHUNK_MS, end)
                    inputs += TranscriptionInput(
                        bookId, chapter.id, files.first { it.id == chapter.fileId }.uri,
                        offsets.getValue(chapter.fileId) + position,
                        offsets.getValue(chapter.fileId) + chunkEnd, false, position
                    )
                    position = chunkEnd
                }
            }
            return inputs.sortedBy { it.startMs }.also { result ->
                require(result.zipWithNext().all { (a, b) -> a.endMs <= b.startMs }) {
                    "Selected audiobook chapters have overlapping timestamps; refusing an ambiguous transcription plan."
                }
            }
        }

        val inputs = mutableListOf<TranscriptionInput>()
        for (file in files) {
            val duration = durations.getValue(file.id)
            val fileChapters = chapters.filter { it.fileId == file.id }.sortedBy { it.startMs }
            var position = 0L
            while (position < duration) {
                val chapter = fileChapters.lastOrNull { it.startMs <= position }
                val nextChapter = fileChapters.firstOrNull { it.startMs > position }?.startMs ?: duration
                val end = minOf(position + CHUNK_MS, duration, nextChapter)
                require(end > position) { "Audiobook chapter timestamps do not advance." }
                inputs += TranscriptionInput(bookId, chapter?.id ?: file.id, file.uri,
                    offsets.getValue(file.id) + position, offsets.getValue(file.id) + end, false, position)
                position = end
            }
        }
        return inputs
    }

    suspend fun fingerprint(database: ReadAlongDatabase, bookId: String): String {
        val identity = org.json.JSONArray().apply {
            database.mediaDao().audioFiles(bookId).forEach { put(org.json.JSONArray(listOf(it.id, it.uri, it.ordinal, it.durationMs))) }
            database.mediaDao().chapters(bookId).forEach { put(org.json.JSONArray(listOf(it.id, it.fileId, it.ordinal, it.startMs, it.endMs))) }
            put(database.bookDao().metadata("epub_audio_chapter_range:$bookId") ?: "")
        }.toString()
        return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    /**
     * The player measured [fileId]'s real length. A finished ReadAlong stays finished when the change can't move
     * any text: it is within [LENGTH_TOLERANCE_MS], or it is the book's last file. Without this, playing a book once
     * made its ReadAlong look out of date, so the ReadAlong file beside it was imported again on every scan.
     */
    suspend fun correctDuration(database: ReadAlongDatabase, bookId: String, fileId: String, durationMs: Long) = database.withTransaction {
        val files = database.mediaDao().audioFiles(bookId)
        val file = files.firstOrNull { it.id == fileId } ?: return@withTransaction
        if (file.durationMs == durationMs) return@withTransaction
        val job = database.processingDao().find(bookId)
        val wasCurrent = job?.state == "READY" && job.sourceFingerprint == fingerprint(database, bookId)
        database.mediaDao().duration(fileId, durationMs)
        val harmless = file.durationMs?.let { kotlin.math.abs(it - durationMs) <= LENGTH_TOLERANCE_MS } == true || files.last().id == fileId
        if (wasCurrent && harmless) database.processingDao().put(requireNotNull(job).copy(sourceFingerprint = fingerprint(database, bookId)))
    }
    /** What finished work survives a change in file lengths. [discardFromMs] is where saved text must be redone from. */
    data class Carry(val completedUnits: Int, val discardFromMs: Long?)
    /** Shifts up to this much in total leave later files' text where it is; it's under a word's length. */
    const val LENGTH_TOLERANCE_MS = 500L

    /**
     * The player corrects a file's length once it plays it, which changes [fingerprint] while the
     * audio stays the same. When only lengths changed, keep the work that is still in the same place:
     * everything before the first changed file, plus that file up to its shorter length. Text after it
     * is redone unless the total shift is within [LENGTH_TOLERANCE_MS]. Returns null when files, their
     * order or chapters changed, which needs a new plan from the start.
     */
    fun carryOver(old: List<TranscriptionInput>, completedUnits: Int, new: List<TranscriptionInput>): Carry? {
        fun files(units: List<TranscriptionInput>) = units.groupBy { it.audioUri }.toList()
        val oldFiles = files(old); val newFiles = files(new)
        if (oldFiles.map { it.first } != newFiles.map { it.first } || oldFiles.any { it.first == null }) return null
        var keepUntil = Long.MAX_VALUE
        var shift = 0L
        for ((index, file) in oldFiles.withIndex()) {
            val before = file.second; val after = newFiles[index].second
            fun relative(units: List<TranscriptionInput>, below: Long) = units.map { Triple(it.chapterId, it.fileStartMs, it.fileStartMs + it.endMs - it.startMs) }.filter { it.third < below }
            val oldLength = before.last().let { it.fileStartMs + it.endMs - it.startMs }
            val newLength = after.last().let { it.fileStartMs + it.endMs - it.startMs }
            val common = minOf(oldLength, newLength)
            if (relative(before, common) != relative(after, common)) return null
            if (oldLength != newLength && keepUntil == Long.MAX_VALUE) keepUntil = before.first().let { it.startMs - it.fileStartMs } + common
            shift += kotlin.math.abs(newLength - oldLength)
        }
        if (shift <= LENGTH_TOLERANCE_MS) keepUntil = Long.MAX_VALUE
        val done = old.getOrNull(completedUnits.coerceAtMost(old.size) - 1)?.endMs ?: 0L
        val keep = minOf(done, keepUntil)
        val carried = new.count { it.endMs <= keep }
        return Carry(carried, if (done > keepUntil) new.getOrNull(carried)?.startMs ?: keepUntil else null)
    }

    /** [job] moved onto a new plan after only file lengths changed (see [carryOver]); call inside a transaction. */
    suspend fun rebase(database: ReadAlongDatabase, job: ProcessingJobEntity): ProcessingJobEntity? {
        val plan = job.planJson ?: return null
        val inputs = inputs(database, job.bookId)
        val carry = carryOver(decode(plan), job.completedUnits, inputs) ?: return null
        carry.discardFromMs?.let { from ->
            database.readingDao().deleteRange(job.bookId, from, Long.MAX_VALUE)
            database.readingDao().findVersion(job.bookId)?.let { database.readingDao().putVersion(it.copy(transcriptRevision = it.transcriptRevision + 1)) }
        }
        // An earlier "audio changed" stopped EPUB matching; the text it matches against is kept, so match again.
        if (carry.discardFromMs != null || database.importedEpubDao().find(job.bookId)?.state == "AUDIO_CHANGED")
            database.importedEpubDao().resetTranscriptMapping(job.bookId)
        android.util.Log.i("ReadAlong", "Audio lengths changed; kept ${carry.completedUnits} of ${job.completedUnits} chunks.")
        return job.copy(planJson = encode(inputs), sourceFingerprint = fingerprint(database, job.bookId),
            completedUnits = carry.completedUnits, totalUnits = inputs.size)
    }
    /**
     * Compact v2 plan. The v1 form repeated the book ID and full content URI in every 30-second
     * unit (about 2.5 MB for a 55-hour book), and the row is rewritten on every status update
     * and reread by every observer. v2 stores each string once and the units as a flat number
     * array (about a tenth of the size). [decode] still reads v1 so saved checkpoints resume.
     */
    fun encode(inputs: List<TranscriptionInput>): String {
        val books = LinkedHashMap<String, Int>(); val chapters = LinkedHashMap<String, Int>(); val uris = LinkedHashMap<String, Int>()
        val units = org.json.JSONArray()
        inputs.forEach { input ->
            units.put(books.getOrPut(input.bookId) { books.size })
            units.put(chapters.getOrPut(input.chapterId) { chapters.size })
            units.put(input.audioUri?.let { uris.getOrPut(it) { uris.size } } ?: -1)
            units.put(input.startMs); units.put(input.endMs); units.put(if (input.isDemo) 1 else 0); units.put(input.fileStartMs)
        }
        return org.json.JSONObject().put("v", 2).put("books", org.json.JSONArray(books.keys.toList()))
            .put("chapters", org.json.JSONArray(chapters.keys.toList())).put("uris", org.json.JSONArray(uris.keys.toList()))
            .put("units", units).toString()
    }
    fun decode(json: String): List<TranscriptionInput> {
        if (json.trimStart().startsWith("{")) {
            val root = org.json.JSONObject(json)
            require(root.optInt("v") == 2) { "Unsupported transcription plan." }
            fun strings(name: String) = root.getJSONArray(name).let { a -> List(a.length()) { a.getString(it) } }
            val books = strings("books"); val chapters = strings("chapters"); val uris = strings("uris")
            val units = root.getJSONArray("units")
            require(units.length() % 7 == 0) { "Damaged transcription plan." }
            return List(units.length() / 7) { i -> val o = i * 7
                TranscriptionInput(books[units.getInt(o)], chapters[units.getInt(o + 1)], units.getInt(o + 2).let { if (it < 0) null else uris[it] },
                    units.getLong(o + 3), units.getLong(o + 4), units.getInt(o + 5) == 1, units.getLong(o + 6))
            }
        }
        return org.json.JSONArray(json).let { array ->
            (0 until array.length()).map { i -> val v = array.getJSONObject(i)
                TranscriptionInput(v.getString("book"), v.getString("chapter"), if (v.has("uri") && !v.isNull("uri")) v.getString("uri") else null,
                    v.getLong("start"), v.getLong("end"), v.getBoolean("demo"), v.getLong("fileStart")) }
        }
    }
}
