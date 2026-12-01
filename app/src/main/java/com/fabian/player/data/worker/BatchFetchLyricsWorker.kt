package com.fabian.player.data.worker

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.fabian.player.data.repository.BatchFetchLyricsProgress
import com.fabian.player.data.repository.BatchLyricsManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

@HiltWorker
class BatchFetchLyricsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val batchLyricsManager: BatchLyricsManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val enableExternal = inputData.getBoolean(KEY_ENABLE_EXTERNAL_LYRICS, false)
        var lastNotificationUpdateMs = 0L

        runCatching {
            setForeground(createForegroundInfo(BatchFetchLyricsProgress(isRunning = true)))
        }.onFailure {
            Timber.tag(TAG).w(it, "Could not promote missing lyrics search to foreground")
        }

        return try {
            val summaryMessage = batchLyricsManager.executeFetchMissingLyrics(
                enableExternalLyricsIfNeeded = enableExternal,
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (progress.current <= 1 || progress.current == progress.total ||
                        now - lastNotificationUpdateMs >= NOTIFICATION_UPDATE_INTERVAL_MS
                    ) {
                        lastNotificationUpdateMs = now
                        runCatching { setForeground(createForegroundInfo(progress)) }
                    }
                }
            )
            if (!summaryMessage.isNullOrBlank()) {
                BatchLyricsNotifications.showFetchResult(applicationContext, summaryMessage)
            }
            Result.success()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                batchLyricsManager.onFetchCancelledExternally()
            }
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "BatchFetchLyricsWorker failed")
            Result.failure()
        }
    }

    private fun createForegroundInfo(progress: BatchFetchLyricsProgress): ForegroundInfo {
        val notification = BatchLyricsNotifications.buildFetchProgressNotification(
            context = applicationContext,
            workId = id,
            progress = progress
        )
        return ForegroundInfo(
            BatchLyricsNotifications.FETCH_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    companion object {
        private const val TAG = "BatchFetchLyricsWorker"
        const val KEY_ENABLE_EXTERNAL_LYRICS = "enable_external_lyrics"
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 350L
    }
}
