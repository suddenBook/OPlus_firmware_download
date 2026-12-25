package com.desmond.ofd.download

import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service that pins the process alive while at least one download is running, and keeps
 * the phone awake while data is moving. Observes [DownloadCoordinator.jobs] and updates the
 * (single, summary) notification. Stops when no download can go on by itself; keeping completed
 * cards in the UI must not consume Android's dataSync foreground-service time allowance.
 *
 * Android 15+ caps `dataSync` foreground services at 6 hours per 24-hour window. When the
 * timer fires, [onTimeout] is invoked — the downloads are paused and wait for the user to open the
 * app, which starts a new window.
 */
class DownloadService : LifecycleService() {

    private var observerJob: Job? = null
    /** Downloads that were over before this service started. Their result is old news. */
    private var earlier = emptySet<String>()
    private var isStopping = false
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ofd:download")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        DownloadNotifications.ensureChannel(this)
        if (observerJob == null) {
            earlier = allDownloads().filter { it.state is DownloadState.Completed || it.state is DownloadState.Failed }
                .map { it.id }.toSet()
        }
        startInForeground(DownloadNotifications.build(applicationContext, downloads()))
        if (observerJob?.isActive != true) {
            observerJob = lifecycleScope.launch {
                DownloadCoordinator.get(this@DownloadService).jobs.collect {
                    refresh()
                    // Android drops updates that come too fast, and the last one is the one that counts.
                    // The flow keeps the newest state until then.
                    delay(UPDATE_INTERVAL_MS)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Brings the wake lock, the notification and the service itself in line with the downloads. */
    private fun refresh() {
        val jobs = downloads()
        val working = jobs.any { it.state.isWorking }
        // Renewed with every update. The time limit only matters if the updates ever stop.
        if (working) wakeLock.acquire(WAKE_LOCK_LIMIT_MS)
        if (jobs.isNotEmpty()) showNotification(jobs)
        if (!working) releaseWakeLock()
        if (jobs.none { it.state.isRunning }) {
            isStopping = true
            ServiceCompat.stopForeground(
                this, if (jobs.isEmpty()) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH,
            )
            stopSelf()
        }
    }

    private fun showNotification(jobs: List<DownloadCoordinator.DownloadJob>) {
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(DownloadNotifications.NOTIFICATION_ID, DownloadNotifications.build(applicationContext, jobs))
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS can be denied while the foreground service runs.
        }
    }

    private fun allDownloads() = DownloadCoordinator.get(this).jobs.value.values

    /** What the notification is about. Files left behind by an earlier run have a card, but no download. */
    private fun downloads() = allDownloads().filter { it.id !in earlier && it.state !is DownloadState.Leftover }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        // The system kills the app if the service is still there a few seconds from now.
        DownloadCoordinator.get(this).pauseAll()
        refresh()
    }

    override fun onDestroy() {
        // The notification of a service goes with it, so the next one has to come after that.
        super.onDestroy()
        releaseWakeLock()
        // Android takes the service away from apps whose battery use is restricted. Without it the downloads would stop
        // at some later point, and nobody would know why.
        if (!isStopping && downloads().any { it.state.isRunning }) {
            DownloadCoordinator.get(this).pauseAll()
            showNotification(downloads())
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun startInForeground(notif: android.app.Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else 0
        ServiceCompat.startForeground(
            this,
            DownloadNotifications.NOTIFICATION_ID,
            notif,
            type,
        )
    }

    private companion object {
        const val UPDATE_INTERVAL_MS = 1_000L

        /** Longer than the longest time without an update, which is when nothing arrives and nothing changes. */
        const val WAKE_LOCK_LIMIT_MS = 2 * DownloadEngine.GIVE_UP_AFTER_MS
    }
}
