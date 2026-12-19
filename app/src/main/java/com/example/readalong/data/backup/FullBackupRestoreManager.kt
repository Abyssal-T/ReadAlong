package com.example.readalong.data.backup

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.StatFs
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.readalong.ReadAlongApplication
import java.io.File
import java.io.FileInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class FullBackupRestoreSummary(
    val fileCount: Int,
    val bytes: Long,
    val createdAt: Long,
    val sourceAppVersion: String,
)

data class FullBackupRestoreOutcome(
    val restored: Boolean,
    val message: String,
)

object FullBackupRestoreManager {
    private const val FORMAT = "readalong-full-backup"
    private const val FORMAT_VERSION = 1
    private const val MANIFEST = "backup.json"
    private const val MAX_ARCHIVE_BYTES = 20L * 1024 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 20L * 1024 * 1024 * 1024
    private const val MAX_FILE_BYTES = 8L * 1024 * 1024 * 1024
    private const val MAX_FILES = 100_000
    private const val MAX_MANIFEST_BYTES = 16L * 1024 * 1024
    private const val MIN_FREE_RESERVE = 1024L * 1024 * 1024
    private const val READALONG_DB = "readalong.db"
    private const val GENERATOR_DB = "audiobook-generator.db"

    private fun stageRoot(context: Context) = File(context.noBackupFilesDir, "full-restore-staged")
    private fun pendingMarker(context: Context) = File(context.noBackupFilesDir, "full-restore.pending")
    private fun committedMarker(context: Context) = File(context.noBackupFilesDir, "full-restore-committed")
    private fun rollbackRoot(context: Context) = File(context.noBackupFilesDir, "full-restore-rollback")

    suspend fun export(app: ReadAlongApplication, output: OutputStream): FullBackupRestoreSummary =
        withContext(Dispatchers.IO) {
            val snapshotRoot = File(app.cacheDir, "full-backup-snapshot").apply {
                deleteRecursively()
                check(mkdirs()) { "Could not create the full-backup snapshot directory." }
            }
            try {
                val readalongSnapshot = File(snapshotRoot, READALONG_DB)
                val generatorSnapshot = File(snapshotRoot, GENERATOR_DB)
                snapshotDatabase(app.database.openHelper.writableDatabase, readalongSnapshot)
                snapshotDatabase(app.generatorDatabase.openHelper.writableDatabase, generatorSnapshot)
                sanitizeGeneratorDiagnosticSnapshot(generatorSnapshot)

                val files = mutableListOf<Pair<String, File>>()
                files += "databases/$READALONG_DB" to readalongSnapshot
                files += "databases/$GENERATOR_DB" to generatorSnapshot
                collectFiles(app.filesDir, app.filesDir, files)
                require(files.size <= MAX_FILES) { "The backup contains too many files." }

                var totalBytes = 0L
                files.forEach { (archivePath, file) ->
                    val size = file.length()
                    require(size in 0..MAX_FILE_BYTES) { "A backup file exceeds the supported size limit: $archivePath" }
                    totalBytes = Math.addExact(totalBytes, size)
                    require(totalBytes <= MAX_TOTAL_BYTES) { "The full backup exceeds the 20 GB limit." }
                }
                val manifestFiles = JSONArray()
                totalBytes = 0L
                val createdAt = System.currentTimeMillis()
                val versionName = runCatching {
                    app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "unknown"
                }.getOrDefault("unknown")

                ZipOutputStream(output.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    val buffer = ByteArray(256 * 1024)
                    files.forEach { (archivePath, file) ->
                        val beforeLength = file.length()
                        val beforeModified = file.lastModified()
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        zip.putNextEntry(ZipEntry(archivePath))
                        FileInputStream(file).buffered().use { input ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied = Math.addExact(copied, count.toLong())
                                require(copied <= MAX_FILE_BYTES) { "A backup file grew beyond the supported size limit: $archivePath" }
                                digest.update(buffer, 0, count)
                                zip.write(buffer, 0, count)
                            }
                        }
                        zip.closeEntry()
                        require(copied == beforeLength && file.length() == beforeLength && file.lastModified() == beforeModified) {
                            "A file changed while the backup was being created. Retry when the app is idle: $archivePath"
                        }
                        totalBytes = Math.addExact(totalBytes, copied)
                        require(totalBytes <= MAX_TOTAL_BYTES) { "The full backup exceeds the 20 GB limit." }
                        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                        manifestFiles.put(JSONObject()
                            .put("path", archivePath)
                            .put("bytes", copied)
                            .put("sha256", hash))
                    }
                    val manifest = JSONObject()
                        .put("format", FORMAT)
                        .put("format_version", FORMAT_VERSION)
                        .put("created_at", createdAt)
                        .put("app_version", versionName)
                        .put("readalong_db_version", dbVersion(readalongSnapshot))
                        .put("generator_db_version", dbVersion(generatorSnapshot))
                        .put("external_media_note", "Audio and documents stored outside ReadAlong's private app storage are references only and may need to be selected again after restore.")
                        .put("credentials_note", "Encrypted cloud credentials and Android Keystore keys are not exported. Re-enter provider credentials after restoring on another device.")
                        .put("files", manifestFiles)
                    zip.putNextEntry(ZipEntry(MANIFEST))
                    zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    zip.finish()
                }
                com.example.readalong.data.diagnostics.DebugLog.record(app, "full-backup-export", "Exported full backup; files=${files.size}; bytes=${totalBytes}")
                FullBackupRestoreSummary(files.size, totalBytes, createdAt, versionName)
            } finally {
                snapshotRoot.deleteRecursively()
            }
        }

    suspend fun prepareRestore(context: Context, input: InputStream): FullBackupRestoreSummary =
        withContext(Dispatchers.IO) {
            val incoming = File(context.cacheDir, "readalong-full-backup-incoming.zip")
            val staged = stageRoot(context)
            try {
                copyLimited(input, incoming, MAX_ARCHIVE_BYTES)
                staged.deleteRecursively()
                check(staged.mkdirs()) { "Could not create the restore staging directory." }
                val summary = if (isGzip(incoming)) {
                    prepareLegacyTarBackup(context, incoming, staged)
                } else ZipFile(incoming).use { zip ->
                    val manifestEntry = zip.getEntry(MANIFEST) ?: error("This is not a ReadAlong full backup.")
                    require(manifestEntry.size in 1..MAX_MANIFEST_BYTES) { "Backup manifest is invalid or too large." }
                    val manifest = zip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
                    require(manifest.optString("format") == FORMAT && manifest.optInt("format_version") == FORMAT_VERSION) {
                        "This ReadAlong backup format is not supported by this version of the app."
                    }
                    val entries = manifest.optJSONArray("files") ?: error("Backup manifest has no file list.")
                    require(entries.length() in 2..MAX_FILES) { "Backup file count is outside the supported range." }
                    val expected = linkedMapOf<String, Pair<Long, String>>()
                    var totalBytes = 0L
                    for (index in 0 until entries.length()) {
                        val item = entries.getJSONObject(index)
                        val path = item.getString("path")
                        validateArchivePath(path)
                        val bytes = item.getLong("bytes")
                        val hash = item.getString("sha256")
                        require(bytes in 0..MAX_FILE_BYTES && hash.matches(Regex("[a-fA-F0-9]{64}"))) {
                            "Backup manifest contains an invalid file record."
                        }
                        require(expected.put(path, bytes to hash) == null) { "Backup manifest contains duplicate file paths." }
                        totalBytes = Math.addExact(totalBytes, bytes)
                        require(totalBytes <= MAX_TOTAL_BYTES) { "Backup expands beyond the 20 GB limit." }
                    }
                    require(expected.containsKey("databases/$READALONG_DB") && expected.containsKey("databases/$GENERATOR_DB")) {
                        "Backup is missing one of the required ReadAlong databases."
                    }
                    require(StatFs(context.noBackupFilesDir.absolutePath).availableBytes >= totalBytes + MIN_FREE_RESERVE) {
                        "Free at least 1 GB plus the backup's uncompressed size before restoring."
                    }
                    val listed = expected.keys
                    val actualNames = zip.entries().asSequence()
                        .filterNot { it.isDirectory || it.name == MANIFEST }
                        .map { it.name }
                        .toList()
                    require(actualNames.size == actualNames.toSet().size) { "Backup contains duplicate ZIP entries." }
                    require(actualNames.toSet() == listed) { "Backup contains missing or unexpected files." }

                    expected.forEach { (path, metadata) ->
                        val entry = zip.getEntry(path) ?: error("Backup file is missing: $path")
                        val destination = resolveUnder(staged, path)
                        check(destination.parentFile?.exists() == true || destination.parentFile?.mkdirs() == true) {
                            "Could not create restore staging folders."
                        }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        zip.getInputStream(entry).buffered().use { source ->
                            FileOutputStream(destination).buffered().use { target ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    copied = Math.addExact(copied, count.toLong())
                                    require(copied <= metadata.first && copied <= MAX_FILE_BYTES) {
                                        "Backup file expanded beyond its declared size: $path"
                                    }
                                    digest.update(buffer, 0, count)
                                    target.write(buffer, 0, count)
                                }
                            }
                        }
                        val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                        require(copied == metadata.first && actualHash.equals(metadata.second, ignoreCase = true)) {
                            "Backup checksum verification failed: $path"
                        }
                    }
                    val readalongDatabase = File(staged, "databases/$READALONG_DB")
                    val generatorDatabase = File(staged, "databases/$GENERATOR_DB")
                    validateDatabase(readalongDatabase, MAX_READALONG_DB_VERSION)
                    validateDatabase(generatorDatabase, MAX_GENERATOR_DB_VERSION)
                    require(manifest.optInt("readalong_db_version", -1) == dbVersion(readalongDatabase) &&
                        manifest.optInt("generator_db_version", -1) == dbVersion(generatorDatabase)) {
                        "Backup database version metadata does not match the database files."
                    }
                    FullBackupRestoreSummary(
                        fileCount = expected.size,
                        bytes = totalBytes,
                        createdAt = manifest.optLong("created_at"),
                        sourceAppVersion = manifest.optString("app_version", "unknown"),
                    )
                }
                com.example.readalong.data.diagnostics.DebugLog.record(context, "full-backup-validated", "Validated full backup; files=${summary.fileCount}; bytes=${summary.bytes}")
                FullBackupRestoreSummary(summary.fileCount, summary.bytes, summary.createdAt, summary.sourceAppVersion)
            } catch (failure: Exception) {
                staged.deleteRecursively()
                throw failure
            } finally {
                incoming.delete()
            }
        }

    fun scheduleRestore(context: Context) {
        check(stageRoot(context).isDirectory) { "No validated full backup is staged for restore." }
        committedMarker(context).delete()
        pendingMarker(context).writeText(System.currentTimeMillis().toString())
        FileOutputStream(pendingMarker(context), true).use { it.fd.sync() }
    }

    suspend fun cancelPreparedRestore(context: Context) = withContext(Dispatchers.IO) {
        pendingMarker(context).delete()
        stageRoot(context).deleteRecursively()
    }

    /** Must run before either Room database is opened in Application.onCreate. */
    fun restorePending(context: Context): FullBackupRestoreOutcome? {
        val marker = pendingMarker(context)
        val committed = committedMarker(context)
        if (!marker.isFile) {
            committed.delete()
            return null
        }
        val staged = stageRoot(context)
        val rollback = rollbackRoot(context)
        val inProgress = File(rollback, "restore-in-progress")
        try {
            if (committed.isFile) {
                rollback.deleteRecursively()
                staged.deleteRecursively()
                marker.delete()
                committed.delete()
                return FullBackupRestoreOutcome(true, "Full backup restored successfully.")
            }
            if (inProgress.isFile) {
                restoreRollback(context, rollback)
                rollback.deleteRecursively()
            } else {
                rollback.deleteRecursively()
            }
            require(File(staged, "databases/$READALONG_DB").isFile && File(staged, "databases/$GENERATOR_DB").isFile) {
                "The staged full backup is incomplete."
            }
            backupCurrentState(context, rollback)
            inProgress.writeText("restore-started")

            deleteSafeFiles(context.filesDir)
            val stagedFiles = File(staged, "files")
            if (stagedFiles.exists()) stagedFiles.copyRecursively(context.filesDir, overwrite = true)

            listOf(READALONG_DB, GENERATOR_DB).forEach { name ->
                val target = context.getDatabasePath(name)
                target.parentFile?.mkdirs()
                File(target.absolutePath + "-wal").delete()
                File(target.absolutePath + "-shm").delete()
                target.delete()
                File(staged, "databases/$name").copyTo(target, overwrite = true)
            }

            File(context.filesDir, "full-restore-complete.txt")
                .writeText("Restored at ${System.currentTimeMillis()} from ReadAlong full backup.")
            FileOutputStream(committed).use { output ->
                output.write(System.currentTimeMillis().toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            rollback.deleteRecursively()
            staged.deleteRecursively()
            marker.delete()
            committed.delete()
            File(context.noBackupFilesDir, "full-restore-error.txt").delete()
            return FullBackupRestoreOutcome(true, "Full backup restored successfully.")
        } catch (failure: Exception) {
            val rolledBack = if (inProgress.isFile) runCatching { restoreRollback(context, rollback) }.isSuccess else true
            if (rolledBack) {
                rollback.deleteRecursively()
                marker.delete()
            } else {
                marker.writeText("rollback-retry")
            }
            val message = if (rolledBack) {
                failure.message ?: "Restore failed; the previous app data was restored."
            } else {
                "Restore failed and automatic rollback could not be verified. Rollback data was retained for another recovery attempt. Keep the original backup file."
            }
            runCatching { File(context.noBackupFilesDir, "full-restore-error.txt").writeText(message) }
            return FullBackupRestoreOutcome(false, message)
        }
    }

    private fun backupCurrentState(context: Context, rollback: File) {
        rollback.deleteRecursively()
        val rollbackFiles = File(rollback, "files")
        val rollbackDatabases = File(rollback, "databases")
        check(rollbackFiles.mkdirs() && rollbackDatabases.mkdirs()) { "Could not create restore rollback storage." }
        copySafeFiles(context.filesDir, rollbackFiles)
        val databaseNames = JSONArray()
        listOf(READALONG_DB, GENERATOR_DB).forEach { name ->
            val target = context.getDatabasePath(name)
            listOf("", "-wal", "-shm").forEach { suffix ->
                val current = File(target.absolutePath + suffix)
                if (current.isFile) {
                    current.copyTo(File(rollbackDatabases, current.name), overwrite = true)
                    databaseNames.put(current.name)
                }
            }
        }
        File(rollback, "backup-state.json").writeText(JSONObject().put("database_files", databaseNames).toString())
    }

    private fun restoreRollback(context: Context, rollback: File) {
        val stateFile = File(rollback, "backup-state.json")
        require(stateFile.isFile) { "Restore rollback snapshot is incomplete." }
        deleteSafeFiles(context.filesDir)
        val previousFiles = File(rollback, "files")
        if (previousFiles.exists()) copySafeFiles(previousFiles, context.filesDir)

        val databaseNames = stateFile.readText().let { JSONObject(it).optJSONArray("database_files") ?: JSONArray() }
            .let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
        listOf(READALONG_DB, GENERATOR_DB).forEach { name ->
            val target = context.getDatabasePath(name)
            listOf("", "-wal", "-shm").forEach { suffix ->
                val targetFile = File(target.absolutePath + suffix)
                targetFile.delete()
                if (targetFile.name in databaseNames) {
                    val backup = File(rollback, "databases/${targetFile.name}")
                    require(backup.isFile) { "A database rollback file is missing." }
                    backup.copyTo(targetFile, overwrite = true)
                }
            }
        }
    }

    private fun copySafeFiles(sourceRoot: File, destinationRoot: File) {
        if (!sourceRoot.exists()) return
        val entries = mutableListOf<Pair<String, File>>()
        collectFiles(sourceRoot, sourceRoot, entries)
        entries.forEach { (archivePath, source) ->
            val relative = archivePath.removePrefix("files/")
            val destination = File(destinationRoot, relative)
            destination.parentFile?.mkdirs()
            source.copyTo(destination, overwrite = true)
        }
    }

    private fun deleteSafeFiles(root: File) {
        if (!root.exists()) return
        root.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                if (child.name !in EXCLUDED_DIRECTORIES) {
                    deleteSafeFiles(child)
                    if (child.list()?.isEmpty() == true) child.delete()
                }
            } else if (child.name !in EXCLUDED_FILES && !child.name.endsWith(".partial")) {
                child.delete()
            }
        }
    }

    /** Sanitize only diagnostic columns in the backup copy; never modify the live database or book text. */
    private fun sanitizeGeneratorDiagnosticSnapshot(snapshot: File) {
        val database = SQLiteDatabase.openDatabase(snapshot.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.beginTransaction()
            try {
                val eventRows = mutableListOf<Triple<String, String, String?>>()
                database.rawQuery("SELECT id, message, detailsJson FROM generator_events", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        eventRows += Triple(
                            cursor.getString(0),
                            cursor.getString(1),
                            if (cursor.isNull(2)) null else cursor.getString(2),
                        )
                    }
                }
                eventRows.forEach { (id, message, details) ->
                    val values = ContentValues().apply {
                        put("message", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(message))
                        if (details != null) put("detailsJson", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(details))
                    }
                    database.update("generator_events", values, "id=?", arrayOf(id))
                }

                val jobRows = mutableListOf<Pair<String, String>>()
                database.rawQuery("SELECT id, lastError FROM generator_jobs WHERE lastError IS NOT NULL", null).use { cursor ->
                    while (cursor.moveToNext()) jobRows += cursor.getString(0) to cursor.getString(1)
                }
                jobRows.forEach { (id, error) ->
                    val values = ContentValues().apply {
                        put("lastError", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(error).take(2_000))
                    }
                    database.update("generator_jobs", values, "id=?", arrayOf(id))
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } finally {
            database.close()
        }
    }

    private fun snapshotDatabase(database: SupportSQLiteDatabase, destination: File) {
        destination.delete()
        val version = database.query("SELECT sqlite_version()").use { cursor ->
            check(cursor.moveToFirst()) { "Could not read SQLite version." }
            cursor.getString(0)
        }
        require(compareVersions(version, "3.27.0") >= 0) {
            "Safe full backups require SQLite 3.27 or newer on this device."
        }
        database.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        val escaped = destination.absolutePath.replace("'", "''")
        database.execSQL("VACUUM INTO '$escaped'")
        require(destination.isFile && destination.length() > 0) { "Could not create a consistent SQLite backup snapshot." }
    }

    private fun collectFiles(root: File, current: File, output: MutableList<Pair<String, File>>) {
        current.listFiles()?.forEach { child ->
            val relative = child.relativeTo(root).invariantSeparatorsPath
            if (child.isDirectory) {
                if (child.name !in EXCLUDED_DIRECTORIES) collectFiles(root, child, output)
            } else if (child.isFile && child.name !in EXCLUDED_FILES && !child.name.endsWith(".partial")) {
                output += "files/$relative" to child
            }
        }
    }

    private fun validateArchivePath(path: String) {
        require(path.isNotBlank() && !path.startsWith('/') && '\\' !in path && path.split('/').none { it == ".." || it.isBlank() }) {
            "Backup contains an unsafe file path."
        }
        require(path.startsWith("files/") || path == "databases/$READALONG_DB" || path == "databases/$GENERATOR_DB") {
            "Backup contains an unsupported file location."
        }
    }

    private fun resolveUnder(root: File, path: String): File {
        val destination = File(root, path)
        require(destination.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Backup path escapes the restore directory." }
        return destination
    }

    private fun validateDatabase(file: File, maximumVersion: Int) {
        val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            database.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                require(cursor.moveToFirst() && cursor.getString(0) == "ok") { "Backup database integrity check failed." }
            }
            require(database.version in 1..maximumVersion) { "Backup database is newer than this app. Update ReadAlong before restoring." }
        } finally {
            database.close()
        }
    }

    private fun dbVersion(file: File): Int {
        val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        return try { database.version } finally { database.close() }
    }

    private fun copyLimited(input: InputStream, destination: File, limit: Long) {
        var total = 0L
        input.use { source ->
            FileOutputStream(destination).buffered().use { target ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total = Math.addExact(total, count.toLong())
                    require(total <= limit) { "Selected backup archive exceeds the supported 20 GB limit." }
                    target.write(buffer, 0, count)
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun compareVersions(left: String, right: String): Int {
        val a = left.split('.').map { it.toIntOrNull() ?: 0 }
        val b = right.split('.').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(a.size, b.size)) {
            val difference = (a.getOrNull(index) ?: 0).compareTo(b.getOrNull(index) ?: 0)
            if (difference != 0) return difference
        }
        return 0
    }

    private val EXCLUDED_DIRECTORIES = setOf("qwen3-tts-models", "generator-analysis-models")
    private val EXCLUDED_FILES = setOf("debug-log.txt", "last-crash.txt", "background-failures.txt", "full-restore-complete.txt")
    private const val MAX_READALONG_DB_VERSION = 10
    private const val MAX_GENERATOR_DB_VERSION = 5
}
