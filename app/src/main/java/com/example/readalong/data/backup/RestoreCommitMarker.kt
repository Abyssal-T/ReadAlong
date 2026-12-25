package com.example.readalong.data.backup

/**
 * Versioned marker written only after both databases and app files have been committed.
 * Recovery treats this marker as proof that the new state is authoritative.
 */
internal object RestoreCommitMarker {
    private const val PREFIX = "readalong-restore-committed-v1:"
    private val FORMAT = Regex("readalong-restore-committed-v1:\\d{13}")

    fun encode(committedAtMillis: Long): String {
        require(committedAtMillis in 1_000_000_000_000L..9_999_999_999_999L) {
            "Restore commit timestamp is outside the supported range."
        }
        return "$PREFIX$committedAtMillis"
    }

    fun isValid(contents: String): Boolean = FORMAT.matches(contents)
}
