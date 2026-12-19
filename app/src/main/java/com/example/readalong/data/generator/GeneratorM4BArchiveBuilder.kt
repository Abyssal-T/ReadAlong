package com.example.readalong.data.generator

import android.os.StatFs
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class GeneratorM4BArchive(
    val encryptedFile: File,
    val sha256: String,
    val bytes: Long,
    val chapterCount: Int,
    val segmentCount: Int,
)

/** Streams verified phone-local audio into an AES-GCM encrypted ZIP without creating a plaintext archive. */
class GeneratorM4BArchiveBuilder(
    private val repository: GeneratorRepository,
    private val audioStore: GeneratorAudioStore,
    private val keyVault: GeneratorPayloadKeyVault,
) {
    suspend fun build(projectId: String, destination: File): GeneratorM4BArchive = withContext(Dispatchers.IO) {
        val project = repository.getProject(projectId) ?: error("Unknown audiobook project.")
        val chapters = repository.getChapters(projectId).sortedBy { it.ordinal }
        val segments = repository.getSegments(projectId)
        require(chapters.isNotEmpty()) { "The EPUB has no indexed chapters." }
        require(segments.isNotEmpty()) { "Plan and generate audiobook speech before exporting." }
        require(chapters.map { it.ordinal } == chapters.indices.toList()) {
            "Chapter order is incomplete. Re-index the EPUB before exporting."
        }
        val chaptersById = chapters.associateBy { it.id }
        val orderedSegments = segments.sortedWith(
            compareBy<GeneratorSegmentEntity> { chaptersById[it.chapterId]?.ordinal ?: Int.MAX_VALUE }
                .thenBy { it.ordinal }
        )
        require(orderedSegments.all { it.chapterId in chaptersById }) {
            "Some speech segments refer to chapters that are no longer in this project."
        }
        val segmentsByChapter = orderedSegments.groupBy { it.chapterId }
        require(chapters.all { !segmentsByChapter[it.id].isNullOrEmpty() }) {
            "Every EPUB chapter must be analyzed, planned, and generated before full-book export."
        }
        chapters.forEach { chapter ->
            val chapterSegments = segmentsByChapter.getValue(chapter.id)
            require(chapterSegments.map { it.ordinal } == chapterSegments.indices.toList()) {
                "Chapter ${chapter.title} has missing or duplicate speech segments."
            }
        }

        val audioFiles = orderedSegments.map { segment ->
            val path = segment.audioPath ?: error("Segment ${segment.id} has no generated audio.")
            val sha = segment.audioSha256 ?: error("Segment ${segment.id} has no audio checksum.")
            require(audioStore.verifySegment(segment.id)) {
                "Segment ${segment.id} failed local audio verification. Regenerate it before export."
            }
            val file = audioStore.resolve(path)
            require(file.isFile && file.length() > 44L) { "Segment ${segment.id} has an empty audio file." }
            Triple(segment, file, sha)
        }

        val metadata = JSONObject()
            .put("title", project.title)
            .put("album", project.title)
            .put("genre", "Audiobook")
            .put("comment", "Generated with ReadAlong")
        val segmentManifest = JSONArray()
        audioFiles.forEachIndexed { index, (segment, _, sha) ->
            val chapter = chaptersById.getValue(segment.chapterId)
            segmentManifest.put(
                JSONObject()
                    .put("path", "segments/segment-${index.toString().padStart(7, '0')}.audio")
                    .put("sha256", sha)
                    .put("chapter_id", chapter.id)
                    .put("chapter_title", chapter.title)
                    .put("chapter_ordinal", chapter.ordinal)
                    .put("segment_ordinal", segment.ordinal)
            )
        }
        val manifest = JSONObject()
            .put("schema_version", 1)
            .put("project_id", projectId)
            .put("metadata", metadata)
            .put("segments", segmentManifest)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val audioBytes = audioFiles.sumOf { it.second.length() }
        require(audioBytes in 1L..(4L * 1024L * 1024L * 1024L - 64L * 1024L * 1024L)) {
            "This audiobook archive exceeds the 4 GB GitHub runner transfer limit."
        }
        val parentForSpace = destination.parentFile ?: error("Export archive destination has no parent folder.")
        val requiredFree = audioBytes + 64L * 1024L * 1024L
        require(StatFs(parentForSpace.absolutePath).availableBytes >= requiredFree) {
            "Not enough free phone storage to stage the encrypted export archive. Free at least " +
                (requiredFree / (1024L * 1024L)) + " MB."
        }
        val keyBase64 = keyVault.read() ?: error("Generate and save the AES-256 payload key before exporting.")
        val key = Base64.decode(keyBase64, Base64.DEFAULT)
        require(key.size == 32) { "Stored payload key is not a valid AES-256 key." }
        val parent = destination.parentFile ?: error("Export archive destination has no parent folder.")
        check(parent.exists() || parent.mkdirs()) { "Could not create export archive folder." }
        val temporary = File(parent, destination.name + ".partial")
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(ASSET_AAD)
        }
        try {
            FileOutputStream(temporary).use { raw ->
                raw.write(MAGIC)
                raw.write(nonce)
                val encrypted = CipherOutputStream(raw, cipher)
                ZipOutputStream(encrypted).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write(manifest)
                    zip.closeEntry()
                    audioFiles.forEachIndexed { index, (_, file, expectedSha) ->
                        val entryName = "segments/segment-${index.toString().padStart(7, '0')}.audio"
                        zip.putNextEntry(ZipEntry(entryName))
                        FileInputStream(file).use { input ->
                            val digest = MessageDigest.getInstance("SHA-256")
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                digest.update(buffer, 0, count)
                                zip.write(buffer, 0, count)
                            }
                            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            require(actual.equals(expectedSha, ignoreCase = true)) {
                                "Audio segment changed while the export archive was being built."
                            }
                        }
                        zip.closeEntry()
                    }
                }
            }
            check(temporary.renameTo(destination)) { "Could not finalize encrypted audiobook archive." }
        } catch (failure: Throwable) {
            temporary.delete()
            throw failure
        }
        GeneratorM4BArchive(
            encryptedFile = destination,
            sha256 = sha256(destination),
            bytes = destination.length(),
            chapterCount = chapters.size,
            segmentCount = orderedSegments.size,
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        val ASSET_AAD: ByteArray = "readalong-audiobook-generator:asset:v1".toByteArray(Charsets.UTF_8)
        val MAGIC: ByteArray = byteArrayOf('R'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), '1'.code.toByte())
    }
}
