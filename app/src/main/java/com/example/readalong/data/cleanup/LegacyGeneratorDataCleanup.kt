package com.example.readalong.data.cleanup

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Idempotent removal of private files that belonged exclusively to the retired
 * audiobook-generation feature. User books, imported EPUBs, generated reading editions,
 * exported M4B files, audiobook media, progress, and the current speech-recognition model are never touched.
 */
object LegacyGeneratorDataCleanup {
    suspend fun run(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val disposableDirectories = listOf(
            File(app.filesDir, "qwen3-tts-models"),
            File(app.filesDir, "generator-analysis-models"),
            File(app.filesDir, "audiobook-generator"),
            File(app.filesDir, "speaker-diarization"),
            File(app.cacheDir, "qwen3-tts"),
            File(app.cacheDir, "generator-analysis"),
            File(app.noBackupFilesDir, "qwen3-tts-models"),
            File(app.noBackupFilesDir, "generator-analysis-models"),
            File(app.noBackupFilesDir, "audiobook-generator"),
        )
        disposableDirectories.forEach { directory ->
            if (directory.exists() && !directory.deleteRecursively()) {
                Log.w("ReadAlong", "Could not completely remove retired generator cache: ${directory.name}")
            }
        }

        // Retire durable workers whose implementation no longer ships in this edition.
        val workManager = androidx.work.WorkManager.getInstance(app)
        listOf(
            "readalong-generator-job-recovery",
            "readalong-generator-job-recovery-now",
        ).forEach { workManager.cancelUniqueWork(it).result.get() }
        workManager.cancelAllWorkByTag("readalong-generator-continuation").result.get()

        // This database held only generator projects/jobs; it is separate from readalong.db.
        if (!app.deleteDatabase("audiobook-generator.db")) {
            Log.w("ReadAlong", "Could not remove retired generator database.")
        }

        // Remove the retired cloud-job credential store. Never touch the app's normal preferences.
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            app.deleteSharedPreferences("generator_github_auth")
        } else {
            File(app.applicationInfo.dataDir, "shared_prefs/generator_github_auth.xml").delete()
            File(app.applicationInfo.dataDir, "shared_prefs/generator_github_auth.xml.bak").delete()
        }

        // Migrate the CPU-thread preference to its reader-only name and drop all retired AI keys.
        com.example.readalong.data.preferences.AppPreferencesStore(app).update { it }
    }
}
