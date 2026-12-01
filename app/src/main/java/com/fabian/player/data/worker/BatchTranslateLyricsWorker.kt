package com.fabian.player.data.worker

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.fabian.player.data.repository.BatchLyricsManager
import com.fabian.player.data.repository.BatchTranslateLyricsProgress
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

@HiltWorker
class BatchTranslateLyricsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val batchLyricsManager: BatchLyricsManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        var lastNotificationUpdateMs = 0L

        runCatching {
            setForeground(createForegroundInfo(BatchTranslateLyricsProgress(isRunning = true)))
        }.onFailure {
            Timber.tag(TAG).w(it, "Could not promote lyrics translation to foreground")
        }

        return try {
            val summaryMessage = batchLyricsManager.executeTranslateAllLyrics(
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
                BatchLyricsNotifications.showTranslateResult(applicationContext, summaryMessage)
            }
            Result.success()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                batchLyricsManager.onTranslateCancelledExternally()
            }
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "BatchTranslateLyricsWorker failed")
            Result.failure()
        }
    }

    private fun createForegroundInfo(progress: BatchTranslateLyricsProgress): ForegroundInfo {
        val notification = BatchLyricsNotifications.buildTranslateProgressNotification(
            context = applicationContext,
            workId = id,
            progress = progress
        )
        return ForegroundInfo(
            BatchLyricsNotifications.TRANSLATE_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    companion object {
        private const val TAG = "BatchTranslateLyricsWorker"
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 350L
    }
}
