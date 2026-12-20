package com.example.readalong.data.generator

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.example.readalong.domain.epub.EpubParser
import com.example.readalong.domain.epub.EpubTextStyle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class GeneratorArchiveResult(
    val projectId: String,
    val title: String,
    val assets: Int,
    val bytes: Long,
)

private data class GeneratorProjectArchiveSnapshot(
    val project: GeneratorProjectEntity,
    val chapters: List<GeneratorChapterEntity>,
    val cast: List<GeneratorCastEntity>,
    val voices: List<GeneratorVoiceProfileEntity>,
    val segments: List<GeneratorSegmentEntity>,
    val jobs: List<GeneratorJobEntity>,
    val events: List<GeneratorEventEntity>,
    val exports: List<GeneratorExportEntity>,
)

/**
 * Portable, checksummed archive for one audiobook project. The archive contains its source EPUB,
 * cast/voice/analysis/checkpoint records, generated audio, voice assets, and M4B exports.
 * It never contains GitHub/Gemini credentials or model weights.
 *
 * Import is additive and refuses an existing project ID; it never overwrites a live project.
 */
class GeneratorProjectArchive(
    context: Context,
    private val database: GeneratorDatabase,
    private val audioStore: GeneratorAudioStore,
    private val voiceStore: GeneratorVoiceAssetStore,
) {
    private val app = context.applicationContext
    private val sourceRoot = File(app.filesDir, "generator_imports")
    private val audioRoot = File(app.filesDir, "audiobook-generator")
    private val voiceRoot = File(audioRoot, "voice-profiles")
    private val exportRoot = File(app.filesDir, "generator_exports")
    private val importMutex = Mutex()

    suspend fun export(projectId: String, destination: File): GeneratorArchiveResult =
        withContext(Dispatchers.IO) {
            com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-export-start", "Project archive export started; projectId=${projectId}")
            try {
            // Read all related records from one Room snapshot so an active generation job
            // cannot produce an archive whose project, segments, and job state come from
            // different database moments.
            val snapshot = database.withTransaction {
                val dao = database.generatorDao()
                GeneratorProjectArchiveSnapshot(
                    project = dao.project(projectId) ?: error("Audiobook project not found."),
                    chapters = dao.chapters(projectId),
                    cast = dao.castMembers(projectId),
                    voices = dao.voiceProfiles(projectId),
                    segments = dao.segments(projectId),
                    jobs = dao.jobs(projectId),
                    events = dao.events(projectId),
                    exports = dao.exports(projectId),
                )
            }
            val project = snapshot.project
            val chapters = snapshot.chapters
            val cast = snapshot.cast
            val voices = snapshot.voices
            val segments = snapshot.segments
            val jobs = snapshot.jobs
            val events = snapshot.events
            val exports = snapshot.exports

            val assets = linkedMapOf<String, File>()
            val source = File(project.sourceEpubPath).canonicalFile
            require(source.isFile) { "The source EPUB is missing. Re-import the original EPUB before exporting a portable project." }
            require(sha256(source).equals(project.sourceFingerprint, ignoreCase = true)) {
                "The source EPUB changed after this project was created. Re-import it to avoid archiving mismatched chapter offsets."
            }
            assets["assets/source.epub"] = source

            segments.forEach { segment ->
                segment.audioPath?.let { relative ->
                    val file = audioStore.resolve(relative)
                    require(file.isFile) { "Generated audio is missing for segment ${segment.id}." }
                    require(segment.audioSha256 != null && sha256(file).equals(segment.audioSha256, ignoreCase = true)) {
                        "Generated audio failed checksum verification for segment ${segment.id}."
                    }
                    assets["assets/audio/${safeRelative(relative)}"] = file
                }
            }
            voices.forEach { voice ->
                voice.referenceAudioPath?.let { relative ->
                    val file = voiceStore.resolve(relative)
                    require(file.isFile && voice.referenceAudioSha256 != null && sha256(file).equals(voice.referenceAudioSha256, ignoreCase = true)) {
                        "Voice reference audio is missing or failed checksum verification for profile ${voice.id}."
                    }
                    assets["assets/voices/${safeRelative(relative)}"] = file
                }
                voice.reusablePromptPath?.let { relative ->
                    val file = voiceStore.resolve(relative)
                    require(file.isFile && voice.reusablePromptSha256 != null && sha256(file).equals(voice.reusablePromptSha256, ignoreCase = true)) {
                        "Reusable voice prompt is missing or failed checksum verification for profile ${voice.id}."
                    }
                    assets["assets/voices/${safeRelative(relative)}"] = file
                }
            }
            exports.forEach { export ->
                val file = File(export.filePath).canonicalFile
                require(file.parentFile == exportRoot.canonicalFile && file.isFile && file.length() == export.bytes &&
                    sha256(file).equals(export.sha256, ignoreCase = true)) {
                    "M4B export is missing, corrupt, or outside private export storage: ${export.id}."
                }
                assets["assets/exports/${safeId(export.id)}.m4b"] = file
            }
            require(assets.size <= MAX_ASSETS) { "Project contains too many files to archive safely." }

            val assetManifest = JSONArray()
            val assetSnapshots = linkedMapOf<String, Triple<Long, String, Long>>()
            var totalBytes = 0L
            assets.forEach { (entry, file) ->
                val size = file.length()
                require(size in 1..MAX_ASSET_BYTES) { "Archive asset exceeds the per-file size limit: $entry" }
                totalBytes = Math.addExact(totalBytes, size)
                require(totalBytes <= MAX_TOTAL_BYTES) { "Project exceeds the portable archive size limit." }
                val hash = sha256(file)
                assetSnapshots[entry] = Triple(size, hash, file.lastModified())
                assetManifest.put(JSONObject()
                    .put("path", entry)
                    .put("bytes", size)
                    .put("sha256", hash))
            }
            require(assetSnapshots.getValue("assets/source.epub").second.equals(project.sourceFingerprint, ignoreCase = true)) {
                "The source EPUB changed while the project archive was being prepared."
            }
            segments.forEach { segment ->
                segment.audioPath?.let { relative ->
                    require(assetSnapshots.getValue("assets/audio/${safeRelative(relative)}").second.equals(segment.audioSha256, ignoreCase = true)) {
                        "Generated audio changed while the project archive was being prepared: ${segment.id}."
                    }
                }
            }
            voices.forEach { voice ->
                voice.referenceAudioPath?.let { relative ->
                    require(assetSnapshots.getValue("assets/voices/${safeRelative(relative)}").second.equals(voice.referenceAudioSha256, ignoreCase = true)) {
                        "Voice reference changed while the project archive was being prepared: ${voice.id}."
                    }
                }
                voice.reusablePromptPath?.let { relative ->
                    require(assetSnapshots.getValue("assets/voices/${safeRelative(relative)}").second.equals(voice.reusablePromptSha256, ignoreCase = true)) {
                        "Reusable voice prompt changed while the project archive was being prepared: ${voice.id}."
                    }
                }
            }
            exports.forEach { export ->
                require(assetSnapshots.getValue("assets/exports/${safeId(export.id)}.m4b").second.equals(export.sha256, ignoreCase = true)) {
                    "M4B export changed while the project archive was being prepared: ${export.id}."
                }
            }

            val projectJson = encodeEntity(project).put("sourceEpubPath", "@asset/source.epub")
            val exportJson = JSONArray()
            exports.forEach { export ->
                exportJson.put(encodeEntity(export).put("filePath", "@asset/exports/${safeId(export.id)}.m4b"))
            }
            val document = JSONObject()
                .put("format", FORMAT)
                .put("schema_version", SCHEMA_VERSION)
                .put("created_at", System.currentTimeMillis())
                .put("project", projectJson)
                .put("chapters", encodeEntities(chapters))
                .put("cast", encodeEntities(cast))
                .put("voices", encodeEntities(voices))
                .put("segments", encodeEntities(segments))
                .put("jobs", encodeEntities(jobs))
                .put("events", encodeEntities(events))
                .put("exports", exportJson)
                .put("assets", assetManifest)
            sanitizeJson(document)

            destination.parentFile?.let { require(it.exists() || it.mkdirs()) }
            val temporary = File(destination.parentFile ?: app.cacheDir, destination.name + ".partial")
            try {
                FileOutputStream(temporary).use { rawOutput ->
                    ZipOutputStream(rawOutput).use { zip ->
                        zip.setLevel(Deflater.BEST_SPEED)
                        zip.putNextEntry(ZipEntry("project.json"))
                        zip.write(document.toString().toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                        assets.forEach { (entry, file) ->
                            val expected = assetSnapshots.getValue(entry)
                            val digest = MessageDigest.getInstance("SHA-256")
                            var copied = 0L
                            zip.putNextEntry(ZipEntry(entry))
                            FileInputStream(file).use { input ->
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    copied = Math.addExact(copied, count.toLong())
                                    require(copied <= expected.first) { "Project asset changed while exporting: $entry" }
                                    digest.update(buffer, 0, count)
                                    zip.write(buffer, 0, count)
                                }
                            }
                            zip.closeEntry()
                            val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            require(copied == expected.first && file.length() == expected.first &&
                                file.lastModified() == expected.third && actualHash == expected.second) {
                                "Project asset changed while exporting; retry when generation is idle: $entry"
                            }
                        }
                        zip.finish()
                        zip.flush()
                        // Publish only after the complete central directory is on durable storage.
                        rawOutput.fd.sync()
                    }
                }
                check(temporary.isFile && temporary.length() > 0 && temporary.renameTo(destination)) {
                    "Could not atomically publish the project archive."
                }
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            GeneratorArchiveResult(project.id, project.title, assets.size, destination.length()).also {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-export-complete", "Project archive exported; projectId=${project.id}; assets=${assets.size}; bytes=${destination.length()}")
            }
            } catch (failure: Exception) {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-export-error", "Project archive export failed; projectId=${projectId}", failure)
                throw failure
            }
        }

    suspend fun import(archive: File): GeneratorArchiveResult = importMutex.withLock {
        withContext(Dispatchers.IO) {
        com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-import-start", "Project archive import started; bytes=${archive.length()}")
        require(archive.isFile && archive.length() in 1..MAX_TOTAL_BYTES) { "Project archive is missing or exceeds the size limit." }
        val staging = File(app.cacheDir, "project-import-${System.nanoTime()}").apply {
            check(mkdirs()) { "Could not create a private import staging folder." }
        }
        val installed = mutableListOf<File>()
        var sourceBlocksProjectId: String? = null
        try {
            val extracted = linkedMapOf<String, File>()
            var total = 0L
            ZipInputStream(FileInputStream(archive)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) {
                        zip.closeEntry()
                        continue
                    }
                    val name = safeEntry(entry.name)
                    require(name == "project.json" || name.startsWith("assets/")) { "Unexpected archive entry: $name" }
                    require(name !in extracted) { "Archive contains a duplicate entry: $name" }
                    val target = File(staging, name).canonicalFile
                    require(target.toPath().startsWith(staging.canonicalFile.toPath())) { "Archive entry escapes the staging folder." }
                    target.parentFile?.let { check(it.exists() || it.mkdirs()) }
                    var size = 0L
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            size += count
                            total = Math.addExact(total, count.toLong())
                            val entryLimit = if (name == "project.json") MAX_METADATA_BYTES.toLong() else MAX_ASSET_BYTES
                            require(size <= entryLimit && total <= MAX_TOTAL_BYTES) {
                                "Archive expands beyond the allowed storage limit."
                            }
                            if (total % DISK_CHECK_INTERVAL < count.toLong()) {
                                require(android.os.StatFs(app.cacheDir.absolutePath).availableBytes > MIN_IMPORT_RESERVE_BYTES) {
                                    "Not enough free storage to safely import this project archive."
                                }
                            }
                            output.write(buffer, 0, count)
                        }
                    }
                    extracted[name] = target
                    zip.closeEntry()
                    require(extracted.size <= MAX_ASSETS + 1) { "Archive contains too many entries." }
                }
            }

            val metadata = extracted["project.json"]?.readText(Charsets.UTF_8)
                ?: error("Project archive has no project.json manifest.")
            require(metadata.toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) { "Project metadata is too large." }
            val document = JSONObject(metadata)
            require(document.optString("format") == FORMAT) { "This is not a ReadAlong audiobook project archive." }
            require(document.optInt("schema_version") == SCHEMA_VERSION) { "This project archive version is not supported by this app." }

            val assetRows = document.optJSONArray("assets") ?: error("Archive asset manifest is missing.")
            val verifiedAssets = linkedMapOf<String, File>()
            for (index in 0 until assetRows.length()) {
                val row = assetRows.getJSONObject(index)
                val path = safeEntry(row.getString("path"))
                require(path.startsWith("assets/") && path !in verifiedAssets) { "Invalid or duplicate asset manifest path." }
                val file = extracted[path] ?: error("Archive is missing asset: $path")
                require(file.length() == row.getLong("bytes")) { "Asset size verification failed: $path" }
                require(sha256(file).equals(row.getString("sha256"), ignoreCase = true)) {
                    "Asset checksum verification failed: $path"
                }
                verifiedAssets[path] = file
            }
            require(verifiedAssets.size == extracted.keys.count { it.startsWith("assets/") }) {
                "Archive contains unlisted asset files."
            }
            require("assets/source.epub" in verifiedAssets) { "Archive does not contain its source EPUB." }

            val projectObject = document.getJSONObject("project")
            val originalProject = decodeEntity(projectObject, GeneratorProjectEntity::class.java)
            require(originalProject.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) { "Invalid project identifier." }
            require(database.generatorDao().project(originalProject.id) == null) {
                "This project already exists on this phone. Export/import does not overwrite existing projects."
            }
            val sourceAsset = verifiedAssets.getValue("assets/source.epub")
            require(sha256(sourceAsset).equals(originalProject.sourceFingerprint, ignoreCase = true)) {
                "The source EPUB does not match the fingerprint saved with this project."
            }
            val projectFile = File(sourceRoot, safeId(originalProject.id) + ".epub")
            installAsset(sourceAsset, projectFile, installed)
            val project = originalProject.copy(
                sourceBookId = null,
                sourceEditionId = null,
                sourceEpubPath = projectFile.absolutePath,
                updatedAt = System.currentTimeMillis(),
            )
            require(android.os.StatFs(app.filesDir.absolutePath).availableBytes >= sourceAsset.length() + SOURCE_REINDEX_RESERVE_BYTES) {
                "Not enough free storage to rebuild the EPUB text index safely. Free more space and retry."
            }
            sourceBlocksProjectId = project.id
            val sourceDao = database.generatorDao()
            sourceDao.clearSourceBlocks(project.id)
            val importJob = currentCoroutineContext()[kotlinx.coroutines.Job]
            EpubParser().parseStreaming(projectFile, { importJob?.ensureActive() }) { batch ->
                sourceDao.putSourceBlocks(batch.map { block ->
                    GeneratorSourceBlockEntity(
                        projectId = project.id,
                        ordinal = block.ordinal,
                        spine = block.spine,
                        href = block.href,
                        text = block.text,
                        kind = block.kind,
                        stylesJson = encodeSourceStyles(block.styles),
                        centered = block.centered,
                    )
                })
            }
            val sourceBlockCount = sourceDao.sourceBlockCount(project.id)
            require(sourceBlockCount > 0 && chaptersSafeEnd(document) == sourceBlockCount) {
                "The source EPUB did not reproduce the chapter ranges stored in this project archive."
            }

            val chapters = decodeEntities(document.optJSONArray("chapters"), GeneratorChapterEntity::class.java)
            val cast = decodeEntities(document.optJSONArray("cast"), GeneratorCastEntity::class.java)
            val voices = decodeEntities(document.optJSONArray("voices"), GeneratorVoiceProfileEntity::class.java)
            val segments = decodeEntities(document.optJSONArray("segments"), GeneratorSegmentEntity::class.java)
            val jobs = decodeEntities(document.optJSONArray("jobs"), GeneratorJobEntity::class.java)
            val events = decodeEntities(document.optJSONArray("events"), GeneratorEventEntity::class.java)
            val exportRows = document.optJSONArray("exports")
            val exports = decodeEntities(exportRows, GeneratorExportEntity::class.java)

            fun validateProjectIds(values: List<String>) {
                require(values.all { it == project.id }) { "Archive contains records belonging to another project." }
            }
            validateProjectIds(chapters.map { it.projectId })
            validateProjectIds(cast.map { it.projectId })
            validateProjectIds(voices.map { it.projectId })
            validateProjectIds(segments.map { it.projectId })
            validateProjectIds(jobs.map { it.projectId })
            validateProjectIds(events.map { it.projectId })
            validateProjectIds(exports.map { it.projectId })
            require(chapters.map { it.id }.distinct().size == chapters.size && chapters.map { it.ordinal }.distinct().size == chapters.size) {
                "Archive contains duplicate chapter IDs or ordinals."
            }
            require(cast.map { it.id }.distinct().size == cast.size) { "Archive contains duplicate cast IDs." }
            require(voices.map { it.id }.distinct().size == voices.size) { "Archive contains duplicate voice profile IDs." }
            require(segments.map { it.id }.distinct().size == segments.size && segments.map { it.stableKey }.distinct().size == segments.size) {
                "Archive contains duplicate segment IDs or stable keys."
            }
            require(jobs.map { it.id }.distinct().size == jobs.size && jobs.map { it.idempotencyKey }.distinct().size == jobs.size) {
                "Archive contains duplicate job IDs or idempotency keys."
            }
            require(events.map { it.id }.distinct().size == events.size && exports.map { it.id }.distinct().size == exports.size) {
                "Archive contains duplicate event or export IDs."
            }
            require(chapters.all { it.ordinal >= 0 && it.sourceStart >= 0 && it.sourceEnd >= it.sourceStart }) {
                "Archive contains invalid chapter offsets."
            }
            val chapterIds = chapters.map { it.id }.toSet()
            val castIds = cast.map { it.id }.toSet()
            val voiceIds = voices.map { it.id }.toSet()
            val segmentIds = segments.map { it.id }.toSet()
            val jobIds = jobs.map { it.id }.toSet()
            require(segments.all { it.chapterId in chapterIds }) { "Archive has segments with missing chapters." }
            require(segments.all { it.speakerId == null || it.speakerId in castIds }) { "Archive has segments with missing cast members." }
            require(segments.all { it.voiceProfileId == null || it.voiceProfileId in voiceIds }) { "Archive has segments with missing voice profiles." }
            require(cast.all { it.voiceProfileId == null || it.voiceProfileId in voiceIds }) { "Archive has cast members with missing voice profiles." }
            require(voices.all { it.castMemberId == null || it.castMemberId in castIds }) { "Archive has voice profiles with missing cast members." }
            require(jobs.all { it.segmentId == null || it.segmentId in segmentIds }) { "Archive has jobs with missing segments." }
            require(events.all { (it.jobId == null || it.jobId in jobIds) && (it.segmentId == null || it.segmentId in segmentIds) }) {
                "Archive has events with missing jobs or segments."
            }
            require(exports.all {
                it.sha256.matches(Regex("[a-fA-F0-9]{64}")) && it.bytes > 0 && it.durationMs > 0 &&
                    it.chapterCount > 0 && it.exportScope in GeneratorM4BExportScope.entries.map { scope -> scope.wireValue }
            }) {
                "Archive contains invalid M4B export metadata."
            }
            require(chapters.sortedBy { it.ordinal }.map { it.ordinal } == chapters.indices.toList()) {
                "Archive chapter order is incomplete or duplicated."
            }
            require(segments.all { it.ordinal >= 0 && it.attemptCount >= 0 }) {
                "Archive contains invalid segment ordering or attempt counts."
            }

            // Every archived asset must be referenced by a real project record. This prevents
            // hidden/untracked files from being smuggled into an otherwise valid project ZIP.
            val referencedAssetPaths = linkedSetOf("assets/source.epub")
            segments.forEach { segment ->
                segment.audioPath?.let { referencedAssetPaths += "assets/audio/${safeRelative(it)}" }
            }
            voices.forEach { voice ->
                voice.referenceAudioPath?.let { referencedAssetPaths += "assets/voices/${safeRelative(it)}" }
                voice.reusablePromptPath?.let { referencedAssetPaths += "assets/voices/${safeRelative(it)}" }
            }
            exports.forEach { export ->
                referencedAssetPaths += "assets/exports/${safeId(export.id)}.m4b"
            }
            require(verifiedAssets.keys == referencedAssetPaths) {
                "Archive contains missing or unreferenced project assets."
            }

            val projectSegmentIds = segments.map { it.id }.toSet()
            exports.forEach { export ->
                val exportedIds = runCatching { JSONArray(export.segmentIdsJson) }.getOrElse {
                    error("Archive contains an invalid M4B segment manifest.")
                }
                val ids = (0 until exportedIds.length()).map { exportedIds.getString(it) }
                require(ids.distinct().size == ids.size && (ids.isEmpty() || ids.all { it in projectSegmentIds })) {
                    "M4B export references segments that are missing from this project."
                }
            }

            segments.forEach { segment ->
                segment.audioPath?.let { relative ->
                    val path = "assets/audio/${safeRelative(relative)}"
                    val sourceFile = verifiedAssets[path] ?: error("Archive is missing audio for segment ${segment.id}.")
                    require(segment.audioSha256 != null && sha256(sourceFile).equals(segment.audioSha256, ignoreCase = true)) {
                        "Segment audio checksum does not match its database record: ${segment.id}."
                    }
                    installAsset(sourceFile, File(audioRoot, safeRelative(relative)), installed)
                }
            }
            voices.forEach { voice ->
                voice.referenceAudioPath?.let { relative ->
                    val path = "assets/voices/${safeRelative(relative)}"
                    val sourceFile = verifiedAssets[path] ?: error("Archive is missing voice reference for profile ${voice.id}.")
                    require(voice.referenceAudioSha256 != null && sha256(sourceFile).equals(voice.referenceAudioSha256, ignoreCase = true)) {
                        "Voice reference checksum does not match its database record: ${voice.id}."
                    }
                    installAsset(sourceFile, File(voiceRoot, safeRelative(relative)), installed)
                }
                voice.reusablePromptPath?.let { relative ->
                    val path = "assets/voices/${safeRelative(relative)}"
                    val sourceFile = verifiedAssets[path] ?: error("Archive is missing reusable voice prompt for profile ${voice.id}.")
                    require(voice.reusablePromptSha256 != null && sha256(sourceFile).equals(voice.reusablePromptSha256, ignoreCase = true)) {
                        "Reusable voice prompt checksum does not match its database record: ${voice.id}."
                    }
                    installAsset(sourceFile, File(voiceRoot, safeRelative(relative)), installed)
                }
            }
            val importedExports = exports.map { export ->
                val path = "assets/exports/${safeId(export.id)}.m4b"
                val sourceFile = verifiedAssets[path] ?: error("Archive is missing M4B export ${export.id}.")
                require(sha256(sourceFile).equals(export.sha256, ignoreCase = true) && sourceFile.length() == export.bytes) {
                    "M4B export checksum does not match its database record: ${export.id}."
                }
                val destination = File(exportRoot, "${safeId(export.id)}.m4b")
                installAsset(sourceFile, destination, installed)
                export.copy(filePath = destination.absolutePath)
            }

            database.withTransaction {
                val dao = database.generatorDao()
                require(dao.project(project.id) == null) { "This project was imported by another operation." }
                dao.importProject(project)
                if (chapters.isNotEmpty()) dao.importChapters(chapters)
                if (cast.isNotEmpty()) dao.importCast(cast)
                if (voices.isNotEmpty()) dao.importVoiceProfiles(voices)
                if (segments.isNotEmpty()) dao.importSegments(segments)
                if (jobs.isNotEmpty()) dao.importJobs(jobs)
                if (events.isNotEmpty()) dao.importEvents(events)
                if (importedExports.isNotEmpty()) dao.importExports(importedExports)
            }
            GeneratorArchiveResult(project.id, project.title, verifiedAssets.size, archive.length()).also {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-import-complete", "Project archive imported; projectId=${project.id}; assets=${verifiedAssets.size}; bytes=${archive.length()}")
            }
        } catch (failure: Exception) {
            com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-import-error", "Project archive import failed", failure)
            sourceBlocksProjectId?.let { projectId ->
                runCatching { database.generatorDao().clearSourceBlocks(projectId) }
            }
            installed.asReversed().forEach { runCatching { it.delete() } }
            throw failure
        } finally {
            staging.deleteRecursively()
        }
        }
    }

    private fun encodeSourceStyles(styles: List<EpubTextStyle>): String = JSONArray().apply {
        styles.forEach { style ->
            put(JSONObject().apply {
                put("start", style.start)
                put("end", style.end)
                put("bold", style.bold)
                put("italic", style.italic)
                put("underline", style.underline)
                style.fontFamily?.let { put("fontFamily", it) }
            })
        }
    }.toString()

    private fun chaptersSafeEnd(document: JSONObject): Int {
        val chapters = document.optJSONArray("chapters") ?: return 0
        var maximum = 0
        for (index in 0 until chapters.length()) {
            val chapter = chapters.optJSONObject(index) ?: continue
            maximum = maxOf(maximum, chapter.optInt("sourceEnd", 0))
        }
        return maximum
    }

    private fun installAsset(source: File, destination: File, installed: MutableList<File>) {
        require(destination.canonicalFile.toPath().startsWith(app.filesDir.canonicalFile.toPath())) {
            "Asset destination is outside app-private storage."
        }
        check(destination.parentFile?.let { it.exists() || it.mkdirs() } == true) {
            "Could not create project asset directory."
        }
        if (destination.exists()) {
            require(destination.length() == source.length() && sha256(destination) == sha256(source)) {
                "Refusing to overwrite an existing project asset."
            }
            return
        }
        val temporary = File(destination.parentFile, destination.name + ".partial")
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output, 128 * 1024)
                    output.fd.sync()
                }
            }
            check(temporary.renameTo(destination)) { "Could not publish imported asset." }
            installed += destination
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun encodeEntities(values: List<Any>) = JSONArray().apply { values.forEach { put(encodeEntity(it)) } }

    /**
     * Keep archive field order explicit. Reflection order is not a serialization contract, and the
     * archive must remain readable across Android/R8 builds and future app versions.
     */
    private fun archiveFields(type: Class<*>): List<java.lang.reflect.Field> {
        val names = when (type) {
            GeneratorProjectEntity::class.java -> listOf("id", "title", "sourceFingerprint", "sourceEpubPath", "sourceBookId", "sourceEditionId", "createdAt", "updatedAt", "status", "schemaVersion")
            GeneratorChapterEntity::class.java -> listOf("id", "projectId", "ordinal", "title", "sourceStart", "sourceEnd", "analysisJson", "status")
            GeneratorCastEntity::class.java -> listOf("id", "projectId", "displayName", "identityKind", "genderPresentation", "voiceProfileId", "notes", "analysisEvidence", "analysisConfidence", "aliasesJson", "identityLocked", "castRole", "createdAt", "updatedAt")
            GeneratorVoiceProfileEntity::class.java -> listOf("id", "projectId", "castMemberId", "designPrompt", "referenceAudioPath", "referenceAudioSha256", "referenceTranscript", "reusablePromptPath", "reusablePromptSha256", "provider", "modelVersion", "fingerprint", "status", "createdAt", "updatedAt")
            GeneratorSegmentEntity::class.java -> listOf("id", "projectId", "chapterId", "stableKey", "ordinal", "sourceText", "speakerId", "voiceProfileId", "audioPath", "audioSha256", "alignmentJson", "status", "attemptCount", "updatedAt")
            GeneratorJobEntity::class.java -> listOf("id", "projectId", "segmentId", "operation", "idempotencyKey", "remoteRunId", "status", "lastError", "createdAt", "updatedAt")
            GeneratorEventEntity::class.java -> listOf("id", "projectId", "jobId", "segmentId", "level", "eventType", "message", "detailsJson", "createdAt")
            GeneratorExportEntity::class.java -> listOf("id", "projectId", "filePath", "sha256", "bytes", "durationMs", "chapterCount", "createdAt", "exportScope", "segmentIdsJson")
            else -> error("Unsupported portable project record: ${type.simpleName}.")
        }
        val fields = type.declaredFields.filterNot {
            java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic
        }
        require(fields.size == names.size && fields.map { it.name }.toSet() == names.toSet()) {
            "Portable archive schema changed for ${type.simpleName}; add an explicit versioned field mapping."
        }
        return names.map { name -> fields.single { it.name == name } }
    }

    private fun encodeEntity(value: Any): JSONObject = JSONObject().apply {
        archiveFields(value.javaClass).forEach { field ->
            field.isAccessible = true
            put(field.name, field.get(value) ?: JSONObject.NULL)
        }
    }

    private fun <T : Any> decodeEntities(array: JSONArray?, type: Class<T>): List<T> =
        (0 until (array?.length() ?: 0)).map { decodeEntity(array!!.getJSONObject(it), type) }

    private fun <T : Any> decodeEntity(json: JSONObject, type: Class<T>): T {
        val fields = archiveFields(type)
        val parameterTypes = fields.map { it.type }.toTypedArray()
        val constructor = type.declaredConstructors.firstOrNull { it.parameterTypes.contentEquals(parameterTypes) }
            ?: error("Unsupported archive record schema: ${type.simpleName}.")
        val arguments = fields.map { field ->
            if (!json.has(field.name) && type == GeneratorExportEntity::class.java) {
                when (field.name) {
                    "exportScope" -> "FULL"
                    "segmentIdsJson" -> "[]"
                    else -> null
                }
            } else if (json.isNull(field.name)) {
                null
            } else when (field.type) {
                String::class.java -> json.getString(field.name)
                java.lang.Long.TYPE, java.lang.Long::class.java -> json.getLong(field.name)
                java.lang.Integer.TYPE, java.lang.Integer::class.java -> json.getInt(field.name)
                java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> json.getBoolean(field.name)
                java.lang.Double.TYPE, java.lang.Double::class.java -> json.getDouble(field.name)
                java.lang.Float.TYPE, java.lang.Float::class.java -> json.getDouble(field.name).toFloat()
                else -> error("Unsupported field type in archive: ${field.type.name}.")
            }
        }.toTypedArray()
        constructor.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return constructor.newInstance(*arguments) as T
    }

    /** Redact diagnostic strings only; never rewrite book text, dialogue quotes, or analysis evidence. */
    private fun sanitizeJson(document: JSONObject) {
        val jobs = document.optJSONArray("jobs") ?: JSONArray()
        for (index in 0 until jobs.length()) {
            val job = jobs.optJSONObject(index) ?: continue
            if (!job.isNull("lastError")) {
                job.put("lastError", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(job.optString("lastError")))
            }
        }
        val events = document.optJSONArray("events") ?: JSONArray()
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            event.put("message", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(event.optString("message")))
            if (!event.isNull("detailsJson")) {
                event.put("detailsJson", com.example.readalong.data.diagnostics.CrashDiagnostics.redactPortable(event.optString("detailsJson")))
            }
        }
    }

    private fun safeEntry(value: String): String {
        require(value.isNotBlank() && !value.startsWith('/') && !value.contains('\\') &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." } &&
            value.matches(Regex("[A-Za-z0-9._/-]{1,512}"))) { "Unsafe archive path." }
        return value
    }

    private fun safeRelative(value: String): String {
        require(value.isNotBlank() && !value.startsWith('/') && !value.contains('\\') &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." } &&
            value.matches(Regex("[A-Za-z0-9._/-]{1,256}"))) { "Unsafe project-relative asset path." }
        return value
    }

    private fun safeId(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) { "Invalid asset identifier." }
        return value
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        const val FORMAT = "readalong-audiobook-project"
        const val SCHEMA_VERSION = 1
        private const val MAX_ASSETS = 20_000
        private const val MAX_ASSET_BYTES = 4L * 1024 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
        private const val MAX_METADATA_BYTES = 128 * 1024 * 1024
        private const val DISK_CHECK_INTERVAL = 8L * 1024 * 1024
        private const val MIN_IMPORT_RESERVE_BYTES = 256L * 1024 * 1024
        private const val SOURCE_REINDEX_RESERVE_BYTES = 512L * 1024 * 1024
    }
}
