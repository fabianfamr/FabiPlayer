package com.fabian.player.data.worker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.WorkManager
import com.fabian.player.MainActivity
import com.fabian.player.R
import com.fabian.player.data.repository.BatchFetchLyricsProgress
import com.fabian.player.data.repository.BatchTranslateLyricsProgress
import java.util.UUID

internal object BatchLyricsNotifications {
    private const val CHANNEL_ID = "batch_lyrics_progress"
    const val FETCH_NOTIFICATION_ID = 0x5570
    const val TRANSLATE_NOTIFICATION_ID = 0x5571
    private const val FETCH_RESULT_NOTIFICATION_ID = 0x5572
    private const val TRANSLATE_RESULT_NOTIFICATION_ID = 0x5573

    fun ensureChannel(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.lyrics_batch_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        return manager
    }

    fun buildFetchProgressNotification(
        context: Context,
        workId: UUID,
        progress: BatchFetchLyricsProgress
    ): Notification {
        ensureChannel(context)
        val contentText = if (progress.total > 0) {
            context.getString(
                R.string.lyrics_batch_fetch_progress,
                progress.current,
                progress.total,
                progress.currentSongTitle
            )
        } else {
            context.getString(R.string.lyrics_batch_fetch_preparing)
        }
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(workId)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.monochrome_player)
            .setContentTitle(context.getString(R.string.lyrics_batch_fetch_notification_title))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setProgress(progress.total.coerceAtLeast(0), progress.current.coerceAtLeast(0), progress.total <= 0)
            .setContentIntent(openAppIntent(context, FETCH_NOTIFICATION_ID))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.cancel),
                cancelIntent
            )
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun buildTranslateProgressNotification(
        context: Context,
        workId: UUID,
        progress: BatchTranslateLyricsProgress
    ): Notification {
        ensureChannel(context)
        val contentText = if (progress.total > 0) {
            context.getString(
                R.string.lyrics_batch_translate_progress,
                progress.current,
                progress.total,
                progress.currentSongTitle
            )
        } else {
            context.getString(R.string.lyrics_batch_translate_preparing)
        }
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(workId)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.monochrome_player)
            .setContentTitle(context.getString(R.string.lyrics_batch_translate_notification_title))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setProgress(progress.total.coerceAtLeast(0), progress.current.coerceAtLeast(0), progress.total <= 0)
            .setContentIntent(openAppIntent(context, TRANSLATE_NOTIFICATION_ID))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.cancel),
                cancelIntent
            )
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun showFetchResult(context: Context, message: String) {
        postResult(context, FETCH_RESULT_NOTIFICATION_ID, context.getString(R.string.lyrics_batch_fetch_notification_title), message)
    }

    @SuppressLint("MissingPermission")
    fun showTranslateResult(context: Context, message: String) {
        postResult(context, TRANSLATE_RESULT_NOTIFICATION_ID, context.getString(R.string.lyrics_batch_translate_notification_title), message)
    }

    @SuppressLint("MissingPermission")
    private fun postResult(context: Context, notificationId: Int, title: String, message: String) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.monochrome_player)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openAppIntent(context, notificationId))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = ensureChannel(context)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun openAppIntent(context: Context, requestCode: Int): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
