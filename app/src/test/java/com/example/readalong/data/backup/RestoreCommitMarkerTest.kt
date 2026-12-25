package com.example.readalong.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreCommitMarkerTest {
    @Test
    fun encodeProducesVersionedThirteenDigitTimestamp() {
        assertEquals(
            "readalong-restore-committed-v1:1760000000000",
            RestoreCommitMarker.encode(1_760_000_000_000L),
        )
    }

    @Test
    fun validatorAcceptsOnlyExactCurrentFormat() {
        assertTrue(RestoreCommitMarker.isValid("readalong-restore-committed-v1:1760000000000"))
        assertFalse(RestoreCommitMarker.isValid(""))
        assertFalse(RestoreCommitMarker.isValid("1760000000000"))
        assertFalse(RestoreCommitMarker.isValid("readalong-restore-committed-v2:1760000000000"))
        assertFalse(RestoreCommitMarker.isValid("readalong-restore-committed-v1:176000000000"))
        assertFalse(RestoreCommitMarker.isValid("readalong-restore-committed-v1:17600000000000"))
        assertFalse(RestoreCommitMarker.isValid("readalong-restore-committed-v1:1760000000000\n"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun encodeRejectsTimestampOutsideSupportedRange() {
        RestoreCommitMarker.encode(0L)
    }
}
