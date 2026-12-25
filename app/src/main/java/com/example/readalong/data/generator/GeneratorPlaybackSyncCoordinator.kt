package com.example.readalong.data.generator

import android.content.Context
import androidx.core.content.FileProvider
import com.example.readalong.data.epub.GeneratedEpubWordTiming
import com.example.readalong.data.epub.ImportedEpubRepository
import com.example.readalong.data.importing.AudioImporter
import com.example.readalong.data.local.ReadAlongDatabase
import java.io.File
import java.security.MessageDigest

data class GeneratorPlayableBookResult(val bookId: String, val wordCount: Int, val alreadyImported: Boolean)

/**
 * Publishes the generated M4B as a normal library audiobook, imports the exact source EPUB
 * beside it, then installs the verified word map. The source audiobook is never overwritten.
 */
class GeneratorPlaybackSyncCoordinator(
    private val context: Context,
    private val database: ReadAlongDatabase,
    private val repository: GeneratorRepository,
    private val exports: GeneratorM4BExportStore,
    private val importedEpub: ImportedEpubRepository,
    private val audioImporter: AudioImporter,
) {
    suspend fun createPlayableBook(exportId: String): GeneratorPlayableBookResult {
        val savedExport = requireNotNull(repository.getExport(exportId)) { "The generated audiobook export is no longer available." }
        require(savedExport.exportScope == GeneratorM4BExportScope.FULL.wireValue) {
            "Only a full audiobook export can be added as a complete read-along book."
        }
        require(exports.verifyExport(exportId)) { "The generated M4B failed its local integrity check. Export it again before syncing." }
        val project = requireNotNull(repository.getProject(savedExport.projectId)) { "The generator project is missing." }
        val sourceEpub = File(project.sourceEpubPath).canonicalFile
        require(sourceEpub.isFile && sourceEpub.length() > 0L) {
            "The source EPUB is no longer available on this phone. Re-import it before creating the generated audiobook."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        sourceEpub.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val fingerprint = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(fingerprint.equals(project.sourceFingerprint, ignoreCase = true)) {
            "The source EPUB changed after this project was created. Re-index the EPUB before syncing."
        }
        val timingFile = requireNotNull(exports.wordTimingManifestFile(exportId)) {
            "This export has no verified word-timing sidecar. Rebuild it with the latest generator version."
        }

        val m4b = exports.resolve(savedExport)
        val authority = "\${context.packageName}.files"
        val audioUri = FileProvider.getUriForFile(context, authority, m4b)
        val epubUri = FileProvider.getUriForFile(context, authority, sourceEpub)
        val import = audioImporter.importFiles(listOf(audioUri), persistAccess = false, prepareReading = false)
        val bookId = import.bookIds.singleOrNull() ?: error("ReadAlong could not create one library entry for the generated M4B.")
        val existingEdition = database.importedEpubDao().find(bookId)
        val edition = existingEdition ?: run {
            importedEpub.import(bookId, epubUri)
            requireNotNull(database.importedEpubDao().find(bookId)) {
                "The generated audiobook was added, but its source EPUB could not be attached."
            }
        }
        val count = importedEpub.applyGeneratedWordTimingsFromFile(bookId, edition.editionId, timingFile)
        project.sourceBookId?.takeIf { it.isNotBlank() && it != bookId }?.let { originalBookId ->
            database.bookDao().putMetadata(
                com.example.readalong.data.local.LibraryMetadataEntity("generated_book_for:$originalBookId", bookId),
            )
            database.bookDao().putMetadata(
                com.example.readalong.data.local.LibraryMetadataEntity("original_book_for:$bookId", originalBookId),
            )
        }
        return GeneratorPlayableBookResult(bookId, count, existingEdition != null)
    }
}
