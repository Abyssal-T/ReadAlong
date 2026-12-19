package com.example.readalong.data.backup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.readalong.ReadAlongApplication
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FullBackupRestoreManagerTest {
    @Test
    fun corruptedArchivePayloadIsRejectedBeforeRestore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val output = ByteArrayOutputStream()
        FullBackupRestoreManager.export(app, output)
        val corrupted = ByteArrayOutputStream()
        var changed = false
        ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { input ->
            ZipOutputStream(corrupted).use { zip ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val bytes = input.readBytes()
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (!changed && entry.name != "backup.json" && bytes.isNotEmpty()) {
                        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
                        changed = true
                    }
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }
        assertTrue(changed)
        try {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    FullBackupRestoreManager.prepareRestore(app, ByteArrayInputStream(corrupted.toByteArray()))
                }
            }
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
        }
    }

    @Test
    fun committedRestoreMarkerFinishesCleanupAfterProcessDeath() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val output = ByteArrayOutputStream()
        FullBackupRestoreManager.export(app, output)
        FullBackupRestoreManager.prepareRestore(app, ByteArrayInputStream(output.toByteArray()))
        FullBackupRestoreManager.scheduleRestore(app)

        // Simulate process death after the restored files were committed but before cleanup.
        java.io.File(app.noBackupFilesDir, "full-restore-committed").writeText("committed")
        val outcome = FullBackupRestoreManager.restorePending(app)

        assertTrue(outcome?.restored == true)
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore.pending").exists())
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore-staged").exists())
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore-rollback").exists())
    }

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
