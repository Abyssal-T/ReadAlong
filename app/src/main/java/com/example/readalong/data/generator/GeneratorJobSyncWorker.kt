package com.example.readalong.data.generator

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.readalong.ReadAlongApplication
import com.example.readalong.data.diagnostics.DebugLog
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Recovers completed GitHub Actions artifacts after the app has been closed or the process killed.
 * Results are written to the phone's Room database/files before the remote artifact is deleted.
 */
class GeneratorJobSyncWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    private fun hasValidatedInternet(): Boolean {
        val manager = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as? ReadAlongApplication ?: return Result.failure()
        if (app.isForeground) return Result.success()
        if (File(app.noBackupFilesDir, "full-restore.pending").exists()) {
            return Result.retry()
        }
        var retryNeeded = false
        var localVerificationBudget = 2
        try {
            val token = try {
                app.generatorGitHubTokenVault.read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DebugLog.record(app, "generator-background-token-error", "Could not read the saved GitHub token; local reconciliation will continue.", failure)
                null
            }
            val payloadKey = try {
                app.generatorPayloadKeyVault.read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DebugLog.record(app, "generator-background-key-error", "Could not read the saved payload key; local reconciliation will continue.", failure)
                null
            }
            val canSyncCloudJobs = !token.isNullOrBlank() && !payloadKey.isNullOrBlank() && hasValidatedInternet()
            if (!canSyncCloudJobs) {
                DebugLog.record(app, "generator-background-sync-deferred", "Cloud artifact recovery is waiting for saved credentials or validated internet; local reconciliation can still run.")
            }
            val projects = app.generatorRepository.observeProjects().first()
            for (project in projects) {
                val staleLocalJobs = app.generatorRepository.getJobs(project.id).filter { job ->
                    job.operation == "analyze-chapter-local" &&
                        job.status in setOf("queued", "running") &&
                        System.currentTimeMillis() - job.updatedAt > LOCAL_JOB_STALE_AFTER_MS
                }
                staleLocalJobs.forEach { job ->
                    app.generatorRepository.recordJobResult(
                        job.id,
                        "failed",
                        error = "Local analysis was interrupted before its result was saved. Retry the next chapter chunk.",
                    )
                    DebugLog.record(app, "local-analysis-recovery", "Marked interrupted local analysis checkpoint for retry; job=${job.id}")
                }
                if (canSyncCloudJobs) {
                    val jobs = try {
                        app.generatorJobMonitor.sync(project.id)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        DebugLog.record(app, "generator-background-sync-error", "Could not refresh remote job states for a project; local verification will still run.", failure)
                        retryNeeded = true
                        emptyList()
                    }
                    for (job in jobs) {
                    if (job.status != "succeeded") continue
                    try {
                        when (job.operation) {
                            "analyze-chapter" -> {
                                app.generatorJobMonitor.downloadChapterAnalysis(job.id)
                            }
                            "assemble-m4b" -> {
                                val safeSuffix = job.id.hashCode().toUInt().toString(16)
                                val destination = File(app.cacheDir, "generator-recovery-$safeSuffix.zip")
                                app.generatorJobMonitor.downloadM4BExport(
                                    job.id,
                                    destination,
                                    app.generatorM4BExportStore,
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        DebugLog.record(
                            app,
                            "generator-background-recovery-error",
                            "Could not recover completed generator artifact; operation=${job.operation}; retrying when possible.",
                            failure,
                        )
                        val reason = failure.message.orEmpty()
                        val keyLost = generateSequence(failure as Throwable?) { it.cause }.any { it is AEADBadTagException }
                        val permanent = keyLost || listOf("expired", "invalid", "does not match", "checksum", "quote is not present", "aead", "authentication tag", "bad tag", "tag mismatch", "decrypt")
                            .any { reason.contains(it, ignoreCase = true) }
                        if (permanent) {
                            app.generatorRepository.recordJobResult(
                                job.id,
                                "failed",
                                error = reason,
                            )
                        } else {
                            retryNeeded = true
                        }
                    }
                    }
                }
                if (localVerificationBudget > 0) try {
                    val verification = app.generatorLocalAnalysisVerifier.verifyPending(project.id, maxChunks = localVerificationBudget)
                    localVerificationBudget -= verification.verifiedChunks
                    if (verification.verifiedChunks > 0) {
                        DebugLog.record(app, "generator-background-local-verification", verification.message)
                    }
                    if (verification.pendingChunks > verification.skippedChunks && verification.verifiedChunks > 0) {
                        retryNeeded = true
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    DebugLog.record(app, "generator-background-local-verification-error", "Background local verification failed; it will be retried.", failure)
                    retryNeeded = true
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DebugLog.record(app, "generator-background-sync-error", "Background GitHub job synchronization failed; WorkManager will retry.", failure)
            return Result.retry()
        }
        return if (retryNeeded) Result.retry() else Result.success()
    }
}

object GeneratorJobSyncScheduler {
    private const val PERIODIC_NAME = "readalong-generator-job-recovery"
    private const val IMMEDIATE_NAME = "readalong-generator-job-recovery-now"
    private const val LOCAL_JOB_STALE_AFTER_MS = 30L * 60 * 1000

    private fun constraints() = Constraints.Builder().build()

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<GeneratorJobSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun enqueueNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<GeneratorJobSyncWorker>()
            .setInitialDelay(30, TimeUnit.SECONDS)
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}
