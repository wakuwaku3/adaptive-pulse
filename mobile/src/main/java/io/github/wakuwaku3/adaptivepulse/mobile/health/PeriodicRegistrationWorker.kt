package io.github.wakuwaku3.adaptivepulse.mobile.health

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** A scheduling failure must not permanently disable automatic sync. */
class PeriodicRegistrationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (DashboardSyncManager.retryPeriodicIfEnabled(applicationContext)) Result.success() else Result.retry()
}
