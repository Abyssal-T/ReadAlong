package com.example.readalong.data.backup

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.database.sqlite.SQLiteDatabase
import com.example.readalong.ReadAlongApplication
import java.util.UUID
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream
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
        java.io.File(app.noBackupFilesDir, "full-restore-committed").writeText("readalong-restore-committed-v1:1797724800000")
        val outcome = FullBackupRestoreManager.restorePending(app)

        assertTrue(outcome?.restored == true)
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore.pending").exists())
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore-staged").exists())
        assertTrue(!java.io.File(app.noBackupFilesDir, "full-restore-rollback").exists())
    }


    @Test
    fun legacyShizukuTarBackupRestoresFilesButExcludesDeviceSecretsAndModels() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val zipBytes = ByteArrayOutputStream().also { FullBackupRestoreManager.export(app, it) }.toByteArray()
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name.startsWith("databases/") || entry.name.startsWith("files/")) {
                    entries += entry.name to input.readBytes()
                }
            }
        }
        assertTrue(entries.any { it.first == "databases/readalong.db" })
        assertTrue(entries.any { it.first == "databases/audiobook-generator.db" })

        // Force a committed Room write to remain in the WAL, then archive the main DB and sidecars
        // exactly as the legacy extractor did when it copied the stopped app's databases/ folder.
        val walProjectId = "legacy-wal-${UUID.randomUUID()}"
        val generatorDb = app.generatorDatabase.openHelper.writableDatabase
        generatorDb.execSQL("PRAGMA journal_mode=WAL")
        generatorDb.execSQL("PRAGMA wal_autocheckpoint=0")
        app.generatorRepository.createProject(
            walProjectId,
            "WAL restore test",
            "w".repeat(64),
            "/private/legacy-wal.epub",
        )
        val generatorDbFile = app.getDatabasePath("audiobook-generator.db")
        val walFile = File(generatorDbFile.absolutePath + "-wal")
        assertTrue("Test must create a non-empty SQLite WAL", walFile.isFile && walFile.length() > 0)
        entries.removeAll { it.first == "databases/audiobook-generator.db" }
        entries += "databases/audiobook-generator.db" to generatorDbFile.readBytes()
        entries += "databases/audiobook-generator.db-wal" to walFile.readBytes()
        val shmFile = File(generatorDbFile.absolutePath + "-shm")
        if (shmFile.isFile) entries += "databases/audiobook-generator.db-shm" to shmFile.readBytes()
        entries += "databases/androidx.work.workdb" to byteArrayOf(9, 8, 7)

        val legacyArchive = File(app.cacheDir, "legacy-backup-${System.nanoTime()}.tar.gz")
        FileOutputStream(legacyArchive).use { file ->
            GZIPOutputStream(file).use { tar ->
                writeTarEntry(tar, "databases/", byteArrayOf(), '5')
                writeTarEntry(tar, "files/", byteArrayOf(), '5')
                entries.forEach { (name, bytes) -> writeTarEntry(tar, name, bytes) }
                writeTarEntry(tar, "files/legacy-restore-check.txt", "restored".toByteArray())
                writeTarEntry(tar, "shared_prefs/generator_github_auth.xml", "<string name=\"encrypted_token\">secret</string>".toByteArray())
                writeTarEntry(tar, "files/generator-analysis-models/model.gguf", byteArrayOf(1, 2, 3))
                writeTarEntry(tar, "files/recognition/temporary.pcm", byteArrayOf(4, 5, 6))
                tar.write(ByteArray(1024))
            }
        }

        try {
            val prepared = FullBackupRestoreManager.prepareRestore(app, FileInputStream(legacyArchive))
            val staged = File(app.noBackupFilesDir, "full-restore-staged")
            assertTrue(prepared.sourceAppVersion.contains("Legacy TAR.GZ"))
            assertTrue(File(staged, "databases/readalong.db").isFile)
            assertTrue(File(staged, "databases/audiobook-generator.db").isFile)
            assertTrue(!File(staged, "databases/audiobook-generator.db-wal").exists())
            assertTrue(!File(staged, "databases/androidx.work.workdb").exists())
            val restoredGeneratorDb = SQLiteDatabase.openDatabase(
                File(staged, "databases/audiobook-generator.db").absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            try {
                restoredGeneratorDb.rawQuery(
                    "SELECT title FROM generator_projects WHERE id=?",
                    arrayOf(walProjectId),
                ).use { cursor ->
                    assertTrue("Committed WAL transaction must survive restore", cursor.moveToFirst())
                    assertEquals("WAL restore test", cursor.getString(0))
                }
            } finally {
                restoredGeneratorDb.close()
            }
            assertTrue(File(staged, "files/legacy-restore-check.txt").readText() == "restored")
            assertTrue(!File(staged, "shared_prefs").exists())
            assertTrue(!File(staged, "files/generator-analysis-models").exists())
            assertTrue(!File(staged, "files/recognition").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
            legacyArchive.delete()
        }
    }

    private fun writeTarEntry(
        output: java.io.OutputStream,
        path: String,
        bytes: ByteArray,
        type: Char = '0',
    ) {
        val header = ByteArray(512)
        fun text(value: String, offset: Int, length: Int) {
            val encoded = value.toByteArray(Charsets.US_ASCII)
            require(encoded.size <= length)
            encoded.copyInto(header, offset)
        }
        fun octal(value: Long, offset: Int, length: Int) {
            val encoded = (String.format("%0${length - 1}o", value) + "\u0000").toByteArray(Charsets.US_ASCII)
            require(encoded.size == length)
            encoded.copyInto(header, offset)
        }
        text(path, 0, 100)
        octal(420, 100, 8)
        octal(0, 108, 8)
        octal(0, 116, 8)
        octal(bytes.size.toLong(), 124, 12)
        octal(System.currentTimeMillis() / 1_000, 136, 12)
        for (index in 148..155) header[index] = 32
        header[156] = type.code.toByte()
        text("ustar\u0000", 257, 6)
        text("00", 263, 2)
        val checksum = header.sumOf { it.toInt() and 0xff }
        text(String.format("%06o\u0000 ", checksum), 148, 8)
        output.write(header)
        if (bytes.isNotEmpty()) output.write(bytes)
        val padding = (512 - (bytes.size % 512)) % 512
        if (padding > 0) output.write(ByteArray(padding))
    }

    @Test
    fun scheduledRestoreReplacesFilesFromBackupAndCleansMarkers() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val backedUpFile = File(app.filesDir, "restore-integration-$token.txt")
        val postBackupFile = File(app.filesDir, "restore-post-backup-$token.txt")
        try {
            backedUpFile.writeText("content captured by backup")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)

            backedUpFile.writeText("content changed after backup")
            postBackupFile.writeText("must disappear when backup is restored")

            // Restore runs during Application startup, before Room opens either database.
            app.database.close()
            app.generatorDatabase.close()

            FullBackupRestoreManager.prepareRestore(app, ByteArrayInputStream(output.toByteArray()))
            FullBackupRestoreManager.scheduleRestore(app)
            val outcome = FullBackupRestoreManager.restorePending(app)

            assertTrue("Restore should complete: ${outcome?.message}", outcome?.restored == true)
            assertEquals("content captured by backup", backedUpFile.readText())
            assertTrue("Files created after the backup must not survive restore", !postBackupFile.exists())
            assertTrue(!File(app.noBackupFilesDir, "full-restore.pending").exists())
            assertTrue(!File(app.noBackupFilesDir, "full-restore-staged").exists())
            assertTrue(!File(app.noBackupFilesDir, "full-restore-rollback").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
            backedUpFile.delete()
            postBackupFile.delete()
        }
    }

    @Test
    fun corruptedStagedDatabaseIsRejectedBeforeLiveFilesAreTouched() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val sentinel = File(app.filesDir, "restore-preflight-$token.txt")
        try {
            sentinel.writeText("keep existing user data")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            FullBackupRestoreManager.prepareRestore(app, ByteArrayInputStream(output.toByteArray()))

            app.database.close()
            app.generatorDatabase.close()
            val stagedDatabase = File(
                app.noBackupFilesDir,
                "full-restore-staged/databases/readalong.db",
            )
            java.io.RandomAccessFile(stagedDatabase, "rw").use { file ->
                file.seek(0)
                file.writeByte(0)
                file.fd.sync()
            }

            FullBackupRestoreManager.scheduleRestore(app)
            val outcome = FullBackupRestoreManager.restorePending(app)

            assertTrue("Corrupted staged database must be rejected", outcome != null && !outcome.restored)
            assertEquals("keep existing user data", sentinel.readText())
            assertTrue("No destructive restore phase should have started", !File(
                app.noBackupFilesDir,
                "full-restore-rollback/restore-in-progress",
            ).exists())
            assertTrue(!File(app.noBackupFilesDir, "full-restore.pending").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
            sentinel.delete()
        }
    }

    @Test
    fun interruptedRestoreRecoversRollbackThenCompletesStagedRestore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val sentinel = File(app.filesDir, "restore-interrupted-$token.txt")
        val rollback = File(app.noBackupFilesDir, "full-restore-rollback")
        try {
            sentinel.writeText("content in the backup")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            FullBackupRestoreManager.prepareRestore(app, ByteArrayInputStream(output.toByteArray()))

            sentinel.writeText("latest content before restore")
            app.database.close()
            app.generatorDatabase.close()

            // Recreate the durable rollback snapshot and in-progress marker as if the process
            // died after the first destructive restore operation had begun.
            val rollbackFiles = File(rollback, "files")
            val rollbackDatabases = File(rollback, "databases")
            assertTrue(rollbackFiles.mkdirs())
            assertTrue(rollbackDatabases.mkdirs())
            assertTrue(app.filesDir.copyRecursively(rollbackFiles, overwrite = true))
            val databaseNames = org.json.JSONArray()
            listOf("readalong.db", "audiobook-generator.db").forEach { name ->
                val database = app.getDatabasePath(name)
                listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                    val current = File(database.absolutePath + suffix)
                    if (current.isFile) {
                        assertTrue(current.copyTo(File(rollbackDatabases, current.name), overwrite = true).isFile)
                        databaseNames.put(current.name)
                    }
                }
            }
            File(rollback, "backup-state.json").writeText(
                org.json.JSONObject().put("database_files", databaseNames).toString(),
            )
            File(rollback, "restore-in-progress").writeText("restore-started")

            sentinel.writeText("partially restored data")
            FullBackupRestoreManager.scheduleRestore(app)
            val outcome = FullBackupRestoreManager.restorePending(app)

            assertTrue("Interrupted restore should recover and finish: ${outcome?.message}", outcome?.restored == true)
            assertEquals("content in the backup", sentinel.readText())
            assertTrue(!File(app.noBackupFilesDir, "full-restore.pending").exists())
            assertTrue(!rollback.exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
            sentinel.delete()
        }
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
