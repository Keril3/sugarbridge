package com.sugarbridge.app.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sugarbridge.app.debug.DebugLog
import com.sugarbridge.app.libre.Libre
import com.sugarbridge.app.libre.LibreError
import com.sugarbridge.app.libre.LoginFailed
import com.sugarbridge.app.libre.RateLimited
import com.sugarbridge.app.settings.AppSettings
import com.sugarbridge.app.settings.SettingsStore
import com.sugarbridge.app.sync.SyncWorker.Companion.TAG
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/** The background sync: every 15 minutes or as set, without a notification. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = syncInBackground("background")

    companion object {
        const val TAG = "SugarSync"
        const val WORK_NAME = "sugarbridge-sync"

        // The job's name while SyncWorker lived in the com.sugarbridge.app package. WorkManager stores the class
        // name, and that job can't be switched to the class in the new package: it is cancelled and a new one created.
        const val LEGACY_WORK_NAME = "sugar-sync"
    }
}

/**
 * Minute mode's safety net. Minute mode switches the background sync off, and when Android ends its service it may not
 * let it start again from the background: then nothing would sync until the app is opened. So while minute mode is on
 * this job looks every 15 minutes whether it is at work. If it isn't, the job syncs in its place and starts it again.
 */
class MinuteWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!SettingsStore(applicationContext).load().liveEnabled || LiveSyncService.isAtWork()) return Result.success()
        if (Libre.client(applicationContext) == null) return Result.success()   // it waits for the sign-in
        if (!LiveSyncService.running) {
            DebugLog.add(applicationContext, "service", "minute mode isn't running: starting it again")
            LiveSyncService.start(applicationContext)
        }
        return syncInBackground("minute mode's watch")
    }

    companion object {
        const val WORK_NAME = "sugarbridge-minute-watch"
        const val EVERY_MINUTES = 15   // the WorkManager minimum
    }
}

/** One sync of a background job, and what WorkManager is to do after it. */
private suspend fun CoroutineWorker.syncInBackground(trigger: String): Result = try {
    val result = syncAndRecord(applicationContext, trigger)
    Log.i(TAG, "written: ${result.written}")
    Result.success()
} catch (e: CancellationException) {   // WorkManager stopped the job itself: not an error
    throw e
} catch (e: LoginFailed) {              // the password didn't work: no retries
    Log.e(TAG, e.message ?: "sign-in failed")
    Libre.signOut(applicationContext)   // the sync stays quiet until you sign in again
    Result.failure()
} catch (e: RateLimited) {              // LibreLinkUp asks to wait: a retry would come sooner, after 30 seconds
    Log.w(TAG, e.message ?: "429")
    Result.failure()
} catch (e: LibreError) {               // e.g. LibreLinkUp has no connections
    Log.e(TAG, e.message ?: "LibreLinkUp error")
    Result.failure()
} catch (e: IOException) {              // no network or a server failure
    Log.w(TAG, "network: ${e.message}")
    // a few quick retries, then the next round as usual. WorkManager doubles the wait at every retry, up to 5 hours, and
    // forgets the 15 minutes meanwhile: after an outage the glucose stayed away for as long again
    if (runAttemptCount < QUICK_RETRIES) Result.retry() else Result.failure()
} catch (e: IllegalStateException) {    // no Health Connect permission or nobody signed in
    Log.e(TAG, e.message ?: "error")
    Result.failure()
} catch (e: Exception) {                // something unexpected, e.g. Health Connect refused
    Log.e(TAG, "sync crashed", e)
    Result.failure()
}

/** After 30 seconds, 1 and 2 minutes. For a repeating job a failure means only: again at the next round. */
private const val QUICK_RETRIES = 3

/** Schedules the background sync and minute mode's watch from the settings. Safe to call any number of times. */
fun scheduleSync(context: Context, settings: AppSettings = SettingsStore(context).load()) {
    val workManager = WorkManager.getInstance(context)
    workManager.cancelUniqueWork(SyncWorker.LEGACY_WORK_NAME)
    fun schedule(name: String, wanted: Boolean, request: () -> PeriodicWorkRequest) {
        // UPDATE: an already scheduled job gets the new interval without resetting its timer
        if (wanted) workManager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request())
        else workManager.cancelUniqueWork(name)
    }
    schedule(SyncWorker.WORK_NAME, settings.backgroundMinutes > 0) { every<SyncWorker>(settings.backgroundMinutes) }
    schedule(MinuteWatchWorker.WORK_NAME, settings.liveEnabled) {
        // not at once, as jobs do the first time: minute mode is only starting then, and would be taken for ended
        every<MinuteWatchWorker>(MinuteWatchWorker.EVERY_MINUTES, firstAfter = MinuteWatchWorker.EVERY_MINUTES)
    }
}

private inline fun <reified W : CoroutineWorker> every(minutes: Int, firstAfter: Int = 0): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<W>(minutes.toLong(), TimeUnit.MINUTES)
        .setInitialDelay(firstAfter.toLong(), TimeUnit.MINUTES)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
