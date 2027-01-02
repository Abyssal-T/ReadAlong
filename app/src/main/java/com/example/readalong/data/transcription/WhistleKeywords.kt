package com.example.readalong.data.transcription

/**
 * Small EPUB-title vocabulary for Whistle's keyword biasing.
 *
 * Only proper-looking words and short phrases from headings are used. Body text is
 * intentionally excluded: biasing thousands of ordinary words can make recognition worse.
 */
object WhistleKeywords {
    private val token = Regex("[\\p{Lu}][\\p{L}\\p{M}]{2,}(?:['’\\-][\\p{L}\\p{M}]{2,})*")
    private val generic = setOf(
        "chapter", "chapters", "part", "book", "volume", "prologue", "epilogue",
        "interlude", "afterword", "foreword", "contents", "introduction",
        "the", "and", "for", "with", "from", "into", "when", "where", "what"
    )

    fun fromHeadings(headings: Iterable<String>, limit: Int = 48): String {
        require(limit in 1..128)
        val terms = linkedSetOf<String>()
        for (raw in headings) {
            val heading = raw.replace(Regex("\\s+"), " ").trim()
            if (heading.length !in 3..100 || heading.matches(Regex("(?i)(chapter|ch|part|book)\\s+\\d+"))) continue
            val words = token.findAll(heading).map { it.value }.filterNot { it.lowercase() in generic }.toList()
            // Multi-word names are especially useful; individual names also help when a title varies.
            words.windowed(2).forEach { pair -> terms += pair.joinToString(" ") }
            words.forEach { terms += it }
            if (terms.size >= limit) break
        }
        return terms.asSequence().filter { it.length in 3..48 }.take(limit).joinToString("\\n")
    }
}
