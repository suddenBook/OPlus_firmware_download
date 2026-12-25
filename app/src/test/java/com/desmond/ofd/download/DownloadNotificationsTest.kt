package com.desmond.ofd.download

import android.app.Notification
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import com.desmond.ofd.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadNotificationsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test fun shows_only_what_is_known() {
        assertEquals("25%  •  1.00 GiB / 4.00 GiB", textFor(active(speed = 0)))
        assertEquals("25%  •  1.00 GiB / 4.00 GiB  •  2 KiB/s", textFor(active(speed = 2L shl 10)))
        assertEquals("25%  •  1.00 GiB / 4.00 GiB  •  2.0 MiB/s", textFor(active(speed = 2L shl 20)))
        assertEquals("25%  •  2.00 GiB / 8.00 GiB  •  4.0 MiB/s", textFor(active(speed = 2L shl 20), active(speed = 2L shl 20)))
    }

    @Test fun what_moves_comes_before_what_waits() {
        val verifying = DownloadState.Verifying(PARAMS, 1L shl 30, 4L shl 30)
        val waiting = DownloadState.Paused(PARAMS, 1, 4, PauseReason.NO_NETWORK)
        assertEquals(context.getString(R.string.computing_md5), textFor(verifying, waiting))
        assertEquals(context.getString(R.string.computing_md5), textFor(verifying, verifying))
        assertEquals("25%  •  1.00 GiB / 4.00 GiB  •  2.0 MiB/s", textFor(active(speed = 2L shl 20), waiting))
        assertEquals(context.getString(R.string.download_waiting_for_network), textFor(waiting, waiting))
    }

    @Test fun the_user_is_asked_for_only_when_nothing_goes_on_by_itself() {
        val stopped = DownloadState.Paused(PARAMS, 1, 4, PauseReason.TIME_LIMIT)
        val completed = DownloadState.Completed(PARAMS, FileCheck.VERIFIED)
        val failed = DownloadState.Failed(PARAMS, DownloadFailure.Unexpected(""))
        assertEquals(context.getString(R.string.download_notification_open_app), textFor(completed, failed, stopped))
        assertEquals(context.getString(R.string.download_complete), textFor(completed))
        assertEquals(context.getString(R.string.notification_some_failed), textFor(completed, failed))
        // Whoever reads that something has finished looks for a file, but there is none.
        assertEquals(context.getString(R.string.download_failed), textFor(failed))
        assertEquals(context.getString(R.string.download_failed), textFor(failed, failed))
    }

    @Test fun a_tap_clears_only_what_waits_for_nothing_any_more() {
        val completed = DownloadState.Completed(PARAMS, FileCheck.VERIFIED)
        val failed = DownloadState.Failed(PARAMS, DownloadFailure.Unexpected(""))
        assertTrue(isClearedByTap(completed, failed))
        assertFalse(isClearedByTap(completed, active(speed = 1)))
        for (reason in PauseReason.entries) {
            assertFalse("$reason", isClearedByTap(completed, DownloadState.Paused(PARAMS, 1, 4, reason)))
        }
    }

    @Test fun it_appears_at_once() {
        // Android otherwise holds back the notification of such a service for 10 seconds.
        val behavior = Notification::class.java.getDeclaredField("mFgsDeferBehavior").apply { isAccessible = true }
        assertEquals(Notification.FOREGROUND_SERVICE_IMMEDIATE, behavior.getInt(notificationFor(active(speed = 1))))
    }

    @Test fun nobody_is_told_to_wait_for_wifi_while_a_hotspot_provides_one() {
        for (language in listOf("en", "zh-Hans-CN", "zh-Hant-TW")) {
            val configuration = Configuration(context.resources.configuration)
            configuration.setLocale(Locale.forLanguageTag(language))
            val texts = context.createConfigurationContext(configuration)
            for (id in listOf(R.string.download_waiting_for_unmetered, R.string.download_notification_mobile_data)) {
                assertFalse(texts.getString(id), "Wi-Fi" in texts.getString(id))
            }
        }
    }

    @Test fun the_tab_is_marked_when_something_depends_on_the_user() {
        assertTrue(DownloadState.Leftover("a.zip", Uri.EMPTY).needsUser)
        assertTrue(DownloadState.Failed(PARAMS, DownloadFailure.Unexpected("")).needsUser)
        for (reason in PauseReason.entries) {
            assertEquals(reason != PauseReason.NO_NETWORK, DownloadState.Paused(PARAMS, 1, 4, reason).needsUser)
        }
        assertFalse(active(speed = 1).needsUser)
        assertFalse(DownloadState.Completed(PARAMS, FileCheck.VERIFIED).needsUser)
    }

    private fun active(speed: Long) = DownloadState.Active(PARAMS, 1L shl 30, 4L shl 30, speed)

    private fun textFor(vararg states: DownloadState): String =
        notificationFor(*states).extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    private fun isClearedByTap(vararg states: DownloadState): Boolean =
        notificationFor(*states).flags and Notification.FLAG_AUTO_CANCEL != 0

    private fun notificationFor(vararg states: DownloadState): Notification =
        DownloadNotifications.build(context, states.mapIndexed { i, state -> DownloadCoordinator.DownloadJob("$i", state) })

    private companion object {
        val PARAMS = DownloadParams("", Uri.EMPTY, "a.zip", 4L shl 30, null)
    }
}
