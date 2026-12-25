package com.example.readalong.data.generator

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONArray
import java.util.UUID

/** Keeps verified M4B exports in app-private storage; GitHub artifacts are never the permanent copy. */
class GeneratorM4BExportStore(
    context: Context,
    private val repository: GeneratorRepository,
) {
    private val appContext = context.applicationContext
    private val root = File(context.filesDir, "generator_exports").apply { mkdirs() }

    suspend fun commitExport(
        projectId: String,
        sourceFile: File,
        expectedSha256: String,
        durationMs: Long,
        chapterCount: Int,
        exportScope: String = GeneratorM4BExportScope.FULL.wireValue,
        segmentIds: List<String> = emptyList(),
        wordTimingManifestJson: String? = null,
        wordTimingManifestFile: File? = null,
        wordTimingManifestSha256: String? = null,
    ): GeneratorExportEntity = withContext(Dispatchers.IO) {
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export", "Starting M4B export commit; bytes=${sourceFile.length()}; chapters=$chapterCount; scope=$exportScope")
        require(sourceFile.isFile && sourceFile.length() > 0) { "M4B source file is missing or empty." }
        require(expectedSha256.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid M4B SHA-256." }
        require(durationMs > 0 && chapterCount > 0) { "Invalid M4B duration or chapter count." }
        require(exportScope in GeneratorM4BExportScope.entries.map { it.wireValue }) { "Invalid M4B export scope." }
        require(segmentIds.distinct().size == segmentIds.size && segmentIds.none { it.isBlank() }) {
            "M4B export contains duplicate or empty segment identities."
        }
        if (exportScope != GeneratorM4BExportScope.FULL.wireValue) {
            require(segmentIds.isNotEmpty()) { "Partial M4B export must record its included segment identities." }
        }
        require(wordTimingManifestJson == null || wordTimingManifestFile == null) {
            "Provide either a legacy in-memory timing manifest or a streamed timing file, not both."
        }
        wordTimingManifestJson?.let { raw ->
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_LEGACY_WORD_TIMING_BYTES) { "Legacy word-timing manifest exceeds the compatibility limit." }
            val parsed = org.json.JSONArray(raw)
            require(parsed.length() > 0) { "Word-timing manifest is empty." }
        }
        wordTimingManifestFile?.let { file ->
            require(file.isFile && file.length() in 2L..MAX_WORD_TIMING_BYTES) { "Streamed word-timing manifest is missing or too large." }
            require(wordTimingManifestSha256?.matches(Regex("[a-fA-F0-9]{64}")) == true) {
                "Streamed word-timing manifest checksum is missing or invalid."
            }
        }
        require(root.mkdirs() || root.isDirectory) { "Could not create private M4B export storage." }

        val id = UUID.randomUUID().toString()
        val temporary = File(root, "$id.partial")
        val destination = File(root, "$id.m4b")
        val timingTemporary = File(root, "$id.timings.partial")
        val timingDestination = File(root, "$id.timings.json")
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        try {
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        copied += count
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(actualSha.equals(expectedSha256, ignoreCase = true)) { "M4B export failed SHA-256 verification." }
            if (wordTimingManifestFile != null) {
                val digestTiming = MessageDigest.getInstance("SHA-256")
                FileInputStream(wordTimingManifestFile).use { input ->
                    FileOutputStream(timingTemporary).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digestTiming.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                val timingSha = digestTiming.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                require(timingSha.equals(wordTimingManifestSha256, ignoreCase = true)) {
                    "Word-timing manifest failed SHA-256 verification."
                }
                check(timingTemporary.renameTo(timingDestination)) { "Could not atomically publish generated word timings." }
            } else if (wordTimingManifestJson != null) {
                timingTemporary.writeText(wordTimingManifestJson, Charsets.UTF_8)
                check(timingTemporary.renameTo(timingDestination)) { "Could not atomically publish generated word timings." }
            }
            check(temporary.renameTo(destination)) { "Could not atomically publish the M4B export." }
            val export = GeneratorExportEntity(
                id = id,
                projectId = projectId,
                filePath = destination.absolutePath,
                sha256 = actualSha,
                bytes = copied,
                durationMs = durationMs,
                chapterCount = chapterCount,
                createdAt = System.currentTimeMillis(),
                exportScope = exportScope,
                segmentIdsJson = JSONArray().apply { segmentIds.forEach { put(it) } }.toString(),
            )
            try {
                repository.saveExport(export)
            } catch (failure: Exception) {
                destination.delete()
                timingDestination.delete()
                throw failure
            }
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export", "M4B export committed and SHA-256 verified; bytes=$copied; chapters=$chapterCount; scope=$exportScope; segments=${segmentIds.size}")
            export
        } catch (failure: Exception) {
            temporary.delete()
            timingTemporary.delete()
            timingDestination.delete()
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export-error", "M4B export commit failed", failure)
            throw failure
        }
    }

    suspend fun verifyExport(exportId: String): Boolean = withContext(Dispatchers.IO) {
        val export = repository.getExport(exportId) ?: return@withContext false
        val file = resolve(export)
        if (!file.isFile || file.length() != export.bytes) return@withContext false
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        actual.equals(export.sha256, ignoreCase = true)
    }

    suspend fun deleteExport(exportId: String): Boolean = withContext(Dispatchers.IO) {
        val export = repository.getExport(exportId) ?: return@withContext false
        val file = resolve(export)
        if (file.exists() && !file.delete()) error("Could not delete the M4B export file.")
        timingFile(exportId).delete()
        val deleted = repository.deleteExport(exportId)
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export", "Deleted M4B export; success=$deleted")
        deleted
    }

    /** Returns the verified file-backed word-time map without loading a large book into memory. */
    suspend fun wordTimingManifestFile(exportId: String): File? = withContext(Dispatchers.IO) {
        val export = repository.getExport(exportId) ?: return@withContext null
        if (!verifyExport(exportId)) return@withContext null
        timingFile(exportId).takeIf { it.isFile && it.length() in 2L..MAX_WORD_TIMING_BYTES }
    }

    /** Legacy convenience accessor; large timing maps should use wordTimingManifestFile. */
    suspend fun wordTimingManifest(exportId: String): String? = withContext(Dispatchers.IO) {
        val export = repository.getExport(exportId) ?: return@withContext null
        if (!verifyExport(exportId)) return@withContext null
        val file = timingFile(exportId)
        if (!file.isFile || file.length() !in 2L..MAX_LEGACY_WORD_TIMING_BYTES.toLong()) return@withContext null
        runCatching {
            val raw = file.readText(Charsets.UTF_8)
            org.json.JSONArray(raw)
            raw
        }.getOrNull()
    }

    private fun timingFile(exportId: String): File {
        require(exportId.matches(Regex("[a-fA-F0-9-]{36}"))) { "Invalid export identity." }
        return File(root, "$exportId.timings.json").canonicalFile.also { file ->
            require(file.parentFile == root.canonicalFile) { "Word-timing path is outside private export storage." }
        }
    }

    companion object {
        private const val MAX_WORD_TIMING_BYTES = 8L * 1024L * 1024L * 1024L
        private const val MAX_LEGACY_WORD_TIMING_BYTES = 64 * 1024 * 1024
    }

    fun resolve(export: GeneratorExportEntity): File {
        val file = File(export.filePath).canonicalFile
        val canonicalRoot = root.canonicalFile
        require(file.parentFile == canonicalRoot && file.extension.equals("m4b", ignoreCase = true)) {
            "M4B export path is outside private generator storage."
        }
        return file
    }
}
