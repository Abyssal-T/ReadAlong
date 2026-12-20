package com.example.readalong.data.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashDiagnosticsRedactionTest {
    @Test fun portableRedactionDoesNotTruncateProjectContent() {
        val longAnalysis = "A".repeat(30_000) + " access_token=secret-value " + "B".repeat(30_000)
        val safe = CrashDiagnostics.redactPortable(longAnalysis)
        assertTrue(safe.length > 50_000)
        assertFalse(safe.contains("secret-value"))
        assertTrue(safe.startsWith("A".repeat(30_000)))
        assertTrue(safe.endsWith("B".repeat(30_000)))
    }

    @Test fun portableRedactionRemovesCommonCredentialFormats() {
        val safe = CrashDiagnostics.redactPortable(
            "Authorization: Bearer abc123 ghp_123456789012345678901234567890 AIza123456789012345678901234"
        )
        assertFalse(safe.contains("abc123"))
        assertFalse(safe.contains("ghp_123456789012345678901234567890"))
        assertFalse(safe.contains("AIza123456789012345678901234"))
        assertTrue(safe.contains("[REDACTED]"))
    }

    @Test fun redactsUnlabelledProviderKeysAndPrivateMediaPaths() {
        val safe = CrashDiagnostics.redactPortable(
            "sk-123456789012345678901234567890 https://example.invalid/?api_key=query-secret /sdcard/Books/private.epub"
        )
        assertFalse(safe.contains("sk-123456789012345678901234567890"))
        assertFalse(safe.contains("query-secret"))
        assertFalse(safe.contains("/sdcard/Books"))
        assertTrue(safe.contains("[REDACTED_CREDENTIAL]"))
        assertTrue(safe.contains("[DEVICE_STORAGE_PATH]"))
    }

    @Test fun normalDiagnosticRedactionRemainsBounded() {
        assertEquals(24_000, CrashDiagnostics.redact("x".repeat(30_000)).length)
    }
}
