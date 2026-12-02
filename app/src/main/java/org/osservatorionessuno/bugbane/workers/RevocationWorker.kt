package org.osservatorionessuno.bugbane.workers

import android.content.Context
import android.util.Log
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
import org.osservatorionessuno.bugbane.timestamp.OtsCompleter
import org.osservatorionessuno.bugbane.timestamp.RevocationCollector
import org.osservatorionessuno.bugbane.update.OhttpTransport
import org.osservatorionessuno.qf.storage.COMMITMENT_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Completes one acquisition's evidence after the tokens are in: revocation data for each
 * token's chain, starting a day later so that it is dated after them, and the Bitcoin
 * attestation of the OpenTimestamps proof. Runs once a day until everything is settled or
 * [MAX_ATTEMPTS] days have passed.
 */
class RevocationWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dir = File(inputData.getString(KEY_DIR) ?: return@withContext Result.failure())
        if (!File(dir, TIMESTAMPS_DIR).resolve(COMMITMENT_FILE).isFile) return@withContext Result.failure()
        val attempt = inputData.getInt(KEY_ATTEMPT, 1)
        val outcome = try {
            RevocationCollector.collect(dir, OhttpTransport())
        } catch (e: Exception) {
            Log.w(TAG, "Revocation data for ${dir.name} failed, will try again", e)
            RevocationCollector.Outcome(settled = false, newlyRevoked = emptyList())
        }
        if (outcome.newlyRevoked.isNotEmpty()) {
            Log.w(TAG, "Revoked signer for ${outcome.newlyRevoked} in ${dir.name}; asking for a replacement token")
            TimestampWorker.enqueue(applicationContext, dir)
        }
        val anchored = try {
            OtsCompleter.complete(dir, OhttpTransport())
        } catch (e: Exception) {
            Log.w(TAG, "OpenTimestamps completion for ${dir.name} failed, will try again", e)
            false
        }
        if ((!outcome.settled || !anchored) && attempt < MAX_ATTEMPTS) enqueue(applicationContext, dir, attempt + 1, ExistingWorkPolicy.REPLACE)
        Result.success()
    }

    companion object {
        private const val TAG = "RevocationWorker"
        private const val KEY_DIR = "dir"
        private const val KEY_ATTEMPT = "attempt"
        private const val MAX_ATTEMPTS = 30
        private const val DELAY_HOURS = 24L

        fun enqueue(context: Context, acquisitionDir: File, attempt: Int = 1, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val request = OneTimeWorkRequestBuilder<RevocationWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(DELAY_HOURS, TimeUnit.HOURS)
                .setInputData(workDataOf(KEY_DIR to acquisitionDir.absolutePath, KEY_ATTEMPT to attempt))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("revocation-${acquisitionDir.name}", policy, request)
        }
    }
}
