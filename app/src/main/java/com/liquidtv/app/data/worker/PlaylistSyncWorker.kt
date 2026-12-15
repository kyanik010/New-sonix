package com.liquidtv.app.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.*
import com.liquidtv.app.domain.repository.SubscriptionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

@HiltWorker
class PlaylistSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val subscriptionRepository: SubscriptionRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!subscriptionRepository.hasAnySubscription()) {
            return Result.success()
        }
        val syncResult = subscriptionRepository.syncActiveSubscription()
        if (syncResult.isFailure) {
            return retryOrFail()
        }
        val epgResult = subscriptionRepository.syncActiveEpg()
        if (epgResult.isFailure) {
            val err = epgResult.exceptionOrNull()
            return if (isTransientError(err)) retryOrFail() else Result.failure()
        }
        return Result.success()
    }

    private fun retryOrFail(): Result =
        if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()

    private fun isTransientError(error: Throwable?): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 6) {
            if (current is IOException || current is SocketTimeoutException) return true
            val msg = current.message.orEmpty()
            if (msg.contains("timeout", ignoreCase = true) ||
                msg.contains("500") ||
                msg.contains("502") ||
                msg.contains("503") ||
                msg.contains("504") ||
                msg.contains("429")
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    companion object {
        private const val WORK_NAME = "liquidtv_auto_playlist_sync"
        internal const val MAX_RETRY_ATTEMPTS = 3

        fun schedule(context: Context, enabled: Boolean, intervalHours: Int) {
            val workManager = WorkManager.getInstance(context)
            if (!enabled) {
                workManager.cancelUniqueWork(WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<PlaylistSyncWorker>(
                intervalHours.coerceIn(1, 168).toLong(),
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
