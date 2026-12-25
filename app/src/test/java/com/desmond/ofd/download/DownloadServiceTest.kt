package com.desmond.ofd.download

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Looper
import com.desmond.ofd.R
import com.desmond.ofd.download.FakeCdn.Companion.hang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val cdn = FakeCdn()
    private val time = FastTime()
    private val network = MutableStateFlow(NetworkState(connected = true))
    private val held = AtomicBoolean(true)
    private lateinit var target: FileTarget
    private lateinit var coordinator: DownloadCoordinator
    private lateinit var service: ServiceController<DownloadService>

    @Before fun setUp() {
        ShadowPowerManager.reset()
        target = FileTarget(temporary.newFile("firmware.zip"))
        // Lets some data through and then holds the connections until the test says so.
        cdn.beforePiece = { _, call -> while (held.get() && cdn.served.get() > 8L shl 20) if (call.isCanceled()) hang(call) else Thread.sleep(2) }
        coordinator = DownloadCoordinator(
            createEngine = { DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause) },
            network = network,
            records = DownloadRecords(File(temporary.root, "downloads.json")),
            targetFor = { target },
            startService = {},
            hideNotification = { manager.cancel(DownloadNotifications.NOTIFICATION_ID) },
        )
        DownloadCoordinator.replaceWith(coordinator)
        service = Robolectric.buildService(DownloadService::class.java).create()
    }

    @After fun tearDown() {
        held.set(false)
        coordinator.jobs.value.keys.forEach(coordinator::cancel)
        service.destroy()
        DownloadCoordinator.replaceWith(null)
    }

    @Test fun keeps_the_phone_awake_only_while_data_is_moving() {
        val id = start()
        assertTrue(wakeLockIsHeld())

        network.value = NetworkState(connected = false)
        await<DownloadState.Paused>(id)
        assertFalse("nothing to do without a network", wakeLockIsHeld())
        assertFalse("but it has to notice when the network returns", isStopped())

        network.value = NetworkState(connected = true)
        await<DownloadState.Active>(id)
        assertTrue(wakeLockIsHeld())

        held.set(false)
        await<DownloadState.Completed>(id)
        assertFalse(wakeLockIsHeld())
        assertTrue(isStopped())
    }

    @Test fun stays_awake_while_verifying() {
        val hashing = AtomicBoolean(true)
        target.onRead = { while (hashing.get()) Thread.sleep(2); it }
        val id = start()
        held.set(false)
        await<DownloadState.Verifying>(id)
        assertTrue(wakeLockIsHeld())
        assertEquals(context.getString(R.string.computing_md5), text())
        hashing.set(false)
        await<DownloadState.Completed>(id)
        assertFalse(wakeLockIsHeld())
    }

    @Test fun a_failed_download_lets_the_phone_sleep_and_says_so() {
        target.onWrite = { throw FileTarget.failure(StorageTrouble.FULL) }
        val failed = start()
        await<DownloadState.Failed>(failed)
        assertFalse(wakeLockIsHeld())
        assertEquals(context.getString(R.string.notification_some_failed), text())
        assertTrue("the notification can be swiped away", notification()!!.flags and Notification.FLAG_ONGOING_EVENT == 0)
        coordinator.dismiss(failed)
        assertNull("nothing is left to tell", notification())
    }

    @Test fun cancelling_the_only_download_removes_the_notification_and_the_service() {
        val id = start()
        assertTrue(wakeLockIsHeld())
        coordinator.cancel(id)
        settle()
        assertFalse(wakeLockIsHeld())
        assertTrue(isStopped())
        assertTrue(shadowOf(service.get()).notificationShouldRemoved)
    }

    @Test fun updates_come_once_a_second_and_the_last_one_always_comes() {
        val id = start()
        val first = notification()
        network.value = NetworkState(connected = false)
        waitFor { state(id) is DownloadState.Paused }
        network.value = NetworkState(connected = true)
        held.set(false)
        waitFor { state(id) is DownloadState.Completed }
        looper.idleFor(Duration.ofMillis(900))
        assertSame("too early for the next update", first, notification())
        looper.idleFor(Duration.ofMillis(200))
        assertNotSame(first, notification())
        assertEquals("not the states in between", context.getString(R.string.download_complete), text())
    }

    @Test fun says_what_a_waiting_download_waits_for() {
        val id = start()
        network.value = NetworkState(connected = false)
        await<DownloadState.Paused>(id)
        assertEquals(context.getString(R.string.download_waiting_for_network), text())
        assertEquals("firmware.zip", title())

        network.value = NetworkState(connected = true, metered = true)
        waitFor { (state(id) as? DownloadState.Paused)?.reason == PauseReason.MOBILE_DATA_ONLY }
        settle()
        assertEquals(context.getString(R.string.download_notification_mobile_data), text())
        assertFalse("Wi-Fi may return", isStopped())
    }

    @Test fun at_the_time_limit_it_stops_and_asks_the_user_to_open_the_app() {
        val id = start()
        waitFor { target.file.length() > 0 }
        service.get().onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue("the system does not wait", isStopped())
        assertFalse(wakeLockIsHeld())
        assertEquals(PauseReason.TIME_LIMIT, (state(id) as DownloadState.Paused).reason)
        assertEquals(context.getString(R.string.download_notification_open_app), text())
        assertFalse("it stays when the service goes", shadowOf(service.get()).notificationShouldRemoved)
        assertTrue(target.file.length() > 0)
        assertEquals("it can be swiped away", 0, notification()!!.flags and Notification.FLAG_ONGOING_EVENT)
    }

    @Test fun the_result_of_an_earlier_download_is_not_news() {
        target.onWrite = { throw FileTarget.failure(StorageTrouble.FULL) }
        val failed = start()
        await<DownloadState.Failed>(failed)
        target.onWrite = {}
        target.file.createNewFile()

        // The card of the failed one is still there when the next one succeeds.
        service.destroy()
        service = Robolectric.buildService(DownloadService::class.java).create()
        held.set(false)
        val id = start()
        await<DownloadState.Completed>(id)
        assertEquals(context.getString(R.string.download_complete), text())
    }

    @Test fun when_android_takes_the_service_away_the_downloads_wait_for_the_user() {
        val id = start()
        service.destroy()
        assertEquals(PauseReason.TIME_LIMIT, (state(id) as DownloadState.Paused).reason)
        assertFalse(wakeLockIsHeld())
        assertEquals(context.getString(R.string.download_notification_open_app), text())
        service = Robolectric.buildService(DownloadService::class.java).create()
    }

    @Test fun a_service_that_has_done_its_work_pauses_nothing_when_it_goes() {
        held.set(false)
        await<DownloadState.Completed>(start())
        assertTrue(isStopped())
        held.set(true)
        cdn.served.set(0)
        target.file.createNewFile()
        // A new download begins in the moment before the old service is gone.
        val next = coordinator.start(params())!!
        service.destroy()
        assertTrue(state(next) is DownloadState.Active)
        service = Robolectric.buildService(DownloadService::class.java).create()
    }

    @Test fun files_of_an_earlier_run_do_not_show_up_in_the_notification() {
        DownloadRecords(File(temporary.root, "downloads.json"))
            .put(DownloadRecords.Record("old", "content://docs/old.zip", "old.zip", started = true))
        // A new process finds the record.
        coordinator = DownloadCoordinator(
            createEngine = { DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause) },
            network = network,
            records = DownloadRecords(File(temporary.root, "downloads.json")),
            targetFor = { target },
            startService = {},
        )
        DownloadCoordinator.replaceWith(coordinator)
        waitFor { coordinator.jobs.value.isNotEmpty() }
        val id = start()
        coordinator.cancel(id)
        settle()
        assertEquals(1, coordinator.jobs.value.size)
        assertTrue(isStopped())
        assertTrue("there is no download to report on", shadowOf(service.get()).notificationShouldRemoved)
    }

    @Test fun the_channel_follows_the_language_of_the_app() {
        DownloadNotifications.ensureChannel(context)
        assertEquals("Firmware downloads", channelName())
        val chinese = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("zh-Hans-CN")) }
        DownloadNotifications.ensureChannel(context.createConfigurationContext(chinese))
        assertEquals("固件下载", channelName())
    }

    // ---- helpers ----

    private val looper get() = shadowOf(Looper.getMainLooper())

    /** Starts a download that stops for a while after its first 8 MiB, together with its service. */
    private fun start(): String {
        val id = coordinator.start(params())!!
        service.startCommand(0, 1)
        looper.idle()
        return id
    }

    private fun params() = DownloadParams(
        "https://cdn.test/file.zip", Uri.parse("content://docs/firmware.zip"), "firmware.zip",
        TestFirmware.SIZE, TestFirmware.md5,
    )

    private fun state(id: String) = coordinator.jobs.value[id]?.state

    private inline fun <reified T : DownloadState> await(id: String) {
        waitFor { state(id) is T }
        settle()
    }

    /** Downloads run in real time, but the service sees them only when its thread gets to run. */
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue("timed out", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    private fun settle() = looper.idleFor(Duration.ofMillis(1_100))
    private fun wakeLockIsHeld() = ShadowPowerManager.getLatestWakeLock()?.isHeld == true
    private fun isStopped() = shadowOf(service.get()).isStoppedBySelf
    private fun notification(): Notification? = shadowOf(manager).getNotification(DownloadNotifications.NOTIFICATION_ID)
    private fun text() = notification()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun title() = notification()!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun channelName() = manager.getNotificationChannel(DownloadNotifications.CHANNEL_ID).name.toString()
}
