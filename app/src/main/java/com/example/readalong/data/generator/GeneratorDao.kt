package com.example.readalong.data.generator

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface GeneratorDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putProject(value: GeneratorProjectEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertChapterIfAbsent(value: GeneratorChapterEntity): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertChaptersIfAbsent(values: List<GeneratorChapterEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putChapter(value: GeneratorChapterEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putCastMember(value: GeneratorCastEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putVoiceProfile(value: GeneratorVoiceProfileEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertSegmentIfAbsent(value: GeneratorSegmentEntity): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertSegmentsIfAbsent(values: List<GeneratorSegmentEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSegment(value: GeneratorSegmentEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertJobIfAbsent(value: GeneratorJobEntity): Long
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putJob(value: GeneratorJobEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun appendEvent(value: GeneratorEventEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putExport(value: GeneratorExportEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDiarizationState(value: GeneratorDiarizationStateEntity)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSourceTranscripts(values: List<GeneratorSourceTranscriptEntity>)
    @Query("SELECT COUNT(*) FROM generator_source_transcripts WHERE projectId = :projectId") suspend fun sourceTranscriptCount(projectId: String): Int
    @Query("SELECT MAX(endMs) FROM generator_source_transcripts WHERE projectId = :projectId") suspend fun sourceTranscriptMaxEnd(projectId: String): Long?
    @Query("SELECT * FROM generator_source_transcripts WHERE projectId = :projectId ORDER BY startMs LIMIT :limit OFFSET :offset") suspend fun sourceTranscriptPage(projectId: String, offset: Int, limit: Int): List<GeneratorSourceTranscriptEntity>
    @Query("SELECT COUNT(*) FROM generator_source_speaker_turns WHERE projectId = :projectId") suspend fun sourceSpeakerTurnCount(projectId: String): Int
    @Query("SELECT DISTINCT speakerId FROM generator_source_speaker_turns WHERE projectId = :projectId") suspend fun sourceSpeakerIds(projectId: String): List<String>
    @Query("SELECT speakerId, SUM(endMs - startMs) AS durationMs FROM generator_source_speaker_turns WHERE projectId = :projectId GROUP BY speakerId ORDER BY durationMs DESC") suspend fun sourceSpeakerDurations(projectId: String): List<GeneratorSpeakerDurationRow>
    @Query("SELECT * FROM generator_source_transcripts WHERE projectId = :projectId AND speakerId = :speakerId AND confidence >= :minimumConfidence AND endMs - startMs BETWEEN 3000 AND 15000 AND LENGTH(text) BETWEEN 20 AND 500 ORDER BY confidence DESC LIMIT :limit") suspend fun bestSourceTranscriptsForSpeaker(projectId: String, speakerId: String, minimumConfidence: Double, limit: Int): List<GeneratorSourceTranscriptEntity>
    @Query("SELECT * FROM generator_source_transcripts WHERE projectId = :projectId ORDER BY startMs") suspend fun sourceTranscripts(projectId: String): List<GeneratorSourceTranscriptEntity>
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importSourceTranscripts(values: List<GeneratorSourceTranscriptEntity>)
    @Query("DELETE FROM generator_source_transcripts WHERE projectId = :projectId") suspend fun clearSourceTranscripts(projectId: String)
    @Query("SELECT * FROM generator_diarization_state WHERE projectId = :projectId LIMIT 1")
    suspend fun diarizationState(projectId: String): GeneratorDiarizationStateEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSourceSpeakerTurns(values: List<GeneratorSourceSpeakerTurnEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importDiarizationState(value: GeneratorDiarizationStateEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importSourceSpeakerTurns(values: List<GeneratorSourceSpeakerTurnEntity>)
    @Query("SELECT * FROM generator_source_speaker_turns WHERE projectId = :projectId AND startMs < :endMs AND endMs > :startMs ORDER BY startMs, endMs")
    suspend fun sourceSpeakerTurnsForRange(projectId: String, startMs: Long, endMs: Long): List<GeneratorSourceSpeakerTurnEntity>
    @Query("SELECT * FROM generator_source_speaker_turns WHERE projectId = :projectId ORDER BY startMs, endMs")
    suspend fun sourceSpeakerTurns(projectId: String): List<GeneratorSourceSpeakerTurnEntity>
    @Query("SELECT * FROM generator_source_speaker_turns WHERE projectId = :projectId ORDER BY startMs, endMs LIMIT :limit OFFSET :offset")
    suspend fun sourceSpeakerTurnPage(projectId: String, offset: Int, limit: Int): List<GeneratorSourceSpeakerTurnEntity>
    @Query("DELETE FROM generator_source_speaker_turns WHERE projectId = :projectId")
    suspend fun clearSourceSpeakerTurns(projectId: String)

    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importProject(value: GeneratorProjectEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importChapters(values: List<GeneratorChapterEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importCast(values: List<GeneratorCastEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importVoiceProfiles(values: List<GeneratorVoiceProfileEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importSegments(values: List<GeneratorSegmentEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importJobs(values: List<GeneratorJobEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importEvents(values: List<GeneratorEventEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun importExports(values: List<GeneratorExportEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSourceBlocks(values: List<GeneratorSourceBlockEntity>)
    @Query("SELECT * FROM generator_source_blocks WHERE projectId = :projectId ORDER BY ordinal LIMIT :limit OFFSET :offset")
    suspend fun sourceBlockPage(projectId: String, offset: Int, limit: Int): List<GeneratorSourceBlockEntity>
    @Query("SELECT COUNT(*) FROM generator_source_blocks WHERE projectId = :projectId")
    suspend fun sourceBlockCount(projectId: String): Int
    @Query("DELETE FROM generator_source_blocks WHERE projectId = :projectId")
    suspend fun clearSourceBlocks(projectId: String)

    @Query("SELECT * FROM generator_projects ORDER BY updatedAt DESC")
    fun observeProjects(): Flow<List<GeneratorProjectEntity>>

    @Query("UPDATE generator_projects SET sourceEpubPath = :path, sourceBookId = :bookId, sourceEditionId = :editionId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProjectSource(id: String, path: String, bookId: String?, editionId: String?, updatedAt: Long): Int

    @Query("SELECT * FROM generator_projects WHERE id = :id LIMIT 1")
    suspend fun project(id: String): GeneratorProjectEntity?

    @Query("SELECT * FROM generator_chapters WHERE id = :id LIMIT 1")
    suspend fun chapter(id: String): GeneratorChapterEntity?

    @Query("UPDATE generator_chapters SET analysisJson = :analysisJson, status = :status WHERE id = :chapterId")
    suspend fun saveChapterAnalysis(chapterId: String, analysisJson: String, status: String): Int

    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId AND ordinal = :ordinal LIMIT 1")
    suspend fun chapterByOrdinal(projectId: String, ordinal: Int): GeneratorChapterEntity?

    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId ORDER BY ordinal")
    fun observeChapters(projectId: String): Flow<List<GeneratorChapterEntity>>

    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId ORDER BY ordinal")
    suspend fun chapters(projectId: String): List<GeneratorChapterEntity>

    /** Bounded chapter window for large books. */
    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId ORDER BY ordinal LIMIT :limit OFFSET :offset")
    suspend fun chapterPage(projectId: String, offset: Int, limit: Int): List<GeneratorChapterEntity>

    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId AND ordinal >= :startOrdinal AND ordinal < :endOrdinal ORDER BY ordinal")
    suspend fun chapterRange(projectId: String, startOrdinal: Int, endOrdinal: Int): List<GeneratorChapterEntity>

    @Query("SELECT COUNT(*) FROM generator_chapters WHERE projectId = :projectId")
    suspend fun chapterCount(projectId: String): Int

    @Query("SELECT * FROM generator_chapters WHERE projectId = :projectId ORDER BY ordinal")
    suspend fun archiveChapters(projectId: String): List<GeneratorChapterEntity>

    @Query("SELECT * FROM generator_cast WHERE id = :id LIMIT 1")
    suspend fun castMember(id: String): GeneratorCastEntity?

    @Query("UPDATE generator_segments SET speakerId = :targetCastId, voiceProfileId = :targetVoiceProfileId, audioPath = CASE WHEN voiceProfileId = :targetVoiceProfileId THEN audioPath ELSE NULL END, audioSha256 = CASE WHEN voiceProfileId = :targetVoiceProfileId THEN audioSha256 ELSE NULL END, alignmentJson = CASE WHEN voiceProfileId = :targetVoiceProfileId THEN alignmentJson ELSE NULL END, status = CASE WHEN voiceProfileId = :targetVoiceProfileId THEN status ELSE 'planned' END, updatedAt = :updatedAt WHERE speakerId = :sourceCastId")
    suspend fun reassignSegmentsForCastMerge(sourceCastId: String, targetCastId: String, targetVoiceProfileId: String?, updatedAt: Long): Int

    @Query("UPDATE generator_voice_profiles SET castMemberId = :castMemberId, updatedAt = :updatedAt WHERE id = :profileId")
    suspend fun reassignVoiceProfileOwner(profileId: String, castMemberId: String, updatedAt: Long): Int

    @Query("UPDATE generator_voice_profiles SET castMemberId = NULL, updatedAt = :updatedAt WHERE id = :profileId AND castMemberId = :previousCastMemberId")
    suspend fun releaseVoiceProfileOwner(profileId: String, previousCastMemberId: String, updatedAt: Long): Int

    @Query("DELETE FROM generator_cast WHERE id = :castMemberId")
    suspend fun deleteCastMember(castMemberId: String): Int

    @Query("UPDATE generator_cast SET voiceProfileId = :profileId, updatedAt = :updatedAt WHERE id = :castId")
    suspend fun assignVoiceProfile(castId: String, profileId: String, updatedAt: Long): Int

    @Query("UPDATE generator_cast SET genderPresentation = CASE WHEN identityLocked = 0 AND identityKind = 'provisional' AND voiceProfileId IS NULL THEN :genderPresentation ELSE genderPresentation END, analysisEvidence = :evidence, analysisConfidence = :confidence, updatedAt = :updatedAt WHERE id = :castId")
    suspend fun updateCastAnalysis(castId: String, genderPresentation: String, evidence: String, confidence: Double, updatedAt: Long): Int

    @Query("UPDATE generator_cast SET displayName = :displayName, aliasesJson = :aliasesJson, notes = :notes, identityLocked = :identityLocked, castRole = :castRole, updatedAt = :updatedAt WHERE id = :castId")
    suspend fun updateCastIdentity(castId: String, displayName: String, aliasesJson: String, notes: String, identityLocked: Boolean, castRole: String, updatedAt: Long): Int

    @Query("SELECT * FROM generator_cast WHERE projectId = :projectId ORDER BY createdAt")
    fun observeCast(projectId: String): Flow<List<GeneratorCastEntity>>

    @Query("SELECT * FROM generator_cast WHERE projectId = :projectId ORDER BY createdAt")
    suspend fun castMembers(projectId: String): List<GeneratorCastEntity>

    @Query("SELECT * FROM generator_voice_profiles WHERE projectId = :projectId ORDER BY createdAt")
    suspend fun voiceProfiles(projectId: String): List<GeneratorVoiceProfileEntity>

    @Query("SELECT * FROM generator_events WHERE projectId = :projectId ORDER BY createdAt")
    suspend fun events(projectId: String): List<GeneratorEventEntity>

    @Query("SELECT * FROM generator_voice_profiles WHERE id = :id LIMIT 1")
    suspend fun voiceProfile(id: String): GeneratorVoiceProfileEntity?

    @Query("UPDATE generator_voice_profiles SET referenceAudioPath = :referencePath, referenceAudioSha256 = :referenceSha, reusablePromptPath = :promptPath, reusablePromptSha256 = :promptSha, status = :status, updatedAt = :updatedAt WHERE id = :profileId")
    suspend fun updateVoiceProfileAssets(profileId: String, referencePath: String, referenceSha: String, promptPath: String, promptSha: String, status: String, updatedAt: Long): Int

    @Query("UPDATE generator_voice_profiles SET referenceAudioPath = :referencePath, referenceAudioSha256 = :referenceSha, reusablePromptPath = NULL, reusablePromptSha256 = NULL, status = 'designing', updatedAt = :updatedAt WHERE id = :profileId")
    suspend fun updateVoiceProfileReferenceOnly(profileId: String, referencePath: String, referenceSha: String, updatedAt: Long): Int

    @Query("UPDATE generator_voice_profiles SET status = :status, updatedAt = :updatedAt WHERE id = :profileId")
    suspend fun updateVoiceProfileStatus(profileId: String, status: String, updatedAt: Long): Int

    @Query("SELECT * FROM generator_voice_profiles WHERE projectId = :projectId ORDER BY createdAt")
    fun observeVoiceProfiles(projectId: String): Flow<List<GeneratorVoiceProfileEntity>>

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId ORDER BY chapterId, ordinal")
    fun observeSegments(projectId: String): Flow<List<GeneratorSegmentEntity>>

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId AND stableKey = :stableKey LIMIT 1")
    suspend fun segmentByStableKey(projectId: String, stableKey: String): GeneratorSegmentEntity?

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId AND stableKey LIKE :stableKeyPrefix || ':%' ORDER BY ordinal LIMIT 1")
    suspend fun segmentByLegacyStableKeyPrefix(projectId: String, stableKeyPrefix: String): GeneratorSegmentEntity?

    @Query("UPDATE generator_segments SET stableKey = :stableKey, updatedAt = :updatedAt WHERE id = :segmentId")
    suspend fun updateSegmentStableKey(segmentId: String, stableKey: String, updatedAt: Long): Int

    @Query("SELECT * FROM generator_segments WHERE id = :id LIMIT 1")
    suspend fun segment(id: String): GeneratorSegmentEntity?

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId AND chapterId = :chapterId ORDER BY ordinal")
    suspend fun segmentsForChapter(projectId: String, chapterId: String): List<GeneratorSegmentEntity>

    /** Bounded segment window for one chapter, ordered for deterministic resume/export. */
    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId AND chapterId = :chapterId ORDER BY ordinal LIMIT :limit OFFSET :offset")
    suspend fun chapterSegmentPage(projectId: String, chapterId: String, offset: Int, limit: Int): List<GeneratorSegmentEntity>

    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND chapterId = :chapterId")
    suspend fun chapterSegmentCount(projectId: String, chapterId: String): Int

    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId")
    suspend fun projectSegmentCount(projectId: String): Int

    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND audioPath IS NOT NULL AND audioSha256 IS NOT NULL AND alignmentJson IS NOT NULL")
    suspend fun projectExportReadySegmentCount(projectId: String): Int

    @Query("""SELECT COUNT(*) FROM generator_chapters c
        WHERE c.projectId = :projectId AND c.ordinal = 0
        AND EXISTS (SELECT 1 FROM generator_segments s WHERE s.chapterId = c.id)
        AND NOT EXISTS (SELECT 1 FROM generator_segments s WHERE s.chapterId = c.id
            AND (s.audioPath IS NULL OR s.audioSha256 IS NULL OR s.alignmentJson IS NULL))""")
    suspend fun projectCompletedExportChapterCount(projectId: String): Int

    @Query("""SELECT COUNT(*) FROM generator_segments s
        INNER JOIN generator_chapters c ON c.id = s.chapterId
        WHERE c.projectId = :projectId AND c.ordinal = 0 AND s.ordinal = 0
        AND s.audioPath IS NOT NULL AND s.audioSha256 IS NOT NULL AND s.alignmentJson IS NOT NULL""")
    suspend fun projectCurrentProgressReadyCount(projectId: String): Int

    @Query("""SELECT COUNT(*) FROM generator_chapters c
        WHERE c.projectId = :projectId
        AND EXISTS (SELECT 1 FROM generator_segments s WHERE s.chapterId = c.id)
        AND NOT EXISTS (SELECT 1 FROM generator_segments s WHERE s.chapterId = c.id
            AND (s.audioPath IS NULL OR s.audioSha256 IS NULL OR s.alignmentJson IS NULL))""")
    suspend fun projectFullyExportReadyChapterCount(projectId: String): Int

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId ORDER BY chapterId, ordinal LIMIT :limit OFFSET :offset")
    suspend fun projectSegmentPage(projectId: String, offset: Int, limit: Int): List<GeneratorSegmentEntity>

    @Query("SELECT COUNT(*) FROM generator_segments WHERE chapterId = :chapterId")
    suspend fun countSegmentsForChapter(chapterId: String): Int

    @Query("SELECT * FROM generator_segments WHERE projectId = :projectId ORDER BY chapterId, ordinal")
    suspend fun segments(projectId: String): List<GeneratorSegmentEntity>

    @Query("DELETE FROM generator_segments WHERE id IN (:segmentIds)")
    suspend fun deleteSegments(segmentIds: List<String>): Int

    @Query("UPDATE generator_segments SET speakerId = :speakerId, voiceProfileId = :voiceProfileId, alignmentJson = NULL, updatedAt = :updatedAt WHERE id = :segmentId AND audioPath IS NULL")
    suspend fun updateSegmentVoiceAssignment(segmentId: String, speakerId: String?, voiceProfileId: String?, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET voiceProfileId = :profileId, audioPath = CASE WHEN voiceProfileId = :profileId THEN audioPath ELSE NULL END, audioSha256 = CASE WHEN voiceProfileId = :profileId THEN audioSha256 ELSE NULL END, alignmentJson = CASE WHEN voiceProfileId = :profileId THEN alignmentJson ELSE NULL END, status = CASE WHEN voiceProfileId = :profileId THEN status ELSE 'planned' END, updatedAt = :updatedAt WHERE projectId = :projectId AND (voiceProfileId IS NULL OR voiceProfileId != :profileId)")
    suspend fun enforceProjectNarratorVoice(projectId: String, profileId: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET voiceProfileId = :profileId, audioPath = NULL, audioSha256 = NULL, alignmentJson = NULL, status = 'planned', updatedAt = :updatedAt WHERE speakerId = :castMemberId")
    suspend fun invalidateSegmentsForVoiceChange(castMemberId: String, profileId: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET alignmentJson = :alignmentJson, status = 'aligned', updatedAt = :updatedAt WHERE id = :segmentId AND audioPath IS NOT NULL AND audioSha256 IS NOT NULL")
    suspend fun saveSegmentAlignment(segmentId: String, alignmentJson: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET audioPath = NULL, audioSha256 = NULL, alignmentJson = NULL, status = 'planned', updatedAt = :updatedAt WHERE id = :segmentId")
    suspend fun clearInvalidSegmentAudio(segmentId: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET status = 'generating', attemptCount = attemptCount + 1, updatedAt = :updatedAt WHERE id = :segmentId AND audioPath IS NULL")
    suspend fun beginSegmentGeneration(segmentId: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET status = 'failed', updatedAt = :updatedAt WHERE id = :segmentId AND audioPath IS NULL")
    suspend fun failSegmentGeneration(segmentId: String, updatedAt: Long): Int

    @Query("UPDATE generator_segments SET status = 'planned', updatedAt = :updatedAt WHERE projectId = :projectId AND status = 'generating' AND audioPath IS NULL")
    suspend fun recoverInterruptedSegmentGeneration(projectId: String, updatedAt: Long): Int

    @Query("SELECT * FROM generator_exports WHERE projectId = :projectId ORDER BY createdAt DESC")
    fun observeExports(projectId: String): Flow<List<GeneratorExportEntity>>

    @Query("SELECT * FROM generator_exports WHERE id = :id LIMIT 1")
    suspend fun export(id: String): GeneratorExportEntity?

    @Query("SELECT * FROM generator_exports WHERE projectId = :projectId ORDER BY createdAt DESC")
    suspend fun exports(projectId: String): List<GeneratorExportEntity>

    @Query("DELETE FROM generator_exports WHERE id = :id")
    suspend fun deleteExport(id: String): Int

    @Query("SELECT * FROM generator_events WHERE projectId = :projectId ORDER BY createdAt DESC")
    fun observeEvents(projectId: String): Flow<List<GeneratorEventEntity>>

    @Query("SELECT * FROM generator_jobs WHERE projectId = :projectId ORDER BY createdAt")
    fun observeJobs(projectId: String): Flow<List<GeneratorJobEntity>>

    @Query("SELECT * FROM generator_jobs WHERE projectId = :projectId ORDER BY createdAt")
    suspend fun jobs(projectId: String): List<GeneratorJobEntity>
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status = 'generating'")
    suspend fun generatingSegmentCount(projectId: String): Int
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status = 'failed'")
    suspend fun failedSegmentCount(projectId: String): Int
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status IN ('planned', 'pending')")
    suspend fun pendingSegmentCount(projectId: String): Int
    @Query("SELECT COUNT(*) FROM generator_chapters WHERE projectId = :projectId AND status = 'analyzed'")
    suspend fun analyzedChapterCount(projectId: String): Int
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status = 'generating'")
    fun observeGeneratingSegmentCount(projectId: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status = 'failed'")
    fun observeFailedSegmentCount(projectId: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM generator_segments WHERE projectId = :projectId AND status IN ('planned', 'pending')")
    fun observePendingSegmentCount(projectId: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM generator_chapters WHERE projectId = :projectId AND status = 'analyzed'")
    fun observeAnalyzedChapterCount(projectId: String): Flow<Int>
    @Query("SELECT COUNT(*) FROM generator_chapters WHERE projectId = :projectId")
    fun observeChapterCount(projectId: String): Flow<Int>

    @Query("UPDATE generator_segments SET audioPath = :path, audioSha256 = :sha256, alignmentJson = NULL, status = 'audio_ready', updatedAt = :updatedAt WHERE id = :segmentId")
    suspend fun markSegmentAudioReady(segmentId: String, path: String, sha256: String, updatedAt: Long): Int

    @Query("SELECT * FROM generator_jobs WHERE projectId = :projectId AND idempotencyKey = :key LIMIT 1")
    suspend fun jobByIdempotencyKey(projectId: String, key: String): GeneratorJobEntity?

    @Query("SELECT * FROM generator_jobs WHERE id = :jobId LIMIT 1")
    suspend fun job(jobId: String): GeneratorJobEntity?

    @Query("UPDATE generator_jobs SET status = :status, remoteRunId = :runId, lastError = :error, updatedAt = :updatedAt WHERE id = :jobId")
    suspend fun updateJob(jobId: String, status: String, runId: Long?, error: String?, updatedAt: Long): Int
}
