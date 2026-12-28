package dev.facet.files.ops

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.facet.files.MainActivity
import dev.facet.files.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val CHANNEL = "operations"
private const val PROGRESS_ID = 1
private const val RESULT_ID = 2
private const val ACTION_PAUSE = "pause"
private const val ACTION_RESUME = "resume"
private const val ACTION_CANCEL = "cancel"
private const val EXTRA_ID = "id"

/** Keeps the process alive, with a progress notification, while the queue works. */
class OperationService : Service() {
    private val scope = MainScope()
    private var updates: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        OperationCenter.init(this)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "File operations", NotificationManager.IMPORTANCE_LOW),
        )
        // Without this the processor may sleep when the screen turns off.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "refrakt:operations")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must happen promptly after startForegroundService.
        try {
            ServiceCompat.startForeground(
                this, PROGRESS_ID, progressNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: RuntimeException) {
            // Includes the Android 15 dataSync allowance and FGS permission/type failures.
            OperationCenter.serviceStartFailed()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        OperationCenter.serviceStarted()
        val target = OperationCenter.operations.firstOrNull { it.spec.id == intent?.getStringExtra(EXTRA_ID) }
        if (target != null) {
            when (intent?.action) {
                ACTION_PAUSE -> OperationCenter.pause(target)
                ACTION_RESUME -> OperationCenter.resume(target)
                ACTION_CANCEL -> OperationCenter.cancel(target)
            }
        }
        OperationCenter.serviceReady()

        updates?.cancel()
        updates = scope.launch {
            // Give a just-queued operation a moment to appear.
            delay(100)
            while (OperationCenter.operations.any { it.active }) {
                if (OperationCenter.operations.any { it.status == Status.RUNNING }) {
                    wakeLock.acquire(60_000)
                } else if (wakeLock.isHeld) {
                    wakeLock.release()
                }
                notifications.notify(PROGRESS_ID, progressNotification())
                delay(700)
            }
            showResult()
            ServiceCompat.stopForeground(this@OperationService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            OperationCenter.serviceStopping()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    /** Android 15 limits how long this may run in the background. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        OperationCenter.interruptAll()
        OperationCenter.serviceStopping()
        stopSelf()
    }

    override fun onDestroy() {
        OperationCenter.serviceStopped()
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun command(action: String, id: String): PendingIntent = PendingIntent.getService(
        this,
        action.hashCode(),
        Intent(this, OperationService::class.java).setAction(action).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        val current = OperationCenter.operations.firstOrNull { it.job != 0L }
            ?: OperationCenter.operations.firstOrNull { it.active }
            ?: return builder.setContentTitle("Refrakt").build()
        val paused = current.status == Status.PAUSED
        val waiting = OperationCenter.operations.count { it.active } - 1
        builder.setContentTitle(if (paused) "${current.spec.title} paused" else current.spec.title)
            .setContentText(current.spec.detail + if (waiting > 0) " · $waiting waiting" else "")
        if (current.total > 0) {
            builder.setProgress(1000, (current.done * 1000 / current.total).toInt(), false)
        } else {
            builder.setProgress(0, 0, !paused)
        }
        val id = current.spec.id
        if (paused) {
            builder.addAction(0, "Resume", command(ACTION_RESUME, id))
        } else {
            builder.addAction(0, "Pause", command(ACTION_PAUSE, id))
        }
        builder.addAction(0, "Cancel", command(ACTION_CANCEL, id))
        return builder.build()
    }

    private fun showResult() {
        val result = OperationCenter.completion ?: return
        notifications.notify(
            RESULT_ID,
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(if (result.success) "Refrakt" else "Refrakt: something went wrong")
                .setContentText(result.message)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build(),
        )
    }
}
