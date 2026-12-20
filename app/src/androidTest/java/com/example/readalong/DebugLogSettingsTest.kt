package com.example.readalong

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import com.example.readalong.data.diagnostics.DebugLog
import com.example.readalong.ui.about.SettingsScreen
import com.example.readalong.ui.theme.ReadAlongTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DebugLogSettingsTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<ReadAlongApplication>()

    @Test fun settingsExposeCopyableRedactedDebugLog() {
        val crashFile = File(app.filesDir, "last-crash.txt")
        val backgroundFile = File(app.filesDir, "background-errors.txt")
        try {
            DebugLog.record(app, "test", "api_key=AIza123456789012345678901234567890 authorization: Bearer ghp_123456789012345678901234567890")
            crashFile.writeText("Crash marker sk-123456789012345678901234567890 /storage/emulated/0/Books/private.epub")
            backgroundFile.writeText("Background failure marker")
            val saved = DebugLog.readAll(app)
            assertTrue(saved.contains("[REDACTED]") || saved.contains("[REDACTED_CREDENTIAL]"))
            assertTrue(saved.contains("Crash marker"))
            assertTrue(saved.contains("Background failure marker"))
            assertFalse(saved.contains("AIza123456789012345678901234567890"))
            assertFalse(saved.contains("ghp_123456789012345678901234567890"))
            assertFalse(saved.contains("sk-123456789012345678901234567890"))
            assertFalse(saved.contains("/storage/emulated/0"))

            compose.setContent { ReadAlongTheme { SettingsScreen(app, {}, {}, {}) } }
            compose.onNodeWithTag("settings_debug_log").performScrollTo().performClick()
            compose.onNodeWithText("Copy all").assertIsDisplayed()
            compose.onNodeWithText("Download .txt").assertIsDisplayed()
            compose.onNodeWithText("Log contents").assertIsDisplayed()
        } finally {
            DebugLog.clear(app)
        }
        assertFalse(crashFile.exists())
        assertFalse(backgroundFile.exists())
    }

    @Test fun debugLogRemainsBoundedAfterNoisyOperations() {
        repeat(400) { index ->
            DebugLog.record(app, "stress-test", "event-$index " + "x".repeat(2_000))
        }
        assertTrue(File(app.filesDir, "debug-log.txt").length() <= 512L * 1024)
        DebugLog.clear(app)
    }
}
