package com.example.readalong.domain.alignment

import com.example.readalong.domain.epub.EpubBlock
import com.example.readalong.domain.model.TranscriptAnchor
import com.example.readalong.domain.model.TranscriptSegment
import com.example.readalong.domain.model.TranscriptWord
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Unique phrase anchors + a monotonic chain + bounded edit alignment. No time/percentage interpolation. */
class EpubAligner {
    private val tokenPattern = Regex("[\\p{L}\\p{N}]+(?:['’][\\p{L}\\p{N}]+)*")
    private val combiningMarks = Regex("[\\p{M}'’]")
    private val numbers = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty")
    fun align(blocks: List<EpubBlock>, segments: List<TranscriptSegment>, checkpoint: () -> Unit = {}): AlignmentResult {
        val original = alignPass(blocks, segments, checkpoint)
        // Recovery is additive and bounded to the opening before the first accepted
        // passage. Repeated epigraphs later in a book cannot hide its opening here.
        val first = original.blocks.flatMap { b -> b.anchors.map { b.block.ordinal to it } }
            .minByOrNull { it.second.startMs } ?: return original
        if (first.second.startMs > 300_000) return original
        val boundary = blocks.indexOfFirst { it.ordinal == first.first }
        val speechBoundary = segments.indexOfFirst { it.id == first.second.id }
        if (boundary < 0 || speechBoundary < 0) return original
        val recovered = alignPass(blocks.take(boundary + 1), segments.take(speechBoundary + 1), checkpoint, recoverOpening = true)
        var additions = 0
        val merged = original.blocks.mapIndexed { index, block ->
            val recoveredBlock = recovered.blocks.getOrNull(index)
            val extra = recoveredBlock?.anchors.orEmpty().filter { candidate ->
                !block.block.kind.startsWith("H") && !block.block.text.trim().startsWith("[") &&
                    candidate.startMs <= first.second.startMs &&
                    (index < boundary || candidate.end <= first.second.start) &&
                    block.anchors.none { it.start < candidate.end && candidate.start < it.end }
            }
            val extraWords = recoveredBlock?.words.orEmpty().filter { candidate ->
                candidate.startMs <= first.second.startMs &&
                    (index < boundary || candidate.end <= first.second.start) &&
                    block.words.none { it.start < candidate.end && candidate.start < it.end }
            }
            additions += extra.size + extraWords.size
            if (extra.isEmpty() && extraWords.isEmpty()) block else block.copy(
                anchors = (block.anchors + extra).sortedBy { it.startMs },
                words = (block.words + extraWords).sortedBy { it.startMs },
                confidence = maxOf(block.confidence, recoveredBlock?.confidence ?: 0f),
            )
        }
        return if (additions == 0) original else original.copy(blocks = merged)
    }

    private fun alignPass(blocks: List<EpubBlock>, segments: List<TranscriptSegment>, checkpoint: () -> Unit,
        recoverOpening: Boolean = false): AlignmentResult {
        // Whole books run in the app process: share one String per distinct word across both sides.
        val words = HashMap<String, String>()
        val book = tokens(blocks.map { it.text }, words, checkpoint)
        val speech = tokens(segments.map { it.text }, words, checkpoint)
        val mapped = IntArray(speech.size) { -1 }; val scores = FloatArray(speech.size)
        val anchored = BooleanArray(speech.size)
        val width = 4
        fun gap(s0: Int, s1: Int, b0: Int, b1: Int) {
            checkpoint()
            val n = s1 - s0; val m = b1 - b0
            if (n <= 0 || m <= 0 || n > 512 || m > 512 || max(n, m) > min(n, m) * 3 + 16) return
            val stride = m + 1
            val costs = IntArray((n + 1) * stride)
            for (i in 1..n) costs[i * stride] = i * 2
            for (j in 1..m) costs[j] = j * 2
            for (i in 1..n) {
                checkpoint()
                for (j in 1..m) {
                    val similarity = similarity(speech[s0 + i - 1].value, book[b0 + j - 1].value)
                    costs[i * stride + j] = minOf(costs[(i - 1) * stride + j] + 2, costs[i * stride + j - 1] + 2,
                        costs[(i - 1) * stride + j - 1] + if (similarity == 1f) 0 else if (similarity > 0) 1 else 3)
                }
            }
            var i = n; var j = m
            while (i > 0 && j > 0) {
                val score = similarity(speech[s0 + i - 1].value, book[b0 + j - 1].value)
                val diagonal = costs[(i - 1) * stride + j - 1] + if (score == 1f) 0 else if (score > 0) 1 else 3
                when {
                    costs[i * stride + j] == diagonal -> {
                        if (score > 0) { mapped[s0 + i - 1] = b0 + j - 1; scores[s0 + i - 1] = score }; i--; j--
                    }
                    costs[i * stride + j] == costs[(i - 1) * stride + j] + 2 -> i--
                    else -> j--
                }
            }
        }

        // The common case for an audiobook made from this exact EPUB: find the complete
        // normalized EPUB token run in the transcript with KMP. This is linear-time and
        // avoids building two large phrase hash tables and a monotonic-chain buffer.
        val exactStart = exactSubsequence(book, speech, checkpoint)
        if (exactStart >= 0) {
            for (index in book.indices) {
                if (index % 2048 == 0) checkpoint()
                val speechIndex = exactStart + index
                mapped[speechIndex] = index
                scores[speechIndex] = 1f
                anchored[speechIndex] = true
            }
        } else {
            // Approximate path for narration differences, ASR errors, or abridged editions.
            val pairs = run {
                val bookPhrases = phrases(book, width, checkpoint)
                val speechPhrases = phrases(speech, width, checkpoint)
                val found = LongArray(max(0, speech.size - width + 1)); var count = 0
                speechPhrases.forEach { hash, speechAt ->
                    val bookAt = bookPhrases[hash]
                    if (!(speechAt < 0 || bookAt < 0 ||
                            (0 until width).any { speech[speechAt + it].value != book[bookAt + it].value })) {
                        found[count++] = (speechAt.toLong() shl 32) or bookAt.toLong()
                    }
                }
                found.copyOf(count).also { it.sort() }
            }
            val chain = monotonic(pairs)
            val anchors = mutableListOf<Pair<Int, Int>>()
            chain.forEach { packed ->
                val pair = Pair((packed ushr 32).toInt(), packed.toInt())
                if (anchors.isEmpty() || (pair.first >= anchors.last().first + width &&
                        pair.second >= anchors.last().second + width)) anchors += pair
            }
            if (anchors.isEmpty()) {
                if (speech.size <= 256 && book.size <= 256 && abs(speech.size - book.size) <= 2) {
                    gap(0, speech.size, 0, book.size)
                }
            } else {
                val first = anchors.first()
                gap(max(0, first.first - 128), first.first, max(0, first.second - 128), first.second)
                anchors.forEachIndexed { index, (speechAt, bookAt) ->
                    checkpoint()
                    for (k in 0 until width) {
                        mapped[speechAt + k] = bookAt + k
                        scores[speechAt + k] = 1f
                        anchored[speechAt + k] = true
                    }
                    if (index + 1 < anchors.size) {
                        gap(speechAt + width, anchors[index + 1].first, bookAt + width, anchors[index + 1].second)
                    }
                }
                val last = anchors.last()
                gap(last.first + width, min(speech.size, last.first + width + 128),
                    last.second + width, min(book.size, last.second + width + 128))
            }
        }
        val timedWordsBySegment = segments.map { segment ->
            var cursor = 0
            segment.words.mapNotNull { timedWord ->
                val needle = timedWord.word.trim()
                if (needle.isEmpty()) null else {
                    val start = segment.text.indexOf(needle, cursor, ignoreCase = true)
                    if (start < 0) null else {
                        cursor = start + needle.length
                        TimedWordRange(start, cursor, timedWord)
                    }
                }
            }
        }
        val bySegment = speech.indices.groupBy { speech[it].owner }
        val output = mutableMapOf<Int, MutableList<TranscriptAnchor>>()
        val wordOutput = mutableMapOf<Int, MutableList<AlignedWord>>()
        val confidence = mutableMapOf<Int, MutableList<Float>>()
        var matchedSegments = 0; var matchedTokens = 0
        bySegment.forEach { (segmentIndex, tokenIndexes) ->
            checkpoint()
            var accepted = tokenIndexes.filter { mapped[it] >= 0 }
            if (accepted.isEmpty()) return@forEach
            val exact = accepted.count { scores[it] == 1f }
            var score = accepted.sumOf { scores[it].toDouble() } / tokenIndexes.size
            var trimmed = false
            // A short sentence between nearby unique phrase anchors has reliable local
            // context even when the recognizer misspells one of its words.
            val context = (max(0, tokenIndexes.first() - width)..min(anchored.lastIndex, tokenIndexes.last() + width)).any { anchored[it] }
            if (accepted.size.toFloat() / tokenIndexes.size < .8f || score < .82 || exact.toFloat() / tokenIndexes.size < .65f ||
                (exact < 4 && !(context && exact >= min(3, tokenIndexes.size)))) {
                // A spoken chapter heading may be joined to a correctly recognized sentence.
                // Salvage only a long verbatim run containing a unique phrase anchor. Keep
                // its source character range: the preceding heading is never its timestamp.
                val runs = mutableListOf<MutableList<Int>>()
                accepted.filter { scores[it] == 1f }.forEach { at ->
                    val previous = runs.lastOrNull()?.lastOrNull()
                    if (previous == null || at != previous + 1 || mapped[at] != mapped[previous] + 1) runs += mutableListOf(at)
                    else runs.last().add(at)
                }
                accepted = runs.filter { (it.size >= 12 && it.any { at -> anchored[at] }) || (recoverOpening && it.size >= 4 && context) }.maxByOrNull { it.size } ?: return@forEach
                score = 1.0
                trimmed = true
            }
            val first = mapped[accepted.first()]; val last = mapped[accepted.last()]
            if (last - first > max(32, tokenIndexes.size * 2 + 8) || blocks[book[first].owner].spine != blocks[book[last].owner].spine) return@forEach
            val segment = segments[segmentIndex]
            if (segment.startMs < 0 || segment.endMs <= segment.startMs) return@forEach
            matchedSegments++; matchedTokens += accepted.size
            accepted.groupBy { book[mapped[it]].owner }.forEach { (block, words) ->
                var start = book[mapped[words.first()]].start
                var sourceStart = speech[words.first()].start
                val end = book[mapped[words.last()]].end
                // Restore a short misrecognized opening (e.g. "Lord Tresting" -> "Trusting")
                // only when the rest of this recognized sentence already has a strong match.
                // Lowercase chunk continuations are deliberately left partial.
                val sentence = com.example.readalong.domain.reading.sentenceRanges(blocks[block].text)
                    .firstOrNull { start in it }
                val sourceOpening = com.example.readalong.domain.reading.sentenceRanges(segment.text).firstOrNull()
                if (!trimmed && sentence != null && words.first() == accepted.first() && sourceOpening != null && sourceStart in sourceOpening &&
                    words.first() - tokenIndexes.first() in 0..2 &&
                    segment.text.firstOrNull(Char::isLetter)?.isUpperCase() == true) {
                    val prefix = tokenPattern.findAll(blocks[block].text.substring(sentence.first, start)).toList()
                    if (prefix.size in 1..3) {
                        start = sentence.first + prefix.first().range.first
                        sourceStart = 0
                    }
                }
                output.getOrPut(block) { mutableListOf() } += TranscriptAnchor(segment.id, segment.startMs, segment.endMs, start, end,
                    sourceStart, speech[words.last()].end)
                words.forEach wordLoop@ { speechIndex ->
                    val speechToken = speech[speechIndex]
                    val timed = timedWordsBySegment[segmentIndex].firstOrNull {
                        it.start <= speechToken.start && it.end >= speechToken.end
                    }?.word ?: return@wordLoop
                    if (timed.endMs <= timed.startMs) return@wordLoop
                    val bookToken = book[mapped[speechIndex]]
                    val targetText = blocks[bookToken.owner].text
                    val alignedText = targetText.substring(bookToken.start, bookToken.end)
                    val wordConfidence = minOf(scores[speechIndex], timed.confidence ?: scores[speechIndex])
                    wordOutput.getOrPut(bookToken.owner) { mutableListOf() } += AlignedWord(
                        word = alignedText,
                        startMs = timed.startMs,
                        endMs = timed.endMs,
                        start = bookToken.start,
                        end = bookToken.end,
                        confidence = wordConfidence,
                    )
                }
                confidence.getOrPut(block) { mutableListOf() } += score.toFloat()
            }
        }
        return AlignmentResult(blocks.mapIndexed { index, block -> AlignedBlock(
            block,
            output[index].orEmpty().sortedBy { it.startMs },
            confidence[index]?.average()?.toFloat() ?: 0f,
            wordOutput[index].orEmpty().distinctBy { it.start to it.end }.sortedBy { it.startMs },
        ) },
            matchedSegments, segments.size, matchedTokens, speech.size, exactStart >= 0)
    }

    private data class Token(val value: String, val owner: Int, val start: Int, val end: Int)
    private data class TimedWordRange(val start: Int, val end: Int, val word: TranscriptWord)
    private fun tokens(texts: List<String>, words: HashMap<String, String>, checkpoint: () -> Unit): List<Token> {
        val result = ArrayList<Token>()
        texts.forEachIndexed { owner, text ->
            checkpoint()
            tokenPattern.findAll(text).forEach { match ->
                require(result.size < 600_000) { "This EPUB is too long to match to the audio. Your ReadAlong made from the audio still works." }
                val value = Normalizer.normalize(match.value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
                    .replace(combiningMarks, "")
                val number = value.toIntOrNull()
                val normalized = if (number != null && number in 0..20) numbers[number] else value
                result += Token(words.getOrPut(normalized) { normalized }, owner, match.range.first, match.range.last + 1)
            }
        }
        return result
    }
    /** Returns the only exact occurrence of the EPUB token sequence in the transcript, or -1. */
    private fun exactSubsequence(book: List<Token>, speech: List<Token>, checkpoint: () -> Unit): Int {
        if (book.isEmpty() || speech.size < book.size) return -1
        val prefix = IntArray(book.size)
        var matched = 0
        for (index in 1 until book.size) {
            while (matched > 0 && book[index].value != book[matched].value) matched = prefix[matched - 1]
            if (book[index].value == book[matched].value) matched++
            prefix[index] = matched
            if (index % 4096 == 0) checkpoint()
        }
        var found = -1
        matched = 0
        for (index in speech.indices) {
            while (matched > 0 && speech[index].value != book[matched].value) matched = prefix[matched - 1]
            if (speech[index].value == book[matched].value) matched++
            if (matched == book.size) {
                val start = index - book.size + 1
                if (found >= 0) return -1 // repeated complete passages are not safe to choose arbitrarily
                found = start
                matched = prefix[matched - 1]
            }
            if (index % 4096 == 0) checkpoint()
        }
        return found
    }

    private fun phrases(tokens: List<Token>, width: Int, checkpoint: () -> Unit): PhraseIndex {
        val result = PhraseIndex(tokens.size - width + 1)
        for (i in 0..tokens.size - width) {
            if (i % 1000 == 0) checkpoint()
            var hash = 1125899906842597L
            for (j in 0 until width) { tokens[i + j].value.forEach { hash = hash * 31 + it.code }; hash = hash * 31 + 0 }
            result.add(hash, i)
        }
        return result
    }

    /**
     * Open-addressing Long -> Int map with the same semantics as the former HashMap<Long, Int>:
     * a repeated phrase becomes -1. Primitive arrays avoid boxing an entry per word of a whole book.
     */
    private class PhraseIndex(expected: Int) {
        private val mask: Int
        private val keys: LongArray
        private val values: IntArray
        init {
            var capacity = 16
            while (capacity < expected.toLong() * 3 / 2) capacity = capacity shl 1
            mask = capacity - 1
            keys = LongArray(capacity)
            values = IntArray(capacity) { EMPTY }
        }
        private fun slot(key: Long): Int {
            val mixed = key * -7046029254386353131L
            var at = (mixed xor (mixed ushr 32)).toInt() and mask
            while (values[at] != EMPTY && keys[at] != key) at = (at + 1) and mask
            return at
        }
        fun add(key: Long, index: Int) {
            val at = slot(key)
            if (values[at] == EMPTY) { keys[at] = key; values[at] = index } else values[at] = -1
        }
        /** The phrase's unique position, or -1 when it is absent or repeated. */
        operator fun get(key: Long): Int = values[slot(key)].let { if (it == EMPTY) -1 else it }
        fun forEach(action: (Long, Int) -> Unit) { for (at in values.indices) if (values[at] != EMPTY) action(keys[at], values[at]) }
        private companion object { const val EMPTY = Int.MIN_VALUE }
    }
    /** Longest chain increasing in both positions, over packed (speech shl 32 | book) pairs. */
    private fun monotonic(pairs: LongArray): LongArray {
        if (pairs.isEmpty()) return LongArray(0)
        val tails = IntArray(pairs.size); val parents = IntArray(pairs.size) { -1 }; var length = 0
        pairs.indices.forEach { i ->
            var lo = 0; var hi = length
            while (lo < hi) { val mid = (lo + hi) / 2; if (pairs[tails[mid]].toInt() < pairs[i].toInt()) lo = mid + 1 else hi = mid }
            if (lo > 0) parents[i] = tails[lo - 1]
            tails[lo] = i; if (lo == length) length++
        }
        val chain = LongArray(length); var at = tails[length - 1]; var k = length - 1
        while (at >= 0) { chain[k--] = pairs[at]; at = parents[at] }
        return chain
    }
    private fun similarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (max(a.length, b.length) > 64) return 0f
        // Limit phonetic spelling recovery to bounded local gaps after unique phrases.
        // At least three consonants and a narrow length difference prevent weak matches.
        fun consonants(word: String): String = buildString {
            word.filter { it !in "aeiouy" }.forEach { c -> if (lastOrNull() != c) append(c) }
        }
        if (min(a.length, b.length) >= 5 && abs(a.length - b.length) <= 3 &&
            a.all { it in 'a'..'z' } && b.all { it in 'a'..'z' }) {
            val key = consonants(a)
            if (key.length >= 3 && key == consonants(b)) return .72f
        }
        val limit = if (min(a.length, b.length) >= 7) 2 else 1
        if (min(a.length, b.length) < 4 || abs(a.length - b.length) > limit) return 0f
        var previous = IntArray(b.length + 1) { it }; var current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + if (a[i] == b[j]) 0 else 1)
            if (current.minOrNull()!! > limit) return 0f
            val swap = previous; previous = current; current = swap
        }
        return if (previous[b.length] <= limit) .72f else 0f
    }
}

data class AlignedWord(
    val word: String,
    val startMs: Long,
    val endMs: Long,
    val start: Int,
    val end: Int,
    val confidence: Float,
)
data class AlignedBlock(
    val block: EpubBlock,
    val anchors: List<TranscriptAnchor>,
    val confidence: Float,
    val words: List<AlignedWord> = emptyList(),
)
data class AlignmentResult(val blocks: List<AlignedBlock>, val matchedSegments: Int, val totalSegments: Int, val matchedTokens: Int, val totalTokens: Int,
    val exactTextMatch: Boolean = false) {
    val coverage: Float get() = if (totalTokens == 0) 0f else matchedTokens.toFloat() / totalTokens
    val useful: Boolean get() = coverage >= .35f && (matchedSegments >= 2 || matchedTokens >= 12)
}
