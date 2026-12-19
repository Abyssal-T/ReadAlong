package com.example.readalong.data.backup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.readalong.ReadAlongApplication
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FullBackupRestoreManagerTest {
    @Test
    fun exportedBackupCanBeFullyValidatedAndStaged() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val output = ByteArrayOutputStream()
        val exported = FullBackupRestoreManager.export(app, output)

        assertTrue(exported.fileCount >= 2)
        assertTrue(exported.bytes > 0)
        assertTrue(output.size() > 0)

        val prepared = FullBackupRestoreManager.prepareRestore(
            app,
            ByteArrayInputStream(output.toByteArray()),
        )
        try {
            assertEquals(exported.fileCount, prepared.fileCount)
            assertEquals(exported.bytes, prepared.bytes)
            assertEquals(exported.sourceAppVersion, prepared.sourceAppVersion)
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
        }
    }
}
