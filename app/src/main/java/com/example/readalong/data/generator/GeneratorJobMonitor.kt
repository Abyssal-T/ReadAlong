package com.example.readalong.data.generator

/** Reconciles locally checkpointed jobs with temporary GitHub Actions run state. */
class GeneratorJobMonitor(
    private val repository: GeneratorRepository,
    private val runs: GeneratorWorkflowRunSource,
) {
    suspend fun sync(projectId: String): List<GeneratorJobEntity> {
        val jobs = repository.getJobs(projectId)
        if (jobs.isEmpty()) return emptyList()
        val remoteRuns = runs.recentRuns(100)
        jobs.filter { it.status in setOf("queued", "awaiting_result", "running") }.forEach { job ->
            val remote = remoteRuns.firstOrNull { it.name.contains(job.id) } ?: return@forEach
            val nextStatus = when (remote.status) {
                "queued" -> "queued"
                "in_progress" -> "running"
                "completed" -> when (remote.conclusion) {
                    "success" -> "succeeded"
                    "failure", "cancelled", "timed_out", "startup_failure" -> "failed"
                    else -> null
                }
                else -> null
            } ?: return@forEach
            val error = if (nextStatus == "failed") {
                "GitHub Actions job ended with ${remote.conclusion ?: "unknown"}."
            } else null
            repository.recordJobResult(
                jobId = job.id,
                status = nextStatus,
                remoteRunId = remote.id,
                error = error,
            )
        }
        return repository.getJobs(projectId)
    }
}
