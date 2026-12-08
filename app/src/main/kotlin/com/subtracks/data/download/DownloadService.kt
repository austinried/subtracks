package com.subtracks.data.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.subtracks.R
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.log.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class DownloadService :
    Service(),
    KoinComponent {
    private val repository: DownloadRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifecycle by lazy {
        DownloadServiceLifecycle(
            scope = scope,
            host = repository,
            stop = ::stopSelfResult,
            show = { rows -> downloadNotification(resources, rows)?.let(::notify) },
        )
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        startForeground(initialNotification())
        lifecycle.started(startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        lifecycle.timedOut()
        stopSelf()
    }

    override fun onDestroy() {
        lifecycle.destroyed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        scope.cancel()
        NotificationManagerCompat.from(this).cancel(ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForeground(notification: Notification) {
        ServiceCompat.startForeground(
            this,
            ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
    }

    private fun initialNotification(): Notification =
        build(
            DownloadNotification(
                title = resources.getQuantityString(R.plurals.download_notification_title, 1, 1),
                text = resources.getString(R.string.download_notification_in_progress),
                progress = null,
            ),
        )

    private fun notify(content: DownloadNotification) {
        if (!notificationsAllowed()) return
        try {
            NotificationManagerCompat.from(this).notify(ID, build(content))
        } catch (failure: SecurityException) {
            Log.w("download", "progress notification permission was revoked", failure)
        } catch (failure: Exception) {
            Log.w("download", "progress notification failed", failure)
        }
    }

    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun build(content: DownloadNotification): Notification =
        NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(PROGRESS_MAX, ((content.progress ?: 0f) * PROGRESS_MAX).toInt(), content.progress == null)
            .addAction(0, getString(R.string.actions_cancel), cancelIntent())
            .setContentIntent(launchIntent())
            .build()

    private fun cancelIntent(): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            0,
            Intent(this, DownloadCancelReceiver::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun launchIntent(): PendingIntent? =
        packageManager
            .getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.downloads_title), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.download_channel_description)
                setShowBadge(false)
            },
        )
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL_ID = "downloads"
        private const val ACTION_CANCEL = "com.subtracks.CANCEL_DOWNLOADS"
        private const val PROGRESS_MAX = 100

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
                .onFailure { Log.w("download", "download service start failed", it) }
        }
    }
}
