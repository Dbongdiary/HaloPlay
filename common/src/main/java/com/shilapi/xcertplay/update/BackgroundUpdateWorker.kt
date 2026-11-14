package com.shilapi.xcertplay.update

import android.content.Context
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters

internal object BackgroundUpdatePolicy {
    fun connectionBusy(hasSession: Boolean, active: Boolean): Boolean = hasSession && !active
}

/** Retained so any stale scheduled work exits without contacting an update service. */
internal class BackgroundUpdateWorker(context: Context, parameters: WorkerParameters) :
    Worker(context, parameters) {
    override fun doWork(): Result = Result.success()
}

internal object BackgroundUpdateScheduler {
    fun schedule(context: Context) {
        val manager = WorkManager.getInstance(context.applicationContext)
        manager.cancelUniqueWork("diplay-periodic-update-check")
        manager.cancelUniqueWork("diplay-open-update-check")
    }
}
