package dev.ray.reminders.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs [DriveSync] in the background: shortly after Nota is closed, and every few hours. */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (!DriveSync.state(ctx).value.on) return@withContext Result.success()
        val token = runCatching { DriveAuth.tokenSilently(ctx) }.getOrElse { return@withContext Result.retry() }
        if (token == null) {
            DriveSync.markNeedsSignIn(ctx)
            return@withContext Result.success()
        }
        try {
            DriveSync.sync(ctx, DriveApi(token))
            Result.success()
        } catch (e: DriveApi.Unauthorized) {
            DriveAuth.forget(ctx, token)
            Result.retry()
        } catch (e: IOException) {
            Result.retry()
        }
    }

    companion object {
        private const val SOON = "drive_sync_soon"
        private const val PERIODIC = "drive_sync_periodic"
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Sync in a few seconds (debounced: calling again restarts the wait). */
        fun soon(ctx: Context) {
            if (!DriveSync.state(ctx).value.on) return
            val req = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online).setInitialDelay(10, TimeUnit.SECONDS).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(SOON, ExistingWorkPolicy.REPLACE, req)
        }

        /** Keeps a background sync running every 3 hours (catches widget edits and other devices' changes). */
        fun schedule(ctx: Context) {
            if (!DriveSync.state(ctx).value.on) return
            val req = PeriodicWorkRequestBuilder<SyncWorker>(3, TimeUnit.HOURS).setConstraints(online).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(SOON)
            WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC)
        }
    }
}
