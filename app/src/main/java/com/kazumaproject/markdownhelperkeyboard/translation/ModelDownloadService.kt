package com.kazumaproject.markdownhelperkeyboard.translation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.kazumaproject.markdownhelperkeyboard.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Foreground service that downloads and converts the official PLaMo 3 Translate 0.8B
 * model in the background so users can leave [ModelImportActivity] or switch apps.
 */
class ModelDownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null
    private var lastNotificationAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelDownload()
                return START_NOT_STICKY
            }

            ACTION_START, null -> {
                startDownloadIfNeeded()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        downloadJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startDownloadIfNeeded() {
        if (downloadJob?.isActive == true) {
            return
        }
        ModelDownloadState.update(ModelDownloadState.State.Preparing)
        val initialNotification = buildProgressNotification(
            title = getString(R.string.translation_model_notification_title),
            text = getString(R.string.translation_model_download_preparing),
            percent = null,
        )
        startForegroundCompat(initialNotification)

        downloadJob = serviceScope.launch {
            try {
                OfficialModelInstaller(applicationContext).install { progress ->
                    ModelDownloadState.update(ModelDownloadState.State.Running(progress))
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotificationAt >= NOTIFICATION_THROTTLE_MS || progress.percent == 100) {
                        lastNotificationAt = now
                        updateNotification(buildProgressNotificationFromState(progress))
                    }
                }
                ModelDownloadState.update(ModelDownloadState.State.Success)
                finishServiceWithResult(
                    title = getString(R.string.translation_model_notification_done_title),
                    text = getString(R.string.translation_model_download_success),
                )
            } catch (cancelled: CancellationException) {
                ModelDownloadState.update(ModelDownloadState.State.Cancelled)
                stopForegroundCompat()
                stopSelf()
                throw cancelled
            } catch (error: OfficialModelInstaller.InstallException) {
                Timber.w(error, "Background official translation model installation failed")
                ModelDownloadState.update(ModelDownloadState.State.Failed(error.error))
                finishServiceWithResult(
                    title = getString(R.string.translation_model_notification_error_title),
                    text = getString(errorMessageRes(error.error)),
                )
            } catch (error: Throwable) {
                Timber.e(error, "Unexpected background official translation model installation failure")
                ModelDownloadState.update(ModelDownloadState.State.Failed(null))
                finishServiceWithResult(
                    title = getString(R.string.translation_model_notification_error_title),
                    text = getString(R.string.translation_model_download_error),
                )
            } finally {
                downloadJob = null
            }
        }
    }

    private fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        ModelDownloadState.update(ModelDownloadState.State.Cancelled)
        stopForegroundCompat()
        stopSelf()
    }

    private fun finishServiceWithResult(title: String, text: String) {
        stopForegroundCompat()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.kazumaproject.core.R.drawable.download_24px)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openActivityIntent())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(RESULT_NOTIFICATION_ID, notification)
        stopSelf()
    }

    private fun buildProgressNotificationFromState(
        progress: OfficialModelInstaller.Progress,
    ): Notification {
        val text = when (progress.phase) {
            OfficialModelInstaller.Phase.DOWNLOADING -> getString(
                R.string.translation_model_download_progress,
                progress.percent ?: 0,
                Formatter.formatShortFileSize(this, progress.downloadedBytes),
                Formatter.formatShortFileSize(this, progress.totalBytes),
            )

            OfficialModelInstaller.Phase.CONVERTING -> getString(
                R.string.translation_model_converting_progress,
                progress.percent ?: 0,
            )

            OfficialModelInstaller.Phase.VERIFYING -> getString(
                R.string.translation_model_verifying,
            )
        }
        return buildProgressNotification(
            title = getString(R.string.translation_model_notification_title),
            text = text,
            percent = progress.percent,
        )
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        percent: Int?,
    ): Notification {
        val cancelPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_CANCEL,
            Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.kazumaproject.core.R.drawable.download_24px)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openActivityIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(
                com.kazumaproject.core.R.drawable.ic_close,
                getString(R.string.translation_model_download_cancel),
                cancelPendingIntent,
            )
        if (percent == null) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, percent.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    private fun openActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        REQUEST_CODE_OPEN,
        Intent(this, ModelImportActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun startForegroundCompat(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, PROGRESS_NOTIFICATION_ID, notification, serviceType)
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(notification: Notification) {
        getSystemService(NotificationManager::class.java)?.notify(PROGRESS_NOTIFICATION_ID, notification)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.translation_model_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.kazumaproject.markdownhelperkeyboard.translation.ACTION_START_DOWNLOAD"
        const val ACTION_CANCEL = "com.kazumaproject.markdownhelperkeyboard.translation.ACTION_CANCEL_DOWNLOAD"
        private const val CHANNEL_ID = "translation_model_download"
        private const val PROGRESS_NOTIFICATION_ID = 41001
        private const val RESULT_NOTIFICATION_ID = 41002
        private const val REQUEST_CODE_OPEN = 41010
        private const val REQUEST_CODE_CANCEL = 41011
        private const val NOTIFICATION_THROTTLE_MS = 400L

        fun startIntent(context: Context): Intent =
            Intent(context, ModelDownloadService::class.java).setAction(ACTION_START)

        fun cancelIntent(context: Context): Intent =
            Intent(context, ModelDownloadService::class.java).setAction(ACTION_CANCEL)

        internal fun errorMessageRes(error: OfficialModelInstaller.Error?): Int = when (error) {
            OfficialModelInstaller.Error.UNSUPPORTED_DEVICE ->
                R.string.translation_model_download_unsupported

            OfficialModelInstaller.Error.NOT_ENOUGH_SPACE ->
                R.string.translation_model_download_error_space

            OfficialModelInstaller.Error.CHECKSUM_MISMATCH ->
                R.string.translation_model_download_error_checksum

            OfficialModelInstaller.Error.CONVERSION_FAILED ->
                R.string.translation_model_download_error_convert

            OfficialModelInstaller.Error.INVALID_MODEL ->
                R.string.translation_model_download_error_invalid

            OfficialModelInstaller.Error.DOWNLOAD_FAILED,
            OfficialModelInstaller.Error.STORAGE,
            null ->
                R.string.translation_model_download_error
        }
    }
}
