package com.desmond.ofd.download

import android.net.Uri
import com.desmond.ofd.download.FakeCdn.Companion.GATE
import com.desmond.ofd.download.FakeCdn.Companion.hang
import com.desmond.ofd.firmware.LinkProblem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadCoordinatorTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cdn = FakeCdn()
    private val time = FastTime()
    private val network = MutableStateFlow(WIFI)
    private val targets = ConcurrentHashMap<Uri, FileTarget>()
    private val records by lazy { DownloadRecords(File(temporary.root, "downloads.json")) }
    private val serviceStarts = AtomicInteger()
    private val notificationsHidden = AtomicInteger()
    private var serviceProblem: RuntimeException? = null
    private var onServiceStart: () -> Unit = {}
    private val coordinator by lazy { newCoordinator() }

    @After fun tearDown() = coordinator.jobs.value.keys.forEach(coordinator::cancel)

    // ---- network ----

    @Test fun a_lost_network_costs_no_progress_however_long_and_often_it_is_gone() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        for (share in 1..3) {
            awaitServed(share * TestFirmware.SIZE / 4)
            network.value = OFFLINE
            val paused = awaitState<DownloadState.Paused>(id)
            assertEquals(PauseReason.NO_NETWORK, paused.reason)
            assertTrue(paused.bytesDownloaded > 0)
            // Hours pass, and nobody bothers the server.
            val requests = settledRequests()
            time.advance(5 * 60 * 60_000L)
            delay(100)
            assertEquals(requests, cdn.requests.size)
            assertTrue(state(id) is DownloadState.Paused)
            network.value = WIFI
            awaitState<DownloadState.Active>(id)
        }
        assertEquals(FileCheck.VERIFIED, awaitState<DownloadState.Completed>(id).check)
        TestFirmware.assertComplete(fileOf(TARGET))
        assertServedOnce()
    }

    @Test fun a_download_without_a_network_waits_for_one_and_can_be_cancelled() = runBlocking<Unit> {
        network.value = OFFLINE
        val id = coordinator.start(params())!!
        assertEquals(PauseReason.NO_NETWORK, awaitState<DownloadState.Paused>(id).reason)
        assertTrue(cdn.requests.isEmpty())
        coordinator.cancel(id)
        awaitGone(id)
        awaitTrue("the new, empty document is removed") { !fileOf(TARGET).exists() }
    }

    @Test fun a_file_that_has_arrived_completely_needs_no_network_any_more() = runBlocking<Unit> {
        val storing = AtomicBoolean()
        val release = AtomicBoolean()
        targetOf(TARGET).onSync = {
            if (cdn.served.get() >= TestFirmware.SIZE) {
                storing.set(true)
                while (!release.get()) Thread.sleep(2)
            }
        }
        val id = coordinator.start(params())!!
        awaitTrue("everything has arrived") { storing.get() }
        network.value = OFFLINE
        delay(50)
        release.set(true)
        assertEquals(FileCheck.VERIFIED, awaitState<DownloadState.Completed>(id).check)
        assertServedOnce()
    }

    @Test fun connected_without_internet_is_the_same_as_no_network() = runBlocking<Unit> {
        val portal = WIFI.copy(validated = false)
        network.value = portal
        cdn.intercept = { if (network.value == portal) throw IOException("captive portal") else null }
        val id = coordinator.start(params())!!
        assertEquals(PauseReason.NO_NETWORK, awaitState<DownloadState.Paused>(id).reason)
        network.value = WIFI
        awaitState<DownloadState.Completed>(id)
        TestFirmware.assertComplete(fileOf(TARGET))
    }

    @Test fun a_network_that_has_delivered_gets_the_full_patience_when_android_begins_to_doubt_it() = runBlocking<Unit> {
        val outage = AtomicBoolean()
        cdn.beforePiece = { _, call -> while (outage.get() && !call.isCanceled()) Thread.sleep(2) }
        slowDownAfter(cdn.beforePiece)
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        val states = ConcurrentLinkedQueue<DownloadState>()
        val watch = launch(Dispatchers.Default) { coordinator.jobs.collect { jobs -> jobs[id]?.state?.let(states::add) } }
        outage.set(true)
        network.value = WIFI.copy(validated = false)
        delay(400)
        time.advance(5 * 60_000L)
        delay(600)
        cdn.beforePiece = { _, _ -> }
        outage.set(false)
        awaitState<DownloadState.Completed>(id)
        watch.cancel()
        assertTrue("it never stopped waiting for data", states.none { it is DownloadState.Paused })
    }

    @Test fun a_doubtful_network_gets_one_minute_and_a_good_one_ten() = runBlocking<Unit> {
        cdn.beforeAnswer = { hang(it) }
        val id = coordinator.start(params())!!
        awaitTrue("the source has been asked") { cdn.requests.isNotEmpty() }
        repeat(3) { aMinutePasses() }
        assertTrue("three minutes are not enough", state(id) is DownloadState.Active)
        network.value = WIFI.copy(validated = false)
        val waiting = async { awaitState<DownloadState.Paused>(id) }
        repeat(3) { if (waiting.isActive) aMinutePasses() }
        assertEquals(PauseReason.NO_NETWORK, waiting.await().reason)
    }

    @Test fun a_line_that_is_dead_for_hours_behind_a_connected_wifi_stops_nothing_for_good() = runBlocking<Unit> {
        val dead = AtomicBoolean()
        cdn.beforePiece = { _, call -> if (dead.get()) hang(call) }
        slowDownAfter(cdn.beforePiece)
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        dead.set(true)
        cdn.beforeAnswer = { if (dead.get()) hang(it) }
        network.value = WIFI.copy(validated = false)
        awaitTrue("it stops trying") {
            time.advance(60_000)
            state(id) is DownloadState.Paused
        }
        assertEquals("it goes on by itself", PauseReason.NO_NETWORK, (state(id) as DownloadState.Paused).reason)

        dead.set(false)
        network.value = WIFI
        awaitState<DownloadState.Completed>(id)
        TestFirmware.assertComplete(fileOf(TARGET))
        assertServedOnce()
    }

    @Test fun a_network_that_android_approves_too_late_is_not_blamed_for_the_silence_before() = runBlocking<Unit> {
        network.value = WIFI.copy(validated = false)
        val silent = AtomicInteger()
        cdn.beforePiece = { _, call ->
            if (network.value != WIFI) {
                silent.incrementAndGet()
                while (!call.isCanceled()) Thread.sleep(2)
                // The minute is over, and the pass has only just begun to end.
                network.value = WIFI
                Thread.sleep(100)
                throw IOException("Socket closed")
            }
        }
        val id = coordinator.start(params())!!
        awaitTrue("all connections are silent") { silent.get() == 4 }
        awaitTrue("the pass ends") {
            time.advance(61_000)
            network.value == WIFI
        }
        awaitState<DownloadState.Completed>(id)
    }

    @Test fun a_doubtful_network_is_tried_again_now_and_then() = runBlocking<Unit> {
        // The network works, Android just cannot tell. It is the source that is down for a while.
        network.value = WIFI.copy(validated = false)
        val down = AtomicBoolean(true)
        cdn.intercept = { if (down.get()) cdn.error(it, 503) else null }
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Paused>(id)
        down.set(false)
        awaitState<DownloadState.Completed>(id)
    }

    @Test fun a_network_that_was_never_validated_is_used_when_it_works() = runBlocking<Unit> {
        network.value = WIFI.copy(validated = false)
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Completed>(id)
    }

    @Test fun a_silent_source_pauses_the_download_and_the_user_can_continue_it() = runBlocking<Unit> {
        val silent = AtomicBoolean(true)
        cdn.beforePiece = { _, _ -> if (silent.get() && cdn.served.get() > 20 * MIB) throw IOException("Connection reset") }
        val id = coordinator.start(params())!!
        assertEquals(PauseReason.NO_DATA, awaitState<DownloadState.Paused>(id).reason)
        assertFalse("it does not go on by itself", state(id)!!.isRunning)
        silent.set(false)
        coordinator.resume(id)
        awaitState<DownloadState.Completed>(id)
        assertEquals(2, serviceStarts.get())
        assertServedOnce()
    }

    @Test fun a_source_that_never_sends_anything_ends_the_download() = runBlocking<Unit> {
        cdn.intercept = { cdn.error(it, 503) }
        val id = coordinator.start(params())!!
        assertTrue(awaitState<DownloadState.Failed>(id).failure is DownloadFailure.NoData)
        assertFalse(fileOf(TARGET).exists())
    }

    // ---- mobile data ----

    @Test fun leaving_wifi_pauses_until_the_user_allows_mobile_data() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        awaitServed(TestFirmware.SIZE / 4)
        network.value = MOBILE
        assertEquals(PauseReason.MOBILE_DATA_ONLY, awaitState<DownloadState.Paused>(id).reason)
        val requests = settledRequests()
        delay(100)
        assertEquals("nothing is fetched at the user's cost", requests, cdn.requests.size)

        coordinator.resume(id)
        awaitServed(TestFirmware.SIZE / 2)
        // The permission is for the whole download, not only until the next change.
        network.value = OFFLINE
        awaitState<DownloadState.Paused>(id)
        network.value = MOBILE
        awaitState<DownloadState.Completed>(id)
        TestFirmware.assertComplete(fileOf(TARGET))
        assertServedOnce()
    }

    @Test fun the_permission_for_mobile_data_covers_only_one_download() = runBlocking<Unit> {
        slowDown()
        val first = coordinator.start(params())!!
        val second = coordinator.start(params(OTHER_TARGET, "other.zip", md5 = null))!!
        awaitServed(4 * MIB)
        network.value = MOBILE
        awaitState<DownloadState.Paused>(first)
        awaitState<DownloadState.Paused>(second)
        coordinator.resume(first)
        awaitState<DownloadState.Active>(first)
        delay(100)
        assertEquals(PauseReason.MOBILE_DATA_ONLY, (state(second) as DownloadState.Paused).reason)
    }

    @Test fun returning_wifi_continues_a_paused_download_by_itself() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        awaitServed(TestFirmware.SIZE / 4)
        network.value = MOBILE
        awaitState<DownloadState.Paused>(id)
        network.value = WIFI
        awaitState<DownloadState.Completed>(id)
        assertServedOnce()
    }

    @Test fun a_download_that_begins_without_a_network_asks_before_it_uses_mobile_data() = runBlocking<Unit> {
        network.value = OFFLINE
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Paused>(id)
        network.value = MOBILE
        awaitTrue("it asks") { (state(id) as? DownloadState.Paused)?.reason == PauseReason.MOBILE_DATA_ONLY }
        assertTrue(cdn.requests.isEmpty())
    }

    @Test fun a_download_that_begins_on_mobile_data_never_asks() = runBlocking<Unit> {
        network.value = MOBILE
        slowDown()
        val states = ConcurrentLinkedQueue<DownloadState>()
        val id = coordinator.start(params())!!
        for ((i, next) in listOf(WIFI, MOBILE, WIFI, MOBILE).withIndex()) {
            awaitServed((i + 1) * 4 * MIB)
            network.value = next
            state(id)?.let(states::add)
        }
        cdn.beforePiece = { _, _ -> }
        awaitState<DownloadState.Completed>(id)
        assertTrue(states.all { it is DownloadState.Active })
    }

    // ---- the time limit of the foreground service ----

    @Test fun the_time_limit_pauses_a_transfer_and_continuing_gets_only_the_rest() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        awaitServed(TestFirmware.SIZE / 3)
        coordinator.pauseAll()
        assertEquals("shown at once", PauseReason.TIME_LIMIT, (state(id) as DownloadState.Paused).reason)
        val requests = settledRequests()
        network.value = OFFLINE
        network.value = WIFI
        delay(100)
        assertEquals("only the user can continue it", requests, cdn.requests.size)
        assertTrue(fileOf(TARGET).exists())

        coordinator.resume(id)
        awaitState<DownloadState.Completed>(id)
        TestFirmware.assertComplete(fileOf(TARGET))
        assertServedOnce()
        assertEquals("the service is needed again", 2, serviceStarts.get())
    }

    @Test fun the_time_limit_does_not_lose_a_file_that_is_being_verified() = runBlocking<Unit> {
        val hold = AtomicBoolean(true)
        val readings = AtomicInteger()
        targetOf(TARGET).onRead = { input ->
            readings.incrementAndGet()
            object : FilterInputStream(input) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    while (hold.get()) Thread.sleep(2)
                    return super.read(b, off, len)
                }
            }
        }
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Verifying>(id)
        awaitTrue("the file is being read") { readings.get() == 1 }
        coordinator.pauseAll()
        hold.set(false)
        assertEquals(PauseReason.TIME_LIMIT, awaitState<DownloadState.Paused>(id).reason)
        delay(100)
        assertTrue(state(id) is DownloadState.Paused)
        val requests = cdn.requests.size
        // Verifying needs no network.
        network.value = OFFLINE
        coordinator.resume(id)
        assertEquals(FileCheck.VERIFIED, awaitState<DownloadState.Completed>(id).check)
        assertEquals("nothing went on in the meantime", 2, readings.get())
        assertEquals(requests, cdn.requests.size)
        TestFirmware.assertComplete(fileOf(TARGET))
    }

    @Test fun a_download_that_ends_while_the_user_continues_it_keeps_its_last_card() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        awaitServed(TestFirmware.SIZE / 4)
        network.value = MOBILE
        awaitState<DownloadState.Paused>(id)
        // Wi-Fi returns together with the tap, and the rest arrives before the tap has been dealt with.
        onServiceStart = {
            network.value = WIFI
            while (records.all().isNotEmpty()) Thread.sleep(2)
            Thread.sleep(100)
        }
        coordinator.resume(id)
        awaitState<DownloadState.Completed>(id)
        delay(100)
        assertTrue("nothing would ever change it again", state(id) is DownloadState.Completed)
    }

    // ---- the document ----

    @Test fun an_existing_file_survives_when_no_new_data_arrives() = runBlocking<Unit> {
        fileOf(TARGET).writeText("a good old file")
        cdn.beforeAnswer = { hang(it) }
        val cancelled = coordinator.start(params())!!
        awaitTrue("the link is being checked") { cdn.requests.isNotEmpty() }
        coordinator.cancel(cancelled)
        cdn.beforeAnswer = {}

        cdn.intercept = { cdn.error(it, 404) }
        val failed = startWhenFree(params())
        assertEquals("a good old file", fileOf(TARGET).readText())
        awaitState<DownloadState.Failed>(failed)
        assertEquals("a good old file", fileOf(TARGET).readText())

        cdn.intercept = { null }
        targetOf(TARGET).room = 1 * MIB
        val tooLarge = coordinator.start(params())!!
        assertEquals(
            DownloadFailure.NoSpace(needed = TestFirmware.SIZE, free = 1 * MIB),
            awaitState<DownloadState.Failed>(tooLarge).failure,
        )
        assertEquals("a good old file", fileOf(TARGET).readText())
    }

    @Test fun data_that_the_storage_has_lost_ends_the_download_as_soon_as_it_pauses() = runBlocking<Unit> {
        slowDown()
        // The storage has accepted everything. That some of it did not fit comes out only when it is asked.
        targetOf(TARGET).onSync = { throw FileTarget.failure(StorageTrouble.FULL) }
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        network.value = OFFLINE
        val failure = awaitState<DownloadState.Failed>(id).failure as DownloadFailure.Storage
        assertEquals(StorageTrouble.FULL, failure.trouble)
        assertFalse(fileOf(TARGET).exists())
    }

    @Test fun a_storage_error_is_not_forgotten_when_the_network_goes_at_the_same_moment() = runBlocking<Unit> {
        // The storage reports an error only once.
        val reported = AtomicBoolean()
        targetOf(TARGET).onSync = {
            if (cdn.served.get() >= TestFirmware.SIZE && reported.compareAndSet(false, true)) {
                loseNetworkAndWait()
                network.value = WIFI
                throw FileTarget.failure(StorageTrouble.FULL)
            }
        }
        val id = coordinator.start(params())!!
        awaitTrue("it ends") { state(id).let { it is DownloadState.Completed || it is DownloadState.Failed } }
        assertTrue("${state(id)}", state(id) is DownloadState.Failed)
    }

    @Test fun the_same_goes_for_the_last_write_of_a_pass_that_is_being_stopped() = runBlocking<Unit> {
        slowDown()
        targetOf(TARGET).onWrite = {
            if (cdn.served.get() > 4 * MIB) {
                loseNetworkAndWait()
                throw FileTarget.failure(StorageTrouble.FULL)
            }
        }
        val id = coordinator.start(params())!!
        assertTrue(awaitState<DownloadState.Failed>(id).failure is DownloadFailure.Storage)
    }

    @Test fun the_card_follows_the_network_while_a_slow_storage_holds_up_the_end_of_a_pass() = runBlocking<Unit> {
        slowDown()
        val release = AtomicBoolean()
        targetOf(TARGET).onSync = { while (!release.get()) Thread.sleep(2) }
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        network.value = OFFLINE
        assertEquals(PauseReason.NO_NETWORK, awaitState<DownloadState.Paused>(id).reason)
        network.value = WIFI
        awaitState<DownloadState.Active>(id)
        network.value = MOBILE
        assertEquals(PauseReason.MOBILE_DATA_ONLY, awaitState<DownloadState.Paused>(id).reason)
        coordinator.resume(id)
        awaitState<DownloadState.Active>(id)

        release.set(true)
        cdn.beforePiece = { _, _ -> }
        awaitState<DownloadState.Completed>(id)
        assertServedOnce()
    }

    @Test fun a_cancelled_download_does_not_wait_until_its_data_has_reached_the_storage() = runBlocking<Unit> {
        slowDown()
        val synced = AtomicBoolean()
        targetOf(TARGET).onSync = { synced.set(true) }
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        coordinator.cancel(id)
        awaitTrue("the partial file is deleted") { !fileOf(TARGET).exists() }
        assertFalse(synced.get())
    }

    @Test fun cancelling_deletes_what_was_written() = runBlocking<Unit> {
        slowDown()
        fileOf(TARGET).writeText("a good old file")
        val id = coordinator.start(params())!!
        awaitServed(4 * MIB)
        coordinator.cancel(id)
        assertNull("the card goes at once", state(id))
        awaitTrue("the partial file is deleted") { !fileOf(TARGET).exists() }
        awaitTrue("the record is gone") { records.all().isEmpty() }
        assertTrue(notificationsHidden.get() > 0)
    }

    @Test fun the_document_of_a_download_that_does_not_start_is_removed_if_it_is_empty() = runBlocking<Unit> {
        slowDown()
        coordinator.start(params())!!
        assertNull("the same firmware is refused", coordinator.start(params(OTHER_TARGET)))
        awaitTrue("the empty document is removed") { !fileOf(OTHER_TARGET).exists() }

        fileOf(OTHER_TARGET).writeText("a good old file")
        assertNull(coordinator.start(params(OTHER_TARGET)))
        delay(100)
        assertEquals("a good old file", fileOf(OTHER_TARGET).readText())

        assertNull("the same document is refused", coordinator.start(params(md5 = null, name = "x.zip")))
        delay(100)
        assertTrue("it belongs to the running download", fileOf(TARGET).exists())
    }

    @Test fun a_service_that_cannot_start_leaves_nothing_behind() = runBlocking<Unit> {
        serviceProblem = IllegalStateException("not allowed")
        assertThrows(IllegalStateException::class.java) { coordinator.start(params()) }
        assertTrue(coordinator.jobs.value.isEmpty())
        awaitTrue("the empty document is removed") { !fileOf(TARGET).exists() }
        serviceProblem = null
        fileOf(TARGET).createNewFile()
        awaitState<DownloadState.Completed>(coordinator.start(params())!!)
    }

    @Test fun a_document_that_cannot_be_kept_is_reported_and_removed() = runBlocking<Unit> {
        targetOf(TARGET).onSecure = { throw FileTarget.failure(StorageTrouble.NO_ACCESS) }
        val id = coordinator.start(params())!!
        val failure = awaitState<DownloadState.Failed>(id).failure as DownloadFailure.Storage
        assertEquals(StorageTrouble.NO_ACCESS, failure.trouble)
        assertTrue(cdn.requests.isEmpty())
        assertFalse(fileOf(TARGET).exists())
    }

    @Test fun documents_are_never_touched_on_the_callers_thread() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        val threads = ConcurrentHashMap<Uri, MutableSet<Thread>>()
        val refused = Uri.parse("content://docs/third.zip")
        listOf(TARGET, OTHER_TARGET, refused).forEach { uri ->
            threads[uri] = ConcurrentHashMap.newKeySet()
            targetOf(uri).onTouch = { threads.getValue(uri) += Thread.currentThread() }
        }
        records.put(DownloadRecords.Record("old", OTHER_TARGET.toString(), "b.zip", started = true))
        val id = coordinator.start(params())!!
        assertNull(coordinator.start(params(refused)))
        awaitTrue("its document has to go") { !File(temporary.root, "third.zip").exists() }
        awaitState<DownloadState.Completed>(id)
        awaitTrue("the old file has its card") { state("old") != null }
        coordinator.deleteLeftover("old")
        awaitGone("old")
        for ((uri, touching) in threads) assertTrue("$uri", touching.isNotEmpty() && caller !in touching)
    }

    @Test fun the_cards_name_the_file_as_it_really_is() = runBlocking<Unit> {
        // The suggested name was taken, so the system has added a number.
        val numbered = Uri.parse("content://docs/firmware (1).zip")
        slowDown()
        val id = coordinator.start(params(numbered, name = "firmware.zip"))!!
        awaitTrue("the running card") { (state(id) as? DownloadState.Active)?.params?.displayName == "firmware (1).zip" }
        awaitTrue("the note for the next start") { records.all().singleOrNull()?.fileName == "firmware (1).zip" }
        assertNull("still the same firmware", coordinator.start(params(OTHER_TARGET, name = "firmware.zip", md5 = null)))
        cdn.beforePiece = { _, _ -> }
        assertEquals("firmware (1).zip", awaitState<DownloadState.Completed>(id).params.displayName)
    }

    @Test fun a_file_that_cannot_be_deleted_is_not_passed_over_in_silence() = runBlocking<Unit> {
        targetOf(TARGET).deletable = false
        targetOf(TARGET).onWrite = { if (it > MIB) throw FileTarget.failure(StorageTrouble.FULL) }
        val id = coordinator.start(params())!!
        val failed = awaitState<DownloadState.Failed>(id)
        assertTrue(failed.fileRemains)
        assertEquals("the next start warns again", 1, records.all().size)
        coordinator.dismiss(id)
        awaitTrue("the user has seen it") { records.all().isEmpty() }

        targetOf(TARGET).onWrite = {}
        slowDown()
        cdn.served.set(0)
        val cancelled = coordinator.start(params())!!
        awaitServed(4 * MIB)
        coordinator.cancel(cancelled)
        assertTrue(awaitState<DownloadState.Leftover>(cancelled).deletionFailed)
    }

    @Test fun a_card_that_calls_a_file_verified_goes_when_the_file_is_overwritten() = runBlocking<Unit> {
        val first = coordinator.start(params())!!
        awaitState<DownloadState.Completed>(first)
        slowDown()
        val second = coordinator.start(params())!!
        assertNull(state(first))
        awaitTrue("the file is being overwritten") { ((state(second) as? DownloadState.Active)?.bytesDownloaded ?: 0) > 0 }
        coordinator.cancel(second)
        awaitTrue("the file is gone, and nobody says otherwise") { !fileOf(TARGET).exists() }
        assertTrue(coordinator.jobs.value.isEmpty())
    }

    @Test fun cancelling_before_the_download_got_to_run_does_not_block_the_firmware() = runBlocking<Unit> {
        val gate = GatedDispatcher()
        val coordinator = newCoordinator(gate)
        val id = coordinator.start(params())!!
        coordinator.cancel(id)
        gate.open()
        awaitTrue("the document is removed") { !fileOf(TARGET).exists() }
        fileOf(TARGET).createNewFile()
        awaitTrue("a new start is possible") { coordinator.start(params()) != null }
        coordinator.jobs.value.keys.forEach(coordinator::cancel)
    }

    // ---- the checksum ----

    @Test fun a_wrong_file_is_fetched_once_more_and_then_given_up() = runBlocking<Unit> {
        cdn.checksum = null
        val id = coordinator.start(params(md5 = WRONG_MD5))!!
        assertEquals(
            DownloadFailure.WrongChecksum(WRONG_MD5, TestFirmware.md5), awaitState<DownloadState.Failed>(id).failure,
        )
        assertEquals("two full transfers", 2 * TestFirmware.SIZE, cdn.served.get())
        assertFalse(fileOf(TARGET).exists())
    }

    @Test fun a_damaged_first_copy_is_replaced_by_a_good_one() = runBlocking<Unit> {
        cdn.checksum = null
        val damaged = AtomicBoolean()
        targetOf(TARGET).onRead = { input ->
            if (damaged.compareAndSet(false, true)) {
                RandomAccessFile(fileOf(TARGET), "rw").use {
                    it.seek(TestFirmware.SIZE / 2)
                    it.write(ByteArray(4_096))
                }
            }
            input
        }
        val id = coordinator.start(params())!!
        awaitTrue("the card says that this is the second copy") { (state(id) as? DownloadState.Active)?.repeated == true }
        assertEquals(FileCheck.VERIFIED, awaitState<DownloadState.Completed>(id).check)
        assertEquals(2 * TestFirmware.SIZE, cdn.served.get())
        TestFirmware.assertComplete(fileOf(TARGET))
    }

    @Test fun the_second_copy_takes_the_room_of_the_first() = runBlocking<Unit> {
        cdn.checksum = null
        // Other apps fill the storage in the meantime.
        targetOf(TARGET).onRead = { input ->
            targetOf(TARGET).isFull = true
            input
        }
        val id = coordinator.start(params(md5 = WRONG_MD5))!!
        val failure = awaitState<DownloadState.Failed>(id).failure
        assertTrue("$failure", failure is DownloadFailure.WrongChecksum)
    }

    @Test fun a_wrong_checksum_found_without_a_network_waits_for_wifi() = runBlocking<Unit> {
        cdn.checksum = null
        targetOf(TARGET).onRead = { input ->
            network.value = OFFLINE
            input
        }
        val id = coordinator.start(params(md5 = WRONG_MD5))!!
        awaitTrue("it waits") { (state(id) as? DownloadState.Paused)?.reason == PauseReason.NO_NETWORK }
        network.value = MOBILE
        awaitTrue("and asks") { (state(id) as? DownloadState.Paused)?.reason == PauseReason.MOBILE_DATA_ONLY }
        assertTrue("the card can say why it begins again", (state(id) as DownloadState.Paused).repeated)
    }

    @Test fun nothing_is_fetched_twice_on_mobile_data() = runBlocking<Unit> {
        network.value = MOBILE
        cdn.checksum = null
        val id = coordinator.start(params(md5 = WRONG_MD5))!!
        assertTrue(awaitState<DownloadState.Failed>(id).failure is DownloadFailure.WrongChecksum)
        assertEquals(TestFirmware.SIZE, cdn.served.get())
    }

    @Test fun the_second_copy_does_not_use_mobile_data_either() = runBlocking<Unit> {
        cdn.checksum = null
        // Mobile data was allowed for the first copy, then Wi-Fi came back.
        network.value = MOBILE
        cdn.beforePiece = { _, _ -> if (cdn.served.get() > TestFirmware.SIZE + 4 * MIB) network.value = MOBILE }
        val id = coordinator.start(params(md5 = WRONG_MD5))!!
        awaitServed(MIB)
        network.value = WIFI
        awaitTrue("the second copy waits") {
            (state(id) as? DownloadState.Paused)?.reason == PauseReason.MOBILE_DATA_ONLY
        }
    }

    @Test fun a_checksum_that_is_none_is_ignored_and_the_one_of_the_cdn_is_used() = runBlocking<Unit> {
        val id = coordinator.start(params(md5 = "unknown"))!!
        assertEquals(FileCheck.VERIFIED, awaitState<DownloadState.Completed>(id).check)
        coordinator.dismiss(id)

        cdn.checksum = null
        val unchecked = coordinator.start(params(md5 = " "))!!
        assertEquals(FileCheck.NO_CHECKSUM, awaitState<DownloadState.Completed>(unchecked).check)
    }

    @Test fun a_file_that_is_gone_is_not_called_complete_only_because_nobody_can_check_it() = runBlocking<Unit> {
        cdn.checksum = null
        targetOf(TARGET).onRead = { throw IOException("moved") }
        val id = coordinator.start(params(md5 = null))!!
        assertEquals(FileCheck.UNREADABLE, awaitState<DownloadState.Completed>(id).check)
    }

    @Test fun a_file_that_cannot_be_read_back_is_kept() = runBlocking<Unit> {
        val reads = AtomicInteger()
        targetOf(TARGET).onRead = { input ->
            if (reads.incrementAndGet() == 1) throw IOException("moved") else input
        }
        val once = coordinator.start(params())!!
        assertEquals("a hiccup is harmless", FileCheck.VERIFIED, awaitState<DownloadState.Completed>(once).check)
        assertEquals(TestFirmware.SIZE, cdn.served.get())

        targetOf(TARGET).onRead = { throw IOException("moved") }
        cdn.served.set(0)
        val never = coordinator.start(params())!!
        assertEquals(FileCheck.UNREADABLE, awaitState<DownloadState.Completed>(never).check)
        assertEquals("one transfer", TestFirmware.SIZE, cdn.served.get())
        TestFirmware.assertComplete(fileOf(TARGET))
    }

    // ---- failures of the source ----

    @Test fun a_source_that_refuses_ends_the_download() = runBlocking<Unit> {
        cdn.interceptGate = { cdn.gateError(it, 2306) }
        val id = coordinator.start(params().copy(sourceUrl = GATE))!!
        assertEquals(
            DownloadFailure.BadLink(LinkProblem.AntiLeech("2306")), awaitState<DownloadState.Failed>(id).failure,
        )
        assertEquals(1, cdn.requests.size)
        assertFalse("nothing was written, so the document goes", fileOf(TARGET).exists())
    }

    @Test fun a_source_without_a_network_is_not_a_refusal() = runBlocking<Unit> {
        val asked = AtomicInteger()
        cdn.interceptGate = { if (asked.incrementAndGet() < 5) throw UnknownHostException("gate") else null }
        val id = coordinator.start(params().copy(sourceUrl = GATE))!!
        awaitState<DownloadState.Completed>(id)
        assertEquals(5, asked.get())
    }

    // ---- after the app was killed ----

    @Test fun a_file_left_by_a_killed_app_gets_a_card() = runBlocking<Unit> {
        slowDown()
        coordinator.start(params())!!
        awaitServed(4 * MIB)
        awaitTrue("the record says that the file is incomplete") { records.all().singleOrNull()?.started == true }

        // The app is killed, and nothing runs any more. All that is left are the file and the record.
        val restarted = newCoordinator()
        val card = withTimeout(10_000) { restarted.jobs.first { it.isNotEmpty() } }.values.single()
        assertEquals(DownloadState.Leftover("firmware.zip", TARGET), card.state)
        assertFalse(card.state.isRunning)
    }

    @Test fun the_card_of_an_incomplete_file_deletes_or_forgets_it() = runBlocking<Unit> {
        listOf(TARGET, OTHER_TARGET).forEach {
            fileOf(it).writeText("half a file")
            records.put(DownloadRecords.Record(it.toString(), it.toString(), "firmware.zip", started = true))
        }
        awaitTrue("both have a card") { coordinator.jobs.value.size == 2 }

        targetOf(TARGET).deletable = false
        coordinator.deleteLeftover(TARGET.toString())
        awaitTrue("a failure is shown") { (state(TARGET.toString()) as DownloadState.Leftover).deletionFailed }
        targetOf(TARGET).deletable = true
        coordinator.deleteLeftover(TARGET.toString())
        awaitGone(TARGET.toString())
        assertFalse(fileOf(TARGET).exists())

        coordinator.dismiss(OTHER_TARGET.toString())
        awaitGone(OTHER_TARGET.toString())
        assertTrue("dismissing keeps the file", fileOf(OTHER_TARGET).exists())
        awaitTrue("neither comes back") { records.all().isEmpty() }
    }

    @Test fun a_file_the_user_has_already_deleted_needs_no_card() = runBlocking<Unit> {
        fileOf(TARGET).delete()
        records.put(DownloadRecords.Record("gone", TARGET.toString(), "a.zip", started = true))
        coordinator.jobs
        awaitTrue("the record is dealt with") { records.all().isEmpty() }
        assertTrue(coordinator.jobs.value.isEmpty())
    }

    @Test fun a_killed_download_that_had_not_written_anything_needs_no_card() = runBlocking<Unit> {
        fileOf(OTHER_TARGET).writeText("a good old file")
        fileOf(TARGET)
        records.put(DownloadRecords.Record("empty", TARGET.toString(), "a.zip", started = false))
        records.put(DownloadRecords.Record("old", OTHER_TARGET.toString(), "b.zip", started = false))
        coordinator.jobs
        awaitTrue("all records are dealt with") { records.all().isEmpty() }
        assertTrue(coordinator.jobs.value.isEmpty())
        assertFalse("the empty document is removed", fileOf(TARGET).exists())
        assertEquals("a good old file", fileOf(OTHER_TARGET).readText())
    }

    @Test fun downloading_to_the_same_document_again_replaces_the_warning() = runBlocking<Unit> {
        fileOf(TARGET).writeText("half a file")
        records.put(DownloadRecords.Record("old", TARGET.toString(), "firmware.zip", started = true))
        awaitTrue("the warning is shown") { state("old") != null }
        val id = coordinator.start(params())!!
        assertNull(state("old"))
        awaitState<DownloadState.Completed>(id)
        awaitTrue("no record remains") { records.all().isEmpty() }
    }

    @Test fun a_provider_that_does_not_answer_about_an_old_file_holds_up_no_new_download() = runBlocking<Unit> {
        val asking = AtomicBoolean()
        val release = AtomicBoolean()
        val old = Uri.parse("content://cloud/old.zip")
        fileOf(old).writeText("half a file")
        targetOf(old).onExists = {
            asking.set(true)
            while (!release.get()) Thread.sleep(2)
        }
        records.put(DownloadRecords.Record("old", old.toString(), "old.zip", started = true))
        coordinator.jobs
        awaitTrue("the old file is being looked up") { asking.get() }
        awaitState<DownloadState.Completed>(coordinator.start(params())!!)
        release.set(true)
        awaitTrue("and still gets its card") { state("old") is DownloadState.Leftover }
    }

    @Test fun an_incomplete_file_stays_noted_while_a_new_download_has_not_replaced_it() = runBlocking<Unit> {
        fileOf(TARGET).writeText("half a file")
        records.put(DownloadRecords.Record("old", TARGET.toString(), "firmware.zip", started = true))
        cdn.beforeAnswer = { hang(it) }
        val id = coordinator.start(params())!!
        awaitTrue("the source has been asked") { cdn.requests.isNotEmpty() }
        assertEquals("if the app is killed now", listOf(id to true), records.all().map { it.id to it.started })
    }

    @Test fun an_incomplete_file_does_not_lose_its_warning_to_a_download_that_never_got_going() = runBlocking<Unit> {
        fileOf(TARGET).writeText("half a file")
        records.put(DownloadRecords.Record("old", TARGET.toString(), "firmware.zip", started = true))
        awaitTrue("the warning is shown") { state("old") != null }
        cdn.intercept = { cdn.error(it, 404) }
        awaitState<DownloadState.Failed>(coordinator.start(params())!!)
        assertFalse("nobody would know that it is incomplete", fileOf(TARGET).exists())
    }

    @Test fun a_warning_comes_back_when_the_new_download_cannot_even_start() = runBlocking<Unit> {
        fileOf(TARGET).writeText("half a file")
        records.put(DownloadRecords.Record("old", TARGET.toString(), "firmware.zip", started = true))
        awaitTrue("the warning is shown") { state("old") != null }
        serviceProblem = IllegalStateException("not allowed")
        assertThrows(IllegalStateException::class.java) { coordinator.start(params()) }
        assertTrue(state("old") is DownloadState.Leftover)
    }

    @Test fun a_cancelled_download_that_takes_long_to_end_blocks_only_its_own_document() = runBlocking<Unit> {
        val release = AtomicBoolean()
        targetOf(TARGET).onSync = { while (cdn.served.get() >= TestFirmware.SIZE && !release.get()) Thread.sleep(2) }
        val id = coordinator.start(params())!!
        awaitServed(TestFirmware.SIZE)
        coordinator.cancel(id)
        assertNull("its document is still being written", coordinator.start(params(name = "x.zip", md5 = null)))
        val second = coordinator.start(params(OTHER_TARGET))!!
        awaitState<DownloadState.Completed>(second)
        release.set(true)
        awaitTrue("the cancelled file goes") { !fileOf(TARGET).exists() }
    }

    @Test fun the_same_goes_for_a_file_that_could_not_be_deleted() = runBlocking<Unit> {
        targetOf(TARGET).deletable = false
        targetOf(TARGET).onWrite = { throw FileTarget.failure(StorageTrouble.FULL) }
        assertTrue(awaitState<DownloadState.Failed>(coordinator.start(params())!!).fileRemains)
        fileOf(TARGET).writeText("half a file")
        targetOf(TARGET).deletable = true
        cdn.intercept = { cdn.error(it, 404) }
        awaitState<DownloadState.Failed>(coordinator.start(params(name = "again.zip", md5 = null))!!)
        assertFalse(fileOf(TARGET).exists())
    }

    @Test fun a_provider_that_does_not_answer_hides_no_other_warning() = runBlocking<Unit> {
        val release = AtomicBoolean()
        targetOf(TARGET).onExists = { while (!release.get()) Thread.sleep(2) }
        listOf(TARGET, OTHER_TARGET).forEach {
            fileOf(it).writeText("half a file")
            records.put(DownloadRecords.Record(it.toString(), it.toString(), "a.zip", started = true))
        }
        awaitTrue("the other one has its card") { state(OTHER_TARGET.toString()) != null }
        release.set(true)
    }

    @Test fun a_late_answer_about_an_old_file_does_not_discredit_its_successor() = runBlocking<Unit> {
        val asking = AtomicBoolean()
        val release = AtomicBoolean()
        fileOf(TARGET).writeText("half a file")
        targetOf(TARGET).onExists = {
            asking.set(true)
            while (!release.get()) Thread.sleep(2)
        }
        records.put(DownloadRecords.Record("old", TARGET.toString(), "firmware.zip", started = true))
        coordinator.jobs
        awaitTrue("the old file is being looked up") { asking.get() }
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Completed>(id)
        release.set(true)
        delay(100)
        assertNull("the file is complete now", state("old"))
    }

    @Test fun finished_downloads_leave_no_record() = runBlocking<Unit> {
        val id = coordinator.start(params())!!
        awaitState<DownloadState.Completed>(id)
        assertTrue(records.all().isEmpty())
        coordinator.dismiss(id)
        assertTrue(coordinator.jobs.value.isEmpty())
        assertTrue(fileOf(TARGET).exists())
    }

    // ---- helpers ----

    private fun newCoordinator(dispatcher: CoroutineDispatcher = Dispatchers.IO) = DownloadCoordinator(
        createEngine = { DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause) },
        network = network,
        records = records,
        targetFor = ::targetOf,
        doubtfulNetworkRetryMs = 300,
        startService = {
            serviceProblem?.let { throw it }
            serviceStarts.incrementAndGet()
            onServiceStart()
        },
        hideNotification = { notificationsHidden.incrementAndGet() },
        dispatcher = dispatcher,
    )

    private fun targetOf(uri: Uri): FileTarget =
        targets.computeIfAbsent(uri) { FileTarget(File(temporary.root, it.lastPathSegment!!).apply { createNewFile() }) }
    private fun fileOf(uri: Uri): File = targetOf(uri).file

    private fun params(target: Uri = TARGET, name: String = "firmware.zip", md5: String? = TestFirmware.md5) =
        DownloadParams("https://cdn.test/file.zip", target, name, TestFirmware.SIZE, md5)

    /** Slow enough that a test can act before the download is through. */
    private fun slowDown() = slowDownAfter { _, _ -> }

    private fun slowDownAfter(first: (Long, Call) -> Unit) {
        cdn.beforePiece = { position, call ->
            first(position, call)
            if (position % (64 * 1024) == 0L) Thread.sleep(5)
        }
    }

    private fun state(id: String): DownloadState? = coordinator.jobs.value[id]?.state

    private suspend inline fun <reified T : DownloadState> awaitState(id: String): T = withTimeout(30_000) {
        coordinator.jobs.first { it[id]?.state is T }.getValue(id).state as T
    }

    /** For the storage: the pass is being stopped while it is still at work. */
    private fun loseNetworkAndWait() {
        network.value = OFFLINE
        while (coordinator.jobs.value.values.none { it.state is DownloadState.Paused }) Thread.sleep(2)
        // The card comes a moment before the pass is told.
        Thread.sleep(50)
    }

    /** Long enough for the engine to look at the clock. */
    private suspend fun aMinutePasses() {
        time.advance(61_000)
        delay(600)
    }

    private suspend fun awaitGone(id: String) = withTimeout(10_000) { coordinator.jobs.first { id !in it } }
    private suspend fun awaitServed(bytes: Long) = awaitTrue("$bytes bytes served") { cdn.served.get() >= bytes }

    /** A cancelled download keeps its document until it has cleaned up. */
    private suspend fun startWhenFree(params: DownloadParams): String {
        var id: String? = null
        awaitTrue("the document is free") { coordinator.start(params).also { id = it } != null }
        return id!!
    }

    private suspend fun awaitTrue(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue("timed out waiting: $what", System.nanoTime() < end)
            delay(5)
        }
    }

    /** The number of requests once those under way have ended. */
    private suspend fun settledRequests(): Int {
        delay(100)
        return cdn.requests.size
    }

    private fun assertServedOnce() {
        val extra = cdn.served.get() - TestFirmware.SIZE
        assertTrue("served $extra bytes more than the file has", extra in 0..MIB)
    }

    /** Holds everything back until it is opened. */
    private class GatedDispatcher : CoroutineDispatcher() {
        private val waiting = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()
        @Volatile private var isOpen = false
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (isOpen) Dispatchers.IO.dispatch(context, block) else waiting += context to block
        }

        fun open() {
            isOpen = true
            while (true) waiting.poll()?.let { (context, block) -> Dispatchers.IO.dispatch(context, block) } ?: break
        }
    }

    private companion object {
        const val MIB = 1L shl 20
        const val WRONG_MD5 = "0123456789abcdef0123456789abcdef"
        val TARGET: Uri = Uri.parse("content://docs/firmware.zip")
        val OTHER_TARGET: Uri = Uri.parse("content://docs/other.zip")
        val WIFI = NetworkState(connected = true, metered = false)
        val MOBILE = NetworkState(connected = true, metered = true)
        val OFFLINE = NetworkState(connected = false)
    }
}
