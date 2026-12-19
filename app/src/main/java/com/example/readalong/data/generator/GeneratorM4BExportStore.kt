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
        require(root.mkdirs() || root.isDirectory) { "Could not create private M4B export storage." }

        val id = UUID.randomUUID().toString()
        val temporary = File(root, "$id.partial")
        val destination = File(root, "$id.m4b")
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
                throw failure
            }
            com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export", "M4B export committed and SHA-256 verified; bytes=$copied; chapters=$chapterCount; scope=$exportScope; segments=${segmentIds.size}")
            export
        } catch (failure: Exception) {
            temporary.delete()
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
        val deleted = repository.deleteExport(exportId)
        com.example.readalong.data.diagnostics.DebugLog.record(appContext, "export", "Deleted M4B export; success=$deleted")
        deleted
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
