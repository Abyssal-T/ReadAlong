package com.example.readalong.data.backup

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.content.ContextWrapper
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
        val context = IsolatedRestoreContext(app, UUID.randomUUID().toString())
        val output = ByteArrayOutputStream()
        FullBackupRestoreManager.export(app, output)
        FullBackupRestoreManager.prepareRestore(context, ByteArrayInputStream(output.toByteArray()))
        FullBackupRestoreManager.scheduleRestore(context)

        // Simulate process death after the restored files were committed but before cleanup.
        File(context.noBackupFilesDir, "full-restore-committed").writeText("readalong-restore-committed-v1:1797724800000")
        val outcome = FullBackupRestoreManager.restorePending(context)

        assertTrue(outcome?.restored == true)
        assertTrue(!File(context.noBackupFilesDir, "full-restore.pending").exists())
        assertTrue(!File(context.noBackupFilesDir, "full-restore-staged").exists())
        assertTrue(!File(context.noBackupFilesDir, "full-restore-rollback").exists())
        context.cacheDir.deleteRecursively()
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
                writeGnuLongNameEntry(
                    tar,
                    "files/imported-epubs/very-long-book-export-directory-name-that-exceeds-the-classic-tar-name-field/fonts/manifest.json",
                    """{"fonts":["embedded-font.otf"]}""".toByteArray(),
                )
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
            assertEquals(
                """{"fonts":["embedded-font.otf"]}""",
                File(
                    staged,
                    "files/imported-epubs/very-long-book-export-directory-name-that-exceeds-the-classic-tar-name-field/fonts/manifest.json",
                ).readText(),
            )
            assertTrue(!File(staged, "shared_prefs").exists())
            assertTrue(!File(staged, "files/generator-analysis-models").exists())
            assertTrue(!File(staged, "files/recognition").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(app)
            legacyArchive.delete()
        }
    }

    private fun writeGnuLongNameEntry(
        output: java.io.OutputStream,
        path: String,
        bytes: ByteArray,
    ) {
        // GNU tar stores a long path in a type-L metadata record, followed by
        // a normal file header whose short name is ignored by the importer.
        writeTarEntry(output, "././@LongLink", path.toByteArray(Charsets.UTF_8) + byteArrayOf(0), 'L')
        writeTarEntry(output, "placeholder", bytes, '0')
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
        val context = IsolatedRestoreContext(app, token)
        val backedUpFile = File(app.filesDir, "restore-integration-$token.txt")
        val postBackupFile = File(context.filesDir, "restore-post-backup-$token.txt")
        try {
            backedUpFile.writeText("content captured by backup")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            postBackupFile.writeText("must disappear when backup is restored")

            FullBackupRestoreManager.prepareRestore(context, ByteArrayInputStream(output.toByteArray()))
            FullBackupRestoreManager.scheduleRestore(context)
            val outcome = FullBackupRestoreManager.restorePending(context)

            assertTrue("Restore should complete: ${outcome?.message}", outcome?.restored == true)
            assertEquals("content captured by backup", File(context.filesDir, backedUpFile.name).readText())
            assertTrue("Files created after the backup must not survive restore", !postBackupFile.exists())
            assertTrue(!File(context.noBackupFilesDir, "full-restore.pending").exists())
            assertTrue(!File(context.noBackupFilesDir, "full-restore-staged").exists())
            assertTrue(!File(context.noBackupFilesDir, "full-restore-rollback").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(context)
            backedUpFile.delete()
            postBackupFile.delete()
            context.cleanup()
        }
    }

    @Test
    fun corruptedStagedDatabaseIsRejectedBeforeLiveFilesAreTouched() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val context = IsolatedRestoreContext(app, token)
        val sentinel = File(context.filesDir, "restore-preflight-$token.txt")
        try {
            sentinel.writeText("keep existing user data")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            FullBackupRestoreManager.prepareRestore(context, ByteArrayInputStream(output.toByteArray()))

            val stagedDatabase = File(
                context.noBackupFilesDir,
                "full-restore-staged/databases/readalong.db",
            )
            java.io.RandomAccessFile(stagedDatabase, "rw").use { file ->
                file.seek(0)
                file.writeByte(0)
                file.fd.sync()
            }

            FullBackupRestoreManager.scheduleRestore(context)
            val outcome = FullBackupRestoreManager.restorePending(context)

            assertTrue("Corrupted staged database must be rejected", outcome != null && !outcome.restored)
            assertEquals("keep existing user data", sentinel.readText())
            assertTrue("No destructive restore phase should have started", !File(
                context.noBackupFilesDir,
                "full-restore-rollback/restore-in-progress",
            ).exists())
            assertTrue(!File(context.noBackupFilesDir, "full-restore.pending").exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(context)
            context.cacheDir.deleteRecursively()
        }
    }

    @Test
    fun interruptedRestoreRecoversRollbackThenCompletesStagedRestore() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val context = IsolatedRestoreContext(app, token)
        val backupSentinel = File(app.filesDir, "restore-interrupted-$token.txt")
        val sentinel = File(context.filesDir, backupSentinel.name)
        val rollback = File(context.noBackupFilesDir, "full-restore-rollback")
        try {
            backupSentinel.writeText("content in the backup")
            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            FullBackupRestoreManager.prepareRestore(context, ByteArrayInputStream(output.toByteArray()))

            sentinel.writeText("latest content before restore")
            val rollbackFiles = File(rollback, "files")
            val rollbackDatabases = File(rollback, "databases")
            assertTrue(rollbackFiles.mkdirs())
            assertTrue(rollbackDatabases.mkdirs())
            assertTrue(context.filesDir.copyRecursively(rollbackFiles, overwrite = true))
            val databaseNames = org.json.JSONArray()
            File(rollback, "backup-state.json").writeText(
                org.json.JSONObject().put("database_files", databaseNames).toString(),
            )
            File(rollback, "restore-in-progress").writeText("restore-started")

            sentinel.writeText("partially restored data")
            FullBackupRestoreManager.scheduleRestore(context)
            val outcome = FullBackupRestoreManager.restorePending(context)

            assertTrue("Interrupted restore should recover and finish: ${outcome?.message}", outcome?.restored == true)
            assertEquals("content in the backup", sentinel.readText())
            assertTrue(!File(context.noBackupFilesDir, "full-restore.pending").exists())
            assertTrue(!rollback.exists())
        } finally {
            FullBackupRestoreManager.cancelPreparedRestore(context)
            backupSentinel.delete()
            context.cleanup()
        }
    }

    private class IsolatedRestoreContext(base: Context, token: String) : ContextWrapper(base) {
        private val root = File(base.cacheDir, "restore-test-$token").apply { check(mkdirs()) }
        private val isolatedFiles = File(root, "files").apply { check(mkdirs()) }
        private val isolatedNoBackup = File(root, "no-backup").apply { check(mkdirs()) }
        private val isolatedCache = File(root, "cache").apply { check(mkdirs()) }
        private val isolatedDatabases = File(root, "databases").apply { check(mkdirs()) }

        override fun getFilesDir(): File = isolatedFiles
        override fun getNoBackupFilesDir(): File = isolatedNoBackup
        override fun getCacheDir(): File = isolatedCache
        override fun getDatabasePath(name: String): File = File(isolatedDatabases, name)
        fun cleanup() { root.deleteRecursively() }
    }

    @Test
    fun backupEmbedsExternalAudiobookAndRewritesItsRestoredUri() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<ReadAlongApplication>()
        val token = UUID.randomUUID().toString()
        val bookId = "backup-audio-$token"
        val fileId = "backup-audio-file-$token"
        val source = File(File(app.cacheDir, "exports").apply { mkdirs() }, "$token.m4b")
        source.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
        val sourceUri = androidx.core.content.FileProvider.getUriForFile(
            app, "${app.packageName}.files", source,
        )
        try {
            app.database.bookDao().upsertBooks(listOf(
                com.example.readalong.data.local.BookEntity(
                    bookId, "Backup audio test", null, null, null, 1_000L,
                    System.currentTimeMillis(), false, 0, "AVAILABLE",
                ),
            ))
            app.database.mediaDao().putAudio(listOf(
                com.example.readalong.data.local.AudioFileEntity(
                    fileId, bookId, sourceUri.toString(), source.name, 0, 1_000L, null,
                ),
            ))

            val output = ByteArrayOutputStream()
            FullBackupRestoreManager.export(app, output)
            val prepared = FullBackupRestoreManager.prepareRestore(
                app, ByteArrayInputStream(output.toByteArray()),
            )
            try {
                val staged = File(app.noBackupFilesDir, "full-restore-staged")
                val mediaFile = File(staged, "files/backup-media/$fileId.m4b")
                assertTrue("External audio must be present in the backup", mediaFile.isFile)
                assertEquals(source.length(), mediaFile.length())
                val restoredDatabase = SQLiteDatabase.openDatabase(
                    File(staged, "databases/readalong.db").absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    restoredDatabase.rawQuery(
                        "SELECT uri FROM audio_files WHERE id=?",
                        arrayOf(fileId),
                    ).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertTrue(
                            "Restored audio must point into the app-owned FileProvider storage",
                            cursor.getString(0).contains("/backup_media/"),
                        )
                    }
                } finally {
                    restoredDatabase.close()
                }
            } finally {
                FullBackupRestoreManager.cancelPreparedRestore(app)
            }
        } finally {
            app.database.mediaDao().deleteAudio(listOf(fileId))
            app.database.bookDao().removeBook(bookId)
            source.delete()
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
