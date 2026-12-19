package com.example.readalong

import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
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
        try {
            DebugLog.record(app, "test", "api_key=AIza123456789012345678901234567890 authorization: Bearer ghp_123456789012345678901234567890")
            val saved = DebugLog.read(app)
            assertTrue(saved.contains("[REDACTED]") || saved.contains("[REDACTED_CREDENTIAL]"))
            assertFalse(saved.contains("AIza123456789012345678901234567890"))
            assertFalse(saved.contains("ghp_123456789012345678901234567890"))

            compose.setContent { ReadAlongTheme { SettingsScreen(app, {}, {}, {}) } }
            compose.onNodeWithTag("settings_debug_log").performScrollTo().performClick()
            compose.onNodeWithText("Copy all").assertExists()
            compose.onNodeWithText("Download .txt").assertExists()
            compose.onNode(hasSetTextAction(), useUnmergedTree = true).assertExists()
        } finally {
            DebugLog.clear(app)
        }
    }
}
