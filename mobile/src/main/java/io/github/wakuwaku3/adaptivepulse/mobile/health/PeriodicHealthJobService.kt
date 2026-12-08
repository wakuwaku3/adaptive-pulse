package io.github.wakuwaku3.adaptivepulse.mobile.health

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import io.github.wakuwaku3.adaptivepulse.mobile.diagnostics.SyncDiagnostics
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

/** The OS job stays active until sync completes; no in-process scheduler can take ownership. */
class PeriodicHealthJobService : JobService() {
    private data class Running(val params: JobParameters, val id: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<Int, Running>()
    private val controller = JobExecutionController<Int>(
        scope = scope,
        execute = { jobId ->
            val id = running.getValue(jobId).id
            withContext(Dispatchers.Default) {
                HealthSyncEngine(applicationContext).execute("periodic", id, 0)
            }
        },
        finished = { jobId, success ->
            running.remove(jobId)?.let { run ->
                SyncDiagnostics.record(applicationContext, "periodic_job_finished result=${if (success) "success" else "retry"} id=${run.id}")
                jobFinished(run.params, !success)
            }
        },
        failed = { _, error -> SyncDiagnostics.record(applicationContext, "periodic_job_failed", error) },
    )

    override fun onStartJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        if (running.containsKey(jobId)) {
            SyncDiagnostics.record(applicationContext, "periodic_job_duplicate")
            return false
        }
        val id = UUID.randomUUID().toString()
        running[jobId] = Running(params, id)
        SyncDiagnostics.record(applicationContext, "periodic_job_start id=$id")
        if (!controller.start(jobId)) {
            running.remove(jobId)
            SyncDiagnostics.record(applicationContext, "periodic_job_duplicate id=$id")
            return false
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val reason = if (Build.VERSION.SDK_INT >= 31) params.stopReason else -1
        val run = running.remove(params.jobId)
        controller.stop(params.jobId)
        SyncDiagnostics.record(applicationContext, "periodic_job_stopped reason=$reason id=${run?.id}")
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
