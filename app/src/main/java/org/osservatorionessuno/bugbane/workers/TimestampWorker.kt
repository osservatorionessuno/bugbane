package org.osservatorionessuno.bugbane.workers

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.osservatorionessuno.bugbane.timestamp.AcquisitionTimestamper
import org.osservatorionessuno.bugbane.timestamp.TimestampPrefs
import org.osservatorionessuno.bugbane.update.OhttpTransport
import org.osservatorionessuno.qf.storage.COMMITMENT_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Fetches the proof kinds the user asked for ([TimestampPrefs]) for one acquisition once the
 * device is online, retrying with backoff until they are stored or [MAX_ATTEMPTS] runs out
 * (about two days). Never enqueued, and never talks to the network, when no kind is wanted.
 */
class TimestampWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dir = File(inputData.getString(KEY_DIR) ?: return@withContext Result.failure())
        if (!File(dir, TIMESTAMPS_DIR).resolve(COMMITMENT_FILE).isFile) return@withContext Result.failure()
        val kinds = TimestampPrefs.wanted(applicationContext)
        if (!AcquisitionTimestamper.complete(dir, kinds)) {
            try {
                Log.i(TAG, "Stored ${AcquisitionTimestamper.request(dir, OhttpTransport(), kinds)} new timestamp proofs for ${dir.name}")
            } catch (e: Exception) {
                Log.w(TAG, "Timestamping ${dir.name} failed", e)
            }
        }
        when {
            AcquisitionTimestamper.complete(dir, kinds) -> {
                // Revocation data is only useful once dated after the tokens: a day later, by its own job.
                RevocationWorker.enqueue(applicationContext, dir)
                Result.success()
            }
            runAttemptCount + 1 >= MAX_ATTEMPTS -> Result.failure().also { Log.w(TAG, "Giving up timestamping ${dir.name}") }
            else -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "TimestampWorker"
        private const val KEY_DIR = "dir"
        private const val MAX_ATTEMPTS = 12

        fun enqueue(context: Context, acquisitionDir: File) {
            if (TimestampPrefs.wanted(context).isEmpty()) return
            val request = OneTimeWorkRequestBuilder<TimestampWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_DIR to acquisitionDir.absolutePath))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("timestamp-${acquisitionDir.name}", ExistingWorkPolicy.KEEP, request)
        }
    }
}
