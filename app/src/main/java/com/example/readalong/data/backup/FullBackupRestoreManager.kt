package com.example.readalong.data.backup

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.StatFs
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.generator.GENERATOR_DATABASE_SCHEMA_VERSION
import com.example.readalong.data.local.READALONG_DATABASE_SCHEMA_VERSION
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
                // External document-provider grants are not restored by Android. Snapshot every
                // referenced audiobook into app-owned backup media and rewrite only the backup DB
                // to point at the restored FileProvider URI.
                files += snapshotExternalAudio(app, readalongSnapshot, snapshotRoot)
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
                        .put("external_media_note", "Referenced audiobook audio is included in the backup and restored into ReadAlong storage. Other external documents may need to be selected again.")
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
                            FileOutputStream(destination).use { rawOutput ->
                                rawOutput.buffered().use { target ->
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
                                    target.flush()
                                    rawOutput.fd.sync()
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


    /**
     * Copies external audio referenced by the database into the backup and rewrites only the
     * database snapshot. Android does not restore SAF URI grants, so keeping the original URI
     * would restore a book row that cannot open its audio on the receiving installation.
     */
    private fun snapshotExternalAudio(
        app: ReadAlongApplication,
        databaseSnapshot: File,
        snapshotRoot: File,
    ): List<Pair<String, File>> {
        val database = SQLiteDatabase.openDatabase(databaseSnapshot.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            val rows = mutableListOf<Triple<String, String, String>>()
            database.rawQuery("SELECT id, uri, name FROM audio_files ORDER BY id", null).use { cursor ->
                while (cursor.moveToNext()) rows += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
            }
            val copied = mutableListOf<Pair<String, File>>()
            rows.forEach { (id, rawUri, name) ->
                val uri = android.net.Uri.parse(rawUri)
                // Files already in our private FileProvider roots are collected with filesDir.
                if (uri.authority == "${app.packageName}.files" && uri.pathSegments.firstOrNull() !in setOf("exports", "downloads")) return@forEach
                val safeId = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                require(safeId.isNotBlank()) { "An audiobook has an invalid internal file ID." }
                val extension = name.substringAfterLast('.', "").lowercase()
                    .filter { it.isLetterOrDigit() }.take(8).ifBlank { "audio" }
                val relativePath = "backup-media/$safeId.$extension"
                val destination = File(snapshotRoot, "files/$relativePath")
                check(destination.parentFile?.mkdirs() == true || destination.parentFile?.isDirectory == true) {
                    "Could not prepare audiobook backup storage."
                }
                val source = app.contentResolver.openInputStream(uri)
                    ?: error("Cannot read audiobook audio for backup: $name. Re-add the audiobook from device storage, then create a new backup.")
                var copiedBytes = 0L
                source.buffered().use { input ->
                    FileOutputStream(destination).buffered().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            copiedBytes = Math.addExact(copiedBytes, count.toLong())
                            require(copiedBytes <= MAX_FILE_BYTES) { "Audiobook audio exceeds the 8 GB per-file backup limit: $name" }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                require(copiedBytes > 0L) { "Audiobook audio is empty and cannot be backed up: $name" }
                FileOutputStream(destination, true).use { it.fd.sync() }
                val restoredFile = File(app.filesDir, relativePath)
                val restoredUri = androidx.core.content.FileProvider.getUriForFile(
                    app, "${app.packageName}.files", restoredFile,
                ).toString()
                val values = ContentValues().apply { put("uri", restoredUri) }
                check(database.update("audio_files", values, "id=?", arrayOf(id)) == 1) {
                    "Could not update the audiobook reference in the backup snapshot: $name"
                }
                copied += "files/$relativePath" to destination
            }
            return copied
        } finally {
            database.close()
        }
    }

    private fun isGzip(file: File): Boolean = FileInputStream(file).use { input ->
        input.read() == 0x1f && input.read() == 0x8b
    }

    /**
     * Imports the older Shizuku extractor's databases/shared_prefs/files tar.gz format.
     * SharedPreferences are intentionally skipped because they may contain ciphertext tied
     * to the old device's non-exportable Android Keystore keys. DataStore under files/ is kept.
     */
    private fun prepareLegacyTarBackup(
        context: Context,
        archive: File,
        staged: File,
    ): FullBackupRestoreSummary {
        val seen = linkedSetOf<String>()
        val restoredFiles = linkedMapOf<String, File>()
        val databaseEntries = setOf(
            "databases/$READALONG_DB",
            "databases/$GENERATOR_DB",
            "databases/$READALONG_DB-wal",
            "databases/$READALONG_DB-shm",
            "databases/$READALONG_DB-journal",
            "databases/$GENERATOR_DB-wal",
            "databases/$GENERATOR_DB-shm",
            "databases/$GENERATOR_DB-journal",
        )
        var expandedBytes = 0L
        var entryCount = 0
        var foundEndMarker = false
        var pendingGnuLongName: String? = null
        require(StatFs(context.noBackupFilesDir.absolutePath).availableBytes >= MIN_FREE_RESERVE) {
            "Free at least 1 GB before importing this legacy backup."
        }

        GZIPInputStream(FileInputStream(archive).buffered()).use { gzip ->
            DataInputStream(gzip).use { input ->
                val header = ByteArray(512)
                while (true) {
                    try {
                        input.readFully(header)
                    } catch (_: EOFException) {
                        break
                    }
                    if (header.all { it == 0.toByte() }) {
                        foundEndMarker = true
                        break
                    }
                    entryCount++
                    require(entryCount <= MAX_FILES) { "Legacy backup contains too many TAR entries." }

                    val expectedChecksum = parseTarOctal(header, 148, 8)
                    var actualChecksum = 0L
                    header.forEachIndexed { index, byte ->
                        actualChecksum += if (index in 148..155) 32 else byte.toInt() and 0xff
                    }
                    require(expectedChecksum == actualChecksum) { "Legacy backup contains a damaged TAR header." }

                    val name = tarString(header, 0, 100)
                    val prefix = tarString(header, 345, 155)
                    val type = header[156].toInt().toChar()
                    val size = parseTarOctal(header, 124, 12)
                    require(size in 0..MAX_FILE_BYTES) { "Legacy backup contains a file larger than the supported limit." }

                    // GNU tar writes long filenames as a preceding type-L metadata entry.
                    // Consume that metadata and apply its filename to the next real entry.
                    // It is not a filesystem link and must not be treated as one.
                    if (type == 'L') {
                        require(size in 1..(1024L * 1024L)) { "Legacy backup contains an invalid GNU long-filename record." }
                        val longNameBytes = ByteArray(size.toInt())
                        input.readFully(longNameBytes)
                        val decodedName = longNameBytes.toString(Charsets.UTF_8).trimEnd('\u0000', '\n')
                        require(decodedName.isNotBlank() && '\u0000' !in decodedName) {
                            "Legacy backup contains an invalid GNU long filename."
                        }
                        pendingGnuLongName = decodedName
                        val metadataPadding = (512 - (size % 512)) % 512
                        skipExactly(input, metadataPadding)
                        continue
                    }

                    require(type == '5' || type == '0' || type == '\u0000') {
                        "Legacy backup contains an unsupported TAR link or special file."
                    }
                    val rawPath = (pendingGnuLongName ?: (if (prefix.isBlank()) name else "$prefix/$name")).removePrefix("./")
                    pendingGnuLongName = null
                    val path = rawPath.trimEnd('/')
                    val isDirectory = type == '5'
                    if (path.isBlank() && isDirectory) continue
                    require(path.isNotBlank()) { "Legacy backup contains an empty TAR path." }
                    expandedBytes = Math.addExact(expandedBytes, size)
                    require(expandedBytes <= MAX_TOTAL_BYTES) { "Legacy backup expands beyond the 20 GB limit." }
                    require(seen.add(path)) { "Legacy backup contains a duplicate path: $path" }

                    if (isDirectory) {
                        skipExactly(input, size)
                    } else {
                        val isSharedPreferences = path == "shared_prefs" || path.startsWith("shared_prefs/")
                        val isDatabasePath = path.startsWith("databases/")
                        val isFilesPath = path.startsWith("files/")
                        require(isSharedPreferences || isDatabasePath || isFilesPath) {
                            "Legacy backup contains an unsupported location: $path"
                        }
                        if (isDatabasePath) require(path.split('/').none { it.isBlank() || it == "." || it == ".." }) {
                            "Legacy backup contains an unsafe database path."
                        }
                        if (isFilesPath) validateArchivePath(path)

                        // WorkManager and platform SDKs keep their own databases in databases/.
                        // They are disposable and must not prevent restoring ReadAlong's two Room stores.
                        val excluded = isSharedPreferences ||
                            (isDatabasePath && path !in databaseEntries) ||
                            (isFilesPath && isExcludedLegacyFile(path))
                        if (excluded) {
                            skipExactly(input, size)
                        } else {
                            val destination = resolveUnder(staged, path)
                            check(destination.parentFile?.exists() == true || destination.parentFile?.mkdirs() == true) {
                                "Could not create legacy restore folders."
                            }
                            val digest = MessageDigest.getInstance("SHA-256")
                            var copied = 0L
                            FileOutputStream(destination).use { output ->
                                val buffer = ByteArray(256 * 1024)
                                while (copied < size) {
                                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - copied).toInt())
                                    if (count < 0) throw EOFException("Legacy backup entry is truncated: $path")
                                    copied = Math.addExact(copied, count.toLong())
                                    digest.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                    if (copied % (64L * 1024 * 1024) < count.toLong()) {
                                        require(StatFs(context.noBackupFilesDir.absolutePath).availableBytes >= MIN_FREE_RESERVE) {
                                            "Restore stopped to protect free storage. Free more space and retry."
                                        }
                                    }
                                }
                                output.fd.sync()
                            }
                            if (isDatabasePath && !path.endsWith("-wal") && !path.endsWith("-shm") && !path.endsWith("-journal")) {
                                restoredFiles[path] = destination
                            } else if (isFilesPath) {
                                restoredFiles[path] = destination
                            }
                        }
                    }
                    val padding = (512 - (size % 512)) % 512
                    skipExactly(input, padding)
                }

                require(foundEndMarker) { "Legacy TAR archive is missing its end marker." }
                val trailing = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(trailing)
                    if (count < 0) break
                    require((0 until count).all { trailing[it] == 0.toByte() }) {
                        "Legacy TAR archive contains unexpected data after its end marker."
                    }
                }
            }
        }

        val readalongDatabase = File(staged, "databases/$READALONG_DB")
        val generatorDatabase = File(staged, "databases/$GENERATOR_DB")
        require(readalongDatabase.isFile) { "Legacy backup is missing databases/$READALONG_DB." }
        var createdGeneratorDatabase = false
        if (!generatorDatabase.isFile) {
            createEmptyGeneratorDatabase(context, generatorDatabase)
            createdGeneratorDatabase = true
        }
        checkpointLegacyDatabase(readalongDatabase)
        checkpointLegacyDatabase(generatorDatabase)

        restoredFiles["databases/$READALONG_DB"] = readalongDatabase
        restoredFiles["databases/$GENERATOR_DB"] = generatorDatabase
        val manifestFiles = JSONArray()
        var restoredBytes = 0L
        restoredFiles.toSortedMap().forEach { (path, file) ->
            val bytes = file.length()
            restoredBytes = Math.addExact(restoredBytes, bytes)
            require(restoredBytes <= MAX_TOTAL_BYTES) { "Legacy backup exceeds the supported restore size." }
            manifestFiles.put(JSONObject()
                .put("path", path)
                .put("bytes", bytes)
                .put("sha256", sha256(file)))
        }
        validateDatabase(readalongDatabase, MAX_READALONG_DB_VERSION)
        validateDatabase(generatorDatabase, MAX_GENERATOR_DB_VERSION)

        val createdAt = archive.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()
        val sourceVersion = buildString {
            append("Legacy TAR.GZ backup; SharedPreferences and device-bound credentials excluded")
            if (createdGeneratorDatabase) append("; generator database initialized empty")
        }
        val manifest = JSONObject()
            .put("format", FORMAT)
            .put("format_version", FORMAT_VERSION)
            .put("created_at", createdAt)
            .put("app_version", sourceVersion)
            .put("readalong_db_version", dbVersion(readalongDatabase))
            .put("generator_db_version", dbVersion(generatorDatabase))
            .put("external_media_note", "Audio and documents stored outside ReadAlong's private app storage are references only and may need to be selected again after restore.")
            .put("credentials_note", "Legacy SharedPreferences and Android Keystore keys are not restored. Re-enter cloud credentials after restoring.")
            .put("files", manifestFiles)
        writeSynced(File(staged, MANIFEST), manifest.toString())
        return FullBackupRestoreSummary(restoredFiles.size, restoredBytes, createdAt, sourceVersion)
    }

    private fun tarString(header: ByteArray, offset: Int, length: Int): String =
        String(header, offset, length, Charsets.UTF_8).substringBefore('\u0000')

    private fun parseTarOctal(header: ByteArray, offset: Int, length: Int): Long {
        val value = String(header, offset, length, Charsets.US_ASCII)
            .trim { it == '\u0000' || it == ' ' }
        require(value.isNotEmpty() && value.all { it in '0'..'7' }) {
            "Legacy backup contains an unsupported TAR numeric field."
        }
        return value.toLong(8)
    }

    private fun skipExactly(input: DataInputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                if (input.read() == -1) throw EOFException("Legacy TAR archive is truncated.")
                remaining--
            }
        }
    }

    private fun isExcludedLegacyFile(path: String): Boolean {
        val relative = path.removePrefix("files/")
        val firstDirectory = relative.substringBefore('/')
        return firstDirectory in EXCLUDED_DIRECTORIES ||
            relative in EXCLUDED_FILES ||
            relative.startsWith("full-restore-") ||
            relative.endsWith(".partial")
    }

    private fun checkpointLegacyDatabase(file: File) {
        // Shared-memory locks are process/device-local; let SQLite rebuild this file from the WAL.
        File(file.absolutePath + "-shm").delete()
        val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                if (cursor.moveToFirst()) require(cursor.getInt(0) == 0) {
                    "Could not safely merge the legacy SQLite write-ahead log."
                }
            }
            database.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                require(cursor.moveToFirst() && cursor.getString(0) == "ok") {
                    "Legacy backup database integrity check failed."
                }
            }
        } finally {
            database.close()
        }
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            File(file.absolutePath + suffix).delete()
        }
    }

    private fun createEmptyGeneratorDatabase(context: Context, destination: File) {
        val temporaryName = "legacy-generator-bootstrap-${System.nanoTime()}.db"
        val database = androidx.room.Room.databaseBuilder(
            context,
            com.example.readalong.data.generator.GeneratorDatabase::class.java,
            temporaryName,
        ).build()
        try {
            database.openHelper.writableDatabase
        } finally {
            database.close()
        }
        val generated = context.getDatabasePath(temporaryName)
        check(generated.isFile) { "Could not initialize an empty audiobook generator database." }
        checkpointLegacyDatabase(generated)
        destination.parentFile?.mkdirs()
        generated.copyTo(destination, overwrite = true)
        generated.delete()
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            File(generated.absolutePath + suffix).delete()
        }
    }

    fun scheduleRestore(context: Context) {
        check(stageRoot(context).isDirectory) { "No validated full backup is staged for restore." }
        committedMarker(context).delete()
        File(context.noBackupFilesDir, "full-restore-error.txt").delete()
        writeSynced(pendingMarker(context), System.currentTimeMillis().toString())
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
        val committedIsValid = committed.isFile &&
            committed.length() in 40L..64L &&
            runCatching { RestoreCommitMarker.isValid(committed.readText()) }.getOrDefault(false)
        if (!marker.isFile) {
            committed.delete()
            return null
        }
        if (committed.isFile && !committedIsValid) committed.delete()
        val staged = stageRoot(context)
        val rollback = rollbackRoot(context)
        val inProgress = File(rollback, "restore-in-progress")
        try {
            if (committedIsValid) {
                rollback.deleteRecursively()
                staged.deleteRecursively()
                marker.delete()
                committed.delete()
                File(context.noBackupFilesDir, "full-restore-error.txt").delete()
                return FullBackupRestoreOutcome(true, "Full backup restored successfully.")
            }
            if (inProgress.isFile) {
                restoreRollback(context, rollback)
                rollback.deleteRecursively()
            } else {
                rollback.deleteRecursively()
            }
            val stagedReadalongDatabase = File(staged, "databases/$READALONG_DB")
            val stagedGeneratorDatabase = File(staged, "databases/$GENERATOR_DB")
            require(stagedReadalongDatabase.isFile && stagedGeneratorDatabase.isFile) {
                "The staged full backup is incomplete."
            }
            // Recheck the staged databases immediately before replacing live data. This protects
            // against corruption or modification between preparation and the scheduled restore.
            validateDatabase(stagedReadalongDatabase, MAX_READALONG_DB_VERSION)
            validateDatabase(stagedGeneratorDatabase, MAX_GENERATOR_DB_VERSION)

            // Rollback must be fully writable before the first destructive operation. Preparation
            // reserves space for the incoming archive, but the current installation may be larger.
            val rollbackBytes = requiredRollbackBytes(context)
            val stagedFilesToCopy = mutableListOf<Pair<String, File>>()
            val stagedFilesRoot = File(staged, "files")
            if (stagedFilesRoot.isDirectory) collectFiles(stagedFilesRoot, stagedFilesRoot, stagedFilesToCopy)
            var stagedCopyBytes = Math.addExact(stagedReadalongDatabase.length(), stagedGeneratorDatabase.length())
            stagedFilesToCopy.forEach { (_, file) ->
                stagedCopyBytes = Math.addExact(stagedCopyBytes, file.length())
            }
            // The staged archive already occupies storage. Applying it duplicates those bytes into
            // live app storage while the rollback snapshot also remains present.
            val requiredFreeBytes = Math.addExact(Math.addExact(rollbackBytes, stagedCopyBytes), MIN_FREE_RESERVE)
            require(StatFs(context.noBackupFilesDir.absolutePath).availableBytes >= requiredFreeBytes) {
                "Not enough free storage to apply the backup and preserve a rollback snapshot. Free more space and retry."
            }
            backupCurrentState(context, rollback)
            writeSynced(inProgress, "restore-started")

            deleteSafeFiles(context.filesDir)
            val stagedFiles = File(staged, "files")
            if (stagedFiles.exists()) copySafeFiles(stagedFiles, context.filesDir)

            listOf(READALONG_DB, GENERATOR_DB).forEach { name ->
                val target = context.getDatabasePath(name)
                target.parentFile?.mkdirs()
                File(target.absolutePath + "-wal").delete()
                File(target.absolutePath + "-shm").delete()
                File(target.absolutePath + "-journal").delete()
                target.delete()
                File(staged, "databases/$name").copyTo(target, overwrite = true)
                syncFile(target)
            }

            writeSynced(
                File(context.filesDir, "full-restore-complete.txt"),
                "Restored at ${System.currentTimeMillis()} from ReadAlong full backup.",
            )
            FileOutputStream(committed).use { output ->
                output.write(RestoreCommitMarker.encode(System.currentTimeMillis()).toByteArray(Charsets.UTF_8))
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
                writeSynced(marker, "rollback-retry")
            }
            val message = if (rolledBack) {
                failure.message ?: "Restore failed; the previous app data was restored."
            } else {
                "Restore failed and automatic rollback could not be verified. Rollback data was retained for another recovery attempt. Keep the original backup file."
            }
            runCatching { writeSynced(File(context.noBackupFilesDir, "full-restore-error.txt"), message) }
            return FullBackupRestoreOutcome(false, message)
        }
    }

    private fun requiredRollbackBytes(context: Context): Long {
        val files = mutableListOf<Pair<String, File>>()
        collectFiles(context.filesDir, context.filesDir, files)
        var total = 0L
        files.forEach { (_, file) -> total = Math.addExact(total, file.length()) }
        listOf(READALONG_DB, GENERATOR_DB).forEach { name ->
            val database = context.getDatabasePath(name)
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                val file = File(database.absolutePath + suffix)
                if (file.isFile) total = Math.addExact(total, file.length())
            }
        }
        return total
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
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                val current = File(target.absolutePath + suffix)
                if (current.isFile) {
                    val backup = File(rollbackDatabases, current.name)
                    current.copyTo(backup, overwrite = true)
                    syncFile(backup)
                    databaseNames.put(current.name)
                }
            }
        }
        writeSynced(File(rollback, "backup-state.json"), JSONObject().put("database_files", databaseNames).toString())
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
            listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
                val targetFile = File(target.absolutePath + suffix)
                targetFile.delete()
                if (targetFile.name in databaseNames) {
                    val backup = File(rollback, "databases/${targetFile.name}")
                    require(backup.isFile) { "A database rollback file is missing." }
                    backup.copyTo(targetFile, overwrite = true)
                    syncFile(targetFile)
                }
            }
        }
    }

    private fun writeSynced(file: File, text: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
    }

    private fun syncFile(file: File) {
        FileOutputStream(file, true).use { output -> output.fd.sync() }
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
            syncFile(destination)
        }
    }

    private fun deleteSafeFiles(root: File) {
        if (!root.exists()) return
        root.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                if (child.name !in RESTORE_PRESERVED_DIRECTORIES) {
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
        syncFile(destination)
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
        require(path.isNotBlank() && !path.startsWith('/') && '\\' !in path && path.split('/').none { it == ".." || it == "." || it.isBlank() }) {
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

    private val EXCLUDED_DIRECTORIES = setOf("qwen3-tts-models", "generator-analysis-models", "recognition")
    private val RESTORE_PRESERVED_DIRECTORIES = setOf("qwen3-tts-models", "generator-analysis-models")
    private val EXCLUDED_FILES = setOf("debug-log.txt", "last-crash.txt", "background-failures.txt", "full-restore-complete.txt")
    private const val MAX_READALONG_DB_VERSION = READALONG_DATABASE_SCHEMA_VERSION
    private const val MAX_GENERATOR_DB_VERSION = GENERATOR_DATABASE_SCHEMA_VERSION
}