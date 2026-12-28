package com.example.readalong.data.generator

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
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
            var sourceAudioTemp: File? = null
            try {
            val dao = database.generatorDao()
            val project = dao.project(projectId) ?: error("Audiobook project not found.")
            val cast = dao.castMembers(projectId)
            val voices = dao.voiceProfiles(projectId)
            val jobs = dao.jobs(projectId)
            val events = dao.events(projectId)
            val exports = dao.exports(projectId)
            val diarizationState = dao.diarizationState(projectId)
            val chaptersJson = JSONArray()
            val segmentsJson = JSONArray()
            val sourceSpeakerTurnsJson = JSONArray()
            val sourceTranscriptsJson = JSONArray()
            val assets = linkedMapOf<String, File>()
            val source = File(project.sourceEpubPath).canonicalFile
            require(source.isFile) { "The source EPUB is missing. Re-import the original EPUB before exporting a portable project." }
            require(sha256(source).equals(project.sourceFingerprint, ignoreCase = true)) {
                "The source EPUB changed after this project was created. Re-import it to avoid archiving mismatched chapter offsets."
            }
            assets["assets/source.epub"] = source
            val sourceAudioAssetPath = diarizationState?.audioUri?.takeIf { it.isNotBlank() }?.let { rawUri ->
                val uri = Uri.parse(rawUri)
                val displayName = runCatching {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment.orEmpty() }
                val extension = displayName.substringAfterLast('.', "").lowercase()
                    .takeIf { it in setOf("m4b", "m4a", "mp3", "aac", "wav", "ogg", "flac", "opus") }
                    ?.let { ".$it" } ?: ".audio"
                val temporaryAudio = File(app.cacheDir, "portable-source-audio-${System.nanoTime()}$extension")
                sourceAudioTemp = temporaryAudio
                val input = if (uri.scheme == "file") {
                    uri.path?.let { FileInputStream(File(it)) }
                } else {
                    app.contentResolver.openInputStream(uri)
                } ?: error("The source audiobook is no longer accessible. Re-select it before exporting this portable project.")
                input.use { sourceInput ->
                    FileOutputStream(temporaryAudio).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var copied = 0L
                        while (true) {
                            val count = sourceInput.read(buffer)
                            if (count < 0) break
                            copied = Math.addExact(copied, count.toLong())
                            require(copied <= MAX_ASSET_BYTES) { "The source audiobook exceeds the portable project asset limit." }
                            output.write(buffer, 0, count)
                        }
                        output.flush()
                        output.fd.sync()
                        require(copied > 0L) { "The source audiobook is empty." }
                    }
                }
                "assets/source-audio/source-audiobook$extension".also { assets[it] = temporaryAudio }
            }

            // Walk chapters and their segments in bounded database pages. This avoids
            // holding the entire 10k-chapter book and all segment entities in memory.
            var chapterOffset = 0
            while (chapterOffset < sourceChapterCount) {
                val chapterPage = dao.chapterPage(projectId, chapterOffset, GeneratorRepository.DEFAULT_PAGE_SIZE)
                require(chapterPage.isNotEmpty()) { "Chapter paging ended before the project archive was complete." }
                chapterPage.forEach { chapter ->
                    chaptersJson.put(encodeEntity(chapter))
                    val segmentCount = dao.chapterSegmentCount(projectId, chapter.id)
                    var segmentOffset = 0
                    while (segmentOffset < segmentCount) {
                        val page = dao.chapterSegmentPage(
                            projectId, chapter.id, segmentOffset, GeneratorRepository.DEFAULT_PAGE_SIZE,
                        )
                        require(page.isNotEmpty()) { "Segment paging ended before the project archive was complete." }
                        page.forEach { segment ->
                            segmentsJson.put(encodeEntity(segment))
                            segment.audioPath?.let { relative ->
                                val file = audioStore.resolve(relative)
                                require(file.isFile) { "Generated audio is missing for segment ${segment.id}." }
                                require(segment.audioSha256 != null && sha256(file).equals(segment.audioSha256, ignoreCase = true)) {
                                    "Generated audio failed checksum verification for segment ${segment.id}."
                                }
                                assets["assets/audio/${safeRelative(relative)}"] = file
                            }
                        }
                        segmentOffset += page.size
                    }
                }
                chapterOffset += chapterPage.size
            }
            var turnOffset = 0
            val turnCount = dao.sourceSpeakerTurnCount(projectId)
            while (turnOffset < turnCount) {
                val page = dao.sourceSpeakerTurnPage(projectId, turnOffset, GeneratorRepository.DEFAULT_PAGE_SIZE)
                require(page.isNotEmpty()) { "Source speaker-turn paging ended unexpectedly." }
                page.forEach { sourceSpeakerTurnsJson.put(encodeEntity(it)) }
                turnOffset += page.size
            }
            var transcriptOffset = 0
            val transcriptCount = dao.sourceTranscriptCount(projectId)
            while (transcriptOffset < transcriptCount) {
                val page = dao.sourceTranscriptPage(projectId, transcriptOffset, GeneratorRepository.DEFAULT_PAGE_SIZE)
                require(page.isNotEmpty()) { "Source transcript paging ended unexpectedly." }
                page.forEach { sourceTranscriptsJson.put(encodeEntity(it)) }
                transcriptOffset += page.size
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
                val exportId = safeId(export.id)
                assets["assets/exports/$exportId.m4b"] = file
                val timings = File(exportRoot, "$exportId.timings.json")
                if (timings.isFile) {
                    require(timings.length() in 2L..MAX_ASSET_BYTES) {
                        "Word-timing manifest exceeds the portable archive asset limit: $exportId."
                    }
                    assets["assets/exports/$exportId.timings.json"] = timings
                }
            }
            require(assets.size <= MAX_ASSETS) { "Project contains too many files to archive safely." }

            val assetManifest = JSONArray()
            var totalBytes = 0L
            assets.forEach { (entry, file) ->
                val size = file.length()
                require(size in 1..MAX_ASSET_BYTES) { "Archive asset exceeds the per-file size limit: $entry" }
                totalBytes = Math.addExact(totalBytes, size)
                require(totalBytes <= MAX_TOTAL_BYTES) { "Project exceeds the portable archive size limit." }
                assetManifest.put(JSONObject()
                    .put("path", entry)
                    .put("bytes", size)
                    .put("sha256", sha256(file)))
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
                .put("chapters", chaptersJson)
                .put("cast", encodeEntities(cast))
                .put("voices", encodeEntities(voices))
                .put("segments", segmentsJson)
                .put("jobs", encodeEntities(jobs))
                .put("events", encodeEntities(events))
                .put("exports", exportJson)
                .put("source_audio", sourceAudioAssetPath ?: JSONObject.NULL)
                .put("diarization_state", diarizationState?.let {
                    encodeEntity(it.copy(
                        audioUri = sourceAudioAssetPath?.let { path -> "@asset/$path" }.orEmpty(),
                        status = if (sourceAudioAssetPath == null) "needs_audio" else it.status,
                    ))
                } ?: JSONObject.NULL)
                .put("source_speaker_turns", sourceSpeakerTurnsJson)
                .put("source_transcripts", sourceTranscriptsJson)
                .put("assets", assetManifest)
            sanitizeJson(document)

            destination.parentFile?.let { require(it.exists() || it.mkdirs()) }
            val temporary = File(destination.parentFile ?: app.cacheDir, destination.name + ".partial")
            try {
                ZipOutputStream(FileOutputStream(temporary)).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    zip.putNextEntry(ZipEntry("project.json"))
                    zip.write(document.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    assets.forEach { (entry, file) ->
                        zip.putNextEntry(ZipEntry(entry))
                        FileInputStream(file).use { input -> input.copyTo(zip, 128 * 1024) }
                        zip.closeEntry()
                    }
                }
                check(temporary.renameTo(destination)) { "Could not atomically publish the project archive." }
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            sourceAudioTemp?.delete()
            GeneratorArchiveResult(project.id, project.title, assets.size, destination.length()).also {
                com.example.readalong.data.diagnostics.DebugLog.record(app, "project-archive-export-complete", "Project archive exported; projectId=${project.id}; assets=${assets.size}; bytes=${destination.length()}")
            }
            } catch (failure: Exception) {
                sourceAudioTemp?.delete()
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
            val segmentRows = document.optJSONArray("segments") ?: error("Archive has no segment list.")
            val jobs = decodeEntities(document.optJSONArray("jobs"), GeneratorJobEntity::class.java)
            val events = decodeEntities(document.optJSONArray("events"), GeneratorEventEntity::class.java)
            val exportRows = document.optJSONArray("exports")
            val exports = decodeEntities(exportRows, GeneratorExportEntity::class.java)
            val sourceAudioAssetPath = (document.opt("source_audio") as? String)?.takeIf { it.isNotBlank() }
            val importedSourceAudioUri = sourceAudioAssetPath?.let { rawPath ->
                val safePath = safeEntry(rawPath)
                require(safePath.startsWith("assets/source-audio/")) { "Archive source-audio path is invalid." }
                val sourceAudioFile = verifiedAssets[safePath] ?: error("Archive source audiobook is missing.")
                val extension = File(safePath).extension.lowercase().takeIf {
                    it in setOf("m4b", "m4a", "mp3", "aac", "wav", "ogg", "flac", "opus")
                }?.let { ".$it" } ?: ".audio"
                val destination = File(app.filesDir, "generator/source-audio/imported-${safeId(originalProject.id)}$extension")
                installAsset(sourceAudioFile, destination, installed)
                FileProvider.getUriForFile(app, "${app.packageName}.files", destination).toString()
            }
            val diarizationState = document.optJSONObject("diarization_state")
                ?.let { decodeEntity(it, GeneratorDiarizationStateEntity::class.java) }
                ?.copy(
                    audioUri = importedSourceAudioUri.orEmpty(),
                    status = when {
                        importedSourceAudioUri == null -> "needs_audio"
                        status == "running" -> "paused"
                        else -> status
                    },
                )
            val sourceSpeakerTurns = decodeEntities(
                document.optJSONArray("source_speaker_turns"),
                GeneratorSourceSpeakerTurnEntity::class.java,
            )
            val sourceTranscripts = decodeEntities(
                document.optJSONArray("source_transcripts"),
                GeneratorSourceTranscriptEntity::class.java,
            )

            fun validateProjectIds(values: List<String>) {
                require(values.all { it == project.id }) { "Archive contains records belonging to another project." }
            }
            validateProjectIds(chapters.map { it.projectId })
            validateProjectIds(cast.map { it.projectId })
            validateProjectIds(voices.map { it.projectId })
            val segmentIds = HashSet<String>(segmentRows.length())
            val segmentStableKeys = HashSet<String>(segmentRows.length())
            for (index in 0 until segmentRows.length()) {
                val segment = decodeEntity(segmentRows.getJSONObject(index), GeneratorSegmentEntity::class.java)
                require(segment.projectId == project.id) { "Archive contains records belonging to another project." }
                require(segment.id.isNotBlank() && segmentIds.add(segment.id) &&
                    segment.stableKey.isNotBlank() && segmentStableKeys.add(segment.stableKey)) {
                    "Archive contains duplicate segment IDs or stable keys."
                }
                require(segment.chapterId in chapterIds) { "Archive has segments with missing chapters." }
                require(segment.speakerId == null || segment.speakerId in castIds) {
                    "Archive has segments with missing cast members."
                }
                require(segment.voiceProfileId == null || segment.voiceProfileId in voiceIds) {
                    "Archive has segments with missing voice profiles."
                }
            }
            validateProjectIds(jobs.map { it.projectId })
            validateProjectIds(events.map { it.projectId })
            validateProjectIds(exports.map { it.projectId })
            val chapterIds = chapters.map { it.id }.toSet()
            val castIds = cast.map { it.id }.toSet()
            val voiceIds = voices.map { it.id }.toSet()
            diarizationState?.let { require(it.projectId == project.id) { "Diarization checkpoint belongs to another project." } }
            validateProjectIds(sourceSpeakerTurns.map { it.projectId })
            validateProjectIds(sourceTranscripts.map { it.projectId })
            require(sourceTranscripts.map { it.id }.distinct().size == sourceTranscripts.size &&
                sourceTranscripts.all { it.startMs >= 0L && it.endMs > it.startMs && it.text.isNotBlank() &&
                    it.text.length <= 20_000 && it.wordsJson.length <= 1_000_000 &&
                    (it.confidence == null || it.confidence.isFinite() && it.confidence in 0.0..1.0) &&
                    (diarizationState == null || it.endMs <= diarizationState.durationMs) }) {
                "Archive contains invalid or duplicate source transcript passages."
            }
            require(diarizationState != null || sourceSpeakerTurns.isEmpty()) {
                "Archive contains diarization turns without their processing checkpoint."
            }
            if (diarizationState != null) {
                require(diarizationState.audioUri.isBlank() && diarizationState.durationMs > 0 &&
                    diarizationState.status == "needs_audio" &&
                    (diarizationState.checkpointJson == null || diarizationState.checkpointJson.length <= 1_000_000)) {
                    "Archive contains an invalid or non-portable diarization checkpoint."
                }
                diarizationState.checkpointJson?.let { checkpoint ->
                    val root = JSONObject(checkpoint)
                    val hasDiarization = root.optLong("cursor_ms", -1L) in 0..(diarizationState.durationMs + 30_000L) &&
                        root.optString("clusterer").isNotBlank() && runCatching { JSONObject(root.optString("clusterer")) }.isSuccess
                    val hasTranscription = root.optLong("transcription_cursor_ms", -1L) in 0..diarizationState.durationMs
                    require(root.optInt("schema_version") == 1 && (hasDiarization || hasTranscription)) {
                        "Archive contains an invalid speaker-clustering checkpoint."
                    }
                }
            }
            require(sourceSpeakerTurns.map { it.id }.distinct().size == sourceSpeakerTurns.size &&
                sourceSpeakerTurns.map { it.stableKey }.distinct().size == sourceSpeakerTurns.size) {
                "Archive contains duplicate source speaker turns."
            }
            sourceSpeakerTurns.forEach { turn ->
                require(turn.speakerId.matches(Regex("speaker-[0-9]{4,}")) &&
                    turn.stableKey == "${turn.speakerId}:${turn.startMs}:${turn.endMs}" &&
                    turn.startMs >= 0 && turn.endMs > turn.startMs &&
                    turn.confidence.isFinite() && turn.confidence in 0.0..1.0 &&
                    turn.similarity.isFinite() && turn.similarity in -1.0..1.0 &&
                    diarizationState != null && turn.endMs <= diarizationState.durationMs) {
                    "Archive contains an invalid source speaker turn."
                }
            }
            require(chapters.map { it.id }.distinct().size == chapters.size && chapters.map { it.ordinal }.distinct().size == chapters.size) {
                "Archive contains duplicate chapter IDs or ordinals."
            }
            require(cast.map { it.id }.distinct().size == cast.size) { "Archive contains duplicate cast IDs." }
            require(voices.map { it.id }.distinct().size == voices.size) { "Archive contains duplicate voice profile IDs." }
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
            val projectSegmentIds = segmentIds
            exports.forEach { export ->
                val exportedIds = runCatching { JSONArray(export.segmentIdsJson) }.getOrElse {
                    error("Archive contains an invalid M4B segment manifest.")
                }
                val ids = (0 until exportedIds.length()).map { exportedIds.getString(it) }
                require(ids.distinct().size == ids.size && (ids.isEmpty() || ids.all { it in projectSegmentIds })) {
                    "M4B export references segments that are missing from this project."
                }
            }

            for (index in 0 until segmentRows.length()) {
                val segment = decodeEntity(segmentRows.getJSONObject(index), GeneratorSegmentEntity::class.java)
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
                val exportId = safeId(export.id)
                val path = "assets/exports/$exportId.m4b"
                val sourceFile = verifiedAssets[path] ?: error("Archive is missing M4B export ${export.id}.")
                require(sha256(sourceFile).equals(export.sha256, ignoreCase = true) && sourceFile.length() == export.bytes) {
                    "M4B export checksum does not match its database record: ${export.id}."
                }
                val destination = File(exportRoot, "$exportId.m4b")
                installAsset(sourceFile, destination, installed)
                verifiedAssets["assets/exports/$exportId.timings.json"]?.let { timingSource ->
                    require(timingSource.length() in 2L..MAX_ASSET_BYTES) {
                        "Imported word-timing manifest exceeds the supported size."
                    }
                    installAsset(timingSource, File(exportRoot, "$exportId.timings.json"), installed)
                }
                export.copy(filePath = destination.absolutePath)
            }

            database.withTransaction {
                val dao = database.generatorDao()
                require(dao.project(project.id) == null) { "This project was imported by another operation." }
                dao.importProject(project)
                if (chapters.isNotEmpty()) dao.importChapters(chapters)
                if (cast.isNotEmpty()) dao.importCast(cast)
                if (voices.isNotEmpty()) dao.importVoiceProfiles(voices)
                var segmentOffset = 0
                while (segmentOffset < segmentRows.length()) {
                    val end = minOf(segmentRows.length(), segmentOffset + IMPORT_BATCH_SIZE)
                    val batch = (segmentOffset until end).map { index ->
                        decodeEntity(segmentRows.getJSONObject(index), GeneratorSegmentEntity::class.java)
                    }
                    if (batch.isNotEmpty()) dao.importSegments(batch)
                    segmentOffset = end
                }
                if (jobs.isNotEmpty()) dao.importJobs(jobs)
                if (events.isNotEmpty()) dao.importEvents(events)
                if (importedExports.isNotEmpty()) dao.importExports(importedExports)
                diarizationState?.let { dao.importDiarizationState(it) }
                if (sourceSpeakerTurns.isNotEmpty()) dao.importSourceSpeakerTurns(sourceSpeakerTurns)
                if (sourceTranscripts.isNotEmpty()) dao.importSourceTranscripts(sourceTranscripts)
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
            GeneratorDiarizationStateEntity::class.java -> listOf("projectId", "audioUri", "durationMs", "checkpointJson", "status", "updatedAt")
            GeneratorSourceSpeakerTurnEntity::class.java -> listOf("id", "projectId", "stableKey", "speakerId", "startMs", "endMs", "confidence", "similarity", "updatedAt")
            GeneratorSourceTranscriptEntity::class.java -> listOf("id", "projectId", "startMs", "endMs", "text", "confidence", "speakerId", "wordsJson", "updatedAt")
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
        private const val MAX_ASSETS = 250_000
        private const val MAX_ASSET_BYTES = 4L * 1024 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
        private const val MAX_METADATA_BYTES = 512 * 1024 * 1024
        private const val DISK_CHECK_INTERVAL = 8L * 1024 * 1024
        private const val MIN_IMPORT_RESERVE_BYTES = 256L * 1024 * 1024
        private const val SOURCE_REINDEX_RESERVE_BYTES = 512L * 1024 * 1024
        private const val IMPORT_BATCH_SIZE = 500
    }
}
