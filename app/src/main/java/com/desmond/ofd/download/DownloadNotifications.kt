package com.desmond.ofd.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.desmond.ofd.R

/**
 * Builds a single summary notification representing the aggregate state of all in-flight
 * downloads. With multi-download support we no longer post one notification per download —
 * the Downloads tab shows the per-download breakdown; the notification just keeps the user
 * informed that work is happening and surfaces aggregate progress.
 */
object DownloadNotifications {

    const val CHANNEL_ID = "ofd_downloads"
    const val NOTIFICATION_ID = 0xD0F0
    private const val EXTRA_SHOW_DOWNLOADS = "com.desmond.ofd.SHOW_DOWNLOADS"

    /** Whether the app is opened with a tap on the notification, which should lead to the downloads. */
    fun isTap(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_SHOW_DOWNLOADS, false)

    /** Also updates the name of an existing channel, which matters after a change of the app's language. */
    fun ensureChannel(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_downloads),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_downloads_desc)
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    fun build(context: Context, jobs: Collection<DownloadCoordinator.DownloadJob>): Notification {
        val states = jobs.map { it.state }
        val (title, text, indeterminate, percent) = describe(context, states)

        // The same as a start from the launcher, so that the app never gets a second window. The flags hand the
        // intent to the window that is open already.
        val openIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_SHOW_DOWNLOADS, true)
        val pi = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val anyRunning = states.any { it.isRunning }
        val anyWorking = states.any { it.isWorking }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(
                if (anyWorking) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done,
            )
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(anyRunning)
            .setAutoCancel(states.none { it.isUnfinished })
            .setContentIntent(pi)
        if (anyWorking) builder.setProgress(100, percent, indeterminate)
        return builder.build()
    }

    private data class Description(
        val title: String,
        val text: String,
        val indeterminate: Boolean,
        val percent: Int,
    )

    private fun describe(context: Context, states: List<DownloadState>): Description {
        val running = states.filter { it.isRunning }
        val single = running.singleOrNull()
        return when {
            states.isEmpty() -> Description(
                context.getString(R.string.notification_firmware_download),
                context.getString(R.string.notification_idle),
                indeterminate = true,
                percent = 0,
            )
            running.isEmpty() -> Description(
                title = context.getString(R.string.notification_firmware_download),
                text = context.getString(
                    when {
                        states.any { it is DownloadState.Paused } -> R.string.download_notification_open_app
                        states.any { it is DownloadState.Failed } -> R.string.notification_some_failed
                        else -> R.string.download_complete
                    },
                ),
                indeterminate = false,
                percent = 100,
            )
            // Nothing is moving, so say what the downloads are waiting for.
            running.none { it.isWorking } -> Description(
                title = (single as? DownloadState.Paused)?.params?.displayName
                    ?: context.getString(R.string.notification_n_downloads, running.size),
                text = context.getString(
                    if (running.any { it is DownloadState.Paused && it.reason == PauseReason.MOBILE_DATA_ONLY }) {
                        R.string.download_notification_mobile_data
                    } else R.string.download_waiting_for_network,
                ),
                indeterminate = false,
                percent = 0,
            )
            single is DownloadState.Active -> transferring(
                single.params.displayName, single.bytesDownloaded, single.totalBytes, single.speedBps,
            )
            running.none { it is DownloadState.Active } -> Description(
                title = (single as? DownloadState.Verifying)?.params?.displayName
                    ?: context.getString(R.string.notification_n_downloads, running.size),
                text = context.getString(R.string.computing_md5),
                indeterminate = single == null,
                percent = ((single as? DownloadState.Verifying)?.progress ?: 0f).times(100).toInt(),
            )
            else -> {
                val active = running.filterIsInstance<DownloadState.Active>()
                transferring(
                    title = context.getString(R.string.notification_n_downloads, running.size),
                    downloaded = active.sumOf { it.bytesDownloaded },
                    total = active.sumOf { it.totalBytes.coerceAtLeast(0L) },
                    speedBps = active.sumOf { it.speedBps },
                )
            }
        }
    }

    private fun transferring(title: String, downloaded: Long, total: Long, speedBps: Long): Description {
        val percent = if (total > 0) ((downloaded.toFloat() / total).coerceIn(0f, 1f) * 100).toInt() else 0
        return Description(
            title = title,
            text = listOf("$percent%", "${formatBytesShort(downloaded)} / ${formatBytesShort(total)}", formatSpeed(speedBps))
                .filter(String::isNotEmpty).joinToString("  •  "),
            indeterminate = total <= 0,
            percent = percent,
        )
    }

    private fun formatBytesShort(bytes: Long): String = when {
        bytes <= 0 -> "—"
        bytes >= 1L shl 30 -> "%.2f GiB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.1f MiB".format(bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> "%.1f KiB".format(bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }

    private fun formatSpeed(bps: Long): String = when {
        bps <= 0 -> ""
        bps >= 1L shl 20 -> "%.1f MB/s".format(bps / (1L shl 20).toDouble())
        bps >= 1L shl 10 -> "%.0f KB/s".format(bps / (1L shl 10).toDouble())
        else -> "$bps B/s"
    }
}
